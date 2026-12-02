package co.resto.pedidos

import co.resto.nucleo.*
import co.resto.nucleo.dominio.*
import org.jetbrains.exposed.exceptions.ExposedSQLException
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction
import java.math.BigDecimal
import java.time.OffsetDateTime

class CajaService(
    private val pedidos: PedidoService,
    private val catalogo: CatalogoCliente
) {
    val METODOS = setOf("EFECTIVO", "TARJETA", "TRANSFERENCIA")

    fun cuenta(pedidoId: Long, propinaPct: Double, personas: Int): CuentaDto {
        if (personas < 1 || personas > 50) throw SolicitudInvalidaException("Personas fuera de rango")
        val estado = transaction {
            Pedidos.selectAll().where { Pedidos.id eq pedidoId }.singleOrNull()?.get(Pedidos.estado)
                ?: throw NoEncontradoException("Pedido no encontrado")
        }
        if (EstadoPedido.valueOf(estado) !in setOf(EstadoPedido.LISTO, EstadoPedido.ENTREGADO)) {
            throw ConflictoException("El pedido no está listo para cobrar")
        }
        val c = CalculoCuenta.calcular(pedidos.subtotal(pedidoId), BigDecimal.valueOf(propinaPct))
        return CuentaDto(
            pedidoId, c.subtotal.toDouble(), c.impuesto.toDouble(), c.propina.toDouble(), c.total.toDouble(),
            propinaPct, personas, CalculoCuenta.dividir(c.total, personas).toDouble()
        )
    }

    /** Pago atómico: registra el pago, cierra el pedido y libera la mesa vía API de catálogo. */
    suspend fun pagar(pedidoId: Long, req: PagoReq, authHeader: String, traceparent: String): PagoDto {
        if (req.metodo !in METODOS) throw SolicitudInvalidaException("Método de pago inválido")
        val (pagoDto, mesaId) = try {
            transaction {
                val p = Pedidos.selectAll().where { Pedidos.id eq pedidoId }.forUpdate().singleOrNull()
                    ?: throw NoEncontradoException("Pedido no encontrado")
                EstadoPedido.valueOf(p[Pedidos.estado]).validarHacia(EstadoPedido.PAGADO)
                if (p[Pedidos.estado] != EstadoPedido.ENTREGADO.name) {
                    throw ConflictoException("El pedido debe estar ENTREGADO para cobrarse")
                }
                val sub = pedidos.subtotal(pedidoId)
                if (sub.signum() == 0) throw ConflictoException("Pedido sin productos")
                val c = CalculoCuenta.calcular(sub, BigDecimal.valueOf(req.propinaPct))
                val ahora = OffsetDateTime.now()
                Pagos.insert {
                    it[Pagos.pedidoId] = pedidoId
                    it[metodo] = req.metodo
                    it[subtotal] = c.subtotal
                    it[impuesto] = c.impuesto
                    it[propina] = c.propina
                    it[total] = c.total
                    it[fecha] = ahora
                }
                Pedidos.update({ Pedidos.id eq pedidoId }) { it[estado] = "PAGADO"; it[fechaCierre] = ahora }
                PagoDto(
                    pedidoId, req.metodo, c.subtotal.toDouble(), c.impuesto.toDouble(),
                    c.propina.toDouble(), c.total.toDouble(), ahora.toString()
                ) to p[Pedidos.mesaId]
            }
        } catch (e: ExposedSQLException) {
            throw ConflictoException("El pedido ya fue pagado")
        }

        // Libera la mesa en rc-catalogo mediante API (nunca leyendo/escribiendo su BD)
        catalogo.cambiarEstadoMesa(mesaId, "LIBRE", authHeader, traceparent)
        return pagoDto
    }

    fun reciboPdf(pedidoId: Long): ByteArray {
        val (pago, lineas, mesa) = transaction {
            val g = Pagos.selectAll().where { Pagos.pedidoId eq pedidoId }.singleOrNull()
                ?: throw NoEncontradoException("El pedido no tiene pago")
            val p = Pedidos.selectAll().where { Pedidos.id eq pedidoId }.single()
            Triple(
                g,
                DetallePedido.selectAll().where { DetallePedido.pedidoId eq pedidoId }.orderBy(DetallePedido.id).toList(),
                p[Pedidos.mesaNumero]
            )
        }
        fun cop(v: BigDecimal) = "$ " + "%,d".format(v.toLong())
        val txt = buildList {
            add("RestoControl - Recibo #$pedidoId   Mesa $mesa")
            add("Fecha: ${pago[Pagos.fecha]}")
            add("")
            lineas.forEach {
                add("${it[DetallePedido.cantidad]} x ${it[DetallePedido.nombre]}   ${cop(it[DetallePedido.precioUnitario] * it[DetallePedido.cantidad].toBigDecimal())}")
            }
            add("")
            add("Subtotal: ${cop(pago[Pagos.subtotal])}")
            add("Impuesto (8%): ${cop(pago[Pagos.impuesto])}")
            add("Propina: ${cop(pago[Pagos.propina])}")
            add("TOTAL: ${cop(pago[Pagos.total])}")
            add("Metodo de pago: ${pago[Pagos.metodo]}")
        }
        return pdfDeLineas("Recibo de pago", txt)
    }
}
