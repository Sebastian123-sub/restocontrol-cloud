package co.resto.pedidos

import co.resto.nucleo.*
import co.resto.nucleo.dominio.*
import org.jetbrains.exposed.exceptions.ExposedSQLException
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.SqlExpressionBuilder.eq
import org.jetbrains.exposed.sql.statements.UpdateStatement
import org.jetbrains.exposed.sql.transactions.transaction
import java.math.BigDecimal
import java.time.OffsetDateTime

class PedidoService(private val catalogo: CatalogoCliente) {

    private fun Transaction.fila(id: Long): ResultRow =
        Pedidos.selectAll().where { Pedidos.id eq id }.forUpdate().singleOrNull()
            ?: throw NoEncontradoException("Pedido no encontrado")

    private fun Transaction.lineas(pedidoId: Long): List<LineaDto> =
        DetallePedido.selectAll().where { DetallePedido.pedidoId eq pedidoId }.orderBy(DetallePedido.id).map {
            val precio = it[DetallePedido.precioUnitario]
            LineaDto(
                it[DetallePedido.id].value,
                it[DetallePedido.productoId],
                it[DetallePedido.nombre],
                it[DetallePedido.cantidad],
                precio.toDouble(),
                it[DetallePedido.nota],
                (precio * it[DetallePedido.cantidad].toBigDecimal()).toDouble()
            )
        }

    private fun Transaction.dto(r: ResultRow): PedidoDto {
        val id = r[Pedidos.id].value
        val ls = lineas(id)
        return PedidoDto(
            id = id,
            mesaId = r[Pedidos.mesaId],
            mesaNumero = r[Pedidos.mesaNumero],
            meseroId = r[Pedidos.meseroId],
            estado = r[Pedidos.estado],
            fechaApertura = r[Pedidos.fechaApertura].toString(),
            fechaEnvio = r[Pedidos.fechaEnvio]?.toString(),
            fechaCierre = r[Pedidos.fechaCierre]?.toString(),
            lineas = ls,
            totalParcial = ls.sumOf { it.subtotal }
        )
    }

    fun subtotal(pedidoId: Long): BigDecimal = transaction {
        DetallePedido.selectAll().where { DetallePedido.pedidoId eq pedidoId }
            .fold(BigDecimal.ZERO) { acc, l -> acc + l[DetallePedido.precioUnitario] * l[DetallePedido.cantidad].toBigDecimal() }
    }

    /** El mesero solo ve sus pedidos (anti-BOLA); cajero y admin ven todos. */
    fun obtener(id: Long, usuarioId: Long, rol: Rol): PedidoDto = transaction {
        val r = Pedidos.selectAll().where { Pedidos.id eq id }.singleOrNull() ?: throw NoEncontradoException("Pedido no encontrado")
        if (rol == Rol.MESERO && r[Pedidos.meseroId] != usuarioId) throw NoEncontradoException("Pedido no encontrado")
        if (rol == Rol.COCINERO) throw ProhibidoException()
        dto(r)
    }

    suspend fun abrir(
        mesaId: Long,
        meseroId: Long,
        meseroNombre: String,
        authHeader: String,
        traceparent: String
    ): PedidoDto {
        // Regla de oro: consulta la mesa por la API de rc-catalogo (nunca leyendo su BD)
        val mesa = catalogo.obtenerMesa(mesaId, authHeader, traceparent)
        if (mesa.estado != "LIBRE") throw ConflictoException("La mesa no está libre")

        val pedido = try {
            transaction {
                val yaActivo = Pedidos.selectAll().where {
                    (Pedidos.mesaId eq mesaId) and (Pedidos.estado inList EstadoPedido.ACTIVOS.map { it.name })
                }.count() > 0
                if (yaActivo) throw ConflictoException("La mesa ya tiene un pedido activo")

                val id = Pedidos.insertAndGetId {
                    it[Pedidos.mesaId] = mesaId
                    it[Pedidos.mesaNumero] = mesa.numero
                    it[Pedidos.meseroId] = meseroId
                    it[Pedidos.meseroNombre] = meseroNombre
                }.value
                dto(Pedidos.selectAll().where { Pedidos.id eq id }.single())
            }
        } catch (e: ExposedSQLException) {
            throw ConflictoException("La mesa ya tiene un pedido activo")
        }

        catalogo.cambiarEstadoMesa(mesaId, "OCUPADA", authHeader, traceparent)
        return pedido
    }

    private fun Transaction.soloAbierto(p: ResultRow, usuarioId: Long, rol: Rol) {
        if (rol == Rol.MESERO && p[Pedidos.meseroId] != usuarioId) throw NoEncontradoException("Pedido no encontrado")
        if (EstadoPedido.valueOf(p[Pedidos.estado]) != EstadoPedido.ABIERTO) throw ConflictoException("El pedido ya no se puede modificar")
    }

    suspend fun agregarLinea(
        pedidoId: Long,
        req: LineaReq,
        usuarioId: Long,
        rol: Rol,
        authHeader: String,
        traceparent: String
    ): PedidoDto {
        if (req.cantidad !in 1..50) throw SolicitudInvalidaException("Cantidad fuera de rango")
        // Regla de oro: obtiene precio y disponibilidad reales desde rc-catalogo vía HTTP (anti-Mass Assignment)
        val prod = catalogo.obtenerProducto(req.productoId, authHeader, traceparent)
        if (!prod.disponible) throw ConflictoException("Producto no disponible: ${prod.nombre}")

        return transaction {
            val p = fila(pedidoId)
            soloAbierto(p, usuarioId, rol)
            val nota = req.nota?.trim()?.takeIf { it.isNotEmpty() }?.take(200)
            val existente = DetallePedido.selectAll().where {
                (DetallePedido.pedidoId eq pedidoId) and (DetallePedido.productoId eq req.productoId)
            }.firstOrNull { it[DetallePedido.nota] == nota }
            if (existente != null) {
                DetallePedido.update({ DetallePedido.id eq existente[DetallePedido.id] }) {
                    it[cantidad] = existente[DetallePedido.cantidad] + req.cantidad
                }
            } else {
                DetallePedido.insert {
                    it[DetallePedido.pedidoId] = pedidoId
                    it[productoId] = req.productoId
                    it[nombre] = prod.nombre
                    it[cantidad] = req.cantidad
                    it[precioUnitario] = BigDecimal.valueOf(prod.precio)
                    it[DetallePedido.nota] = nota
                }
            }
            dto(p)
        }
    }

    fun cambiarLinea(pedidoId: Long, lineaId: Long, req: LineaCambioReq, usuarioId: Long, rol: Rol): PedidoDto = transaction {
        if (req.cantidad !in 1..50) throw SolicitudInvalidaException("Cantidad fuera de rango")
        val p = fila(pedidoId)
        soloAbierto(p, usuarioId, rol)
        val n = DetallePedido.update({ (DetallePedido.id eq lineaId) and (DetallePedido.pedidoId eq pedidoId) }) {
            it[cantidad] = req.cantidad
            it[nota] = req.nota?.trim()?.takeIf { s -> s.isNotEmpty() }?.take(200)
        }
        if (n == 0) throw NoEncontradoException("Línea no encontrada")
        dto(p)
    }

    fun quitarLinea(pedidoId: Long, lineaId: Long, usuarioId: Long, rol: Rol): PedidoDto = transaction {
        val p = fila(pedidoId)
        soloAbierto(p, usuarioId, rol)
        val n = DetallePedido.deleteWhere { (DetallePedido.id eq lineaId) and (DetallePedido.pedidoId eq pedidoId) }
        if (n == 0) throw NoEncontradoException("Línea no encontrada")
        dto(p)
    }

    private fun cambiarEstado(
        pedidoId: Long,
        nuevo: EstadoPedido,
        usuarioId: Long?,
        rol: Rol,
        extra: (UpdateStatement.() -> Unit)? = null
    ): Pair<PedidoDto, Long> = transaction {
        val p = fila(pedidoId)
        if (rol == Rol.MESERO && p[Pedidos.meseroId] != usuarioId) throw NoEncontradoException("Pedido no encontrado")
        EstadoPedido.valueOf(p[Pedidos.estado]).validarHacia(nuevo)
        if (nuevo == EstadoPedido.EN_COCINA &&
            DetallePedido.selectAll().where { DetallePedido.pedidoId eq pedidoId }.count() == 0L
        ) throw ConflictoException("No se puede enviar un pedido vacío")

        Pedidos.update({ Pedidos.id eq pedidoId }) {
            it[estado] = nuevo.name
            if (nuevo == EstadoPedido.EN_COCINA) it[fechaEnvio] = OffsetDateTime.now()
            if (nuevo == EstadoPedido.CANCELADO) it[fechaCierre] = OffsetDateTime.now()
            extra?.invoke(it)
        }
        dto(Pedidos.selectAll().where { Pedidos.id eq pedidoId }.single()) to p[Pedidos.mesaId]
    }

    fun enviar(id: Long, uid: Long, rol: Rol) = cambiarEstado(id, EstadoPedido.EN_COCINA, uid, rol).first
    fun listo(id: Long, uid: Long, rol: Rol) = cambiarEstado(id, EstadoPedido.LISTO, uid, rol).first
    fun entregar(id: Long, uid: Long, rol: Rol) = cambiarEstado(id, EstadoPedido.ENTREGADO, uid, rol).first

    suspend fun cancelar(id: Long, uid: Long, rol: Rol, authHeader: String, traceparent: String): PedidoDto {
        val (pedido, mesaId) = cambiarEstado(id, EstadoPedido.CANCELADO, uid, rol)
        catalogo.cambiarEstadoMesa(mesaId, "LIBRE", authHeader, traceparent)
        return pedido
    }

    /** Cola de cocina: pedidos EN_COCINA por hora de envío. */
    fun cocina(): List<PedidoDto> = transaction {
        Pedidos.selectAll().where { Pedidos.estado eq "EN_COCINA" }.orderBy(Pedidos.fechaEnvio to SortOrder.ASC).map { dto(it) }
    }

    /** Pedidos LISTO de un mesero. */
    fun listosDe(meseroId: Long): List<PedidoDto> = transaction {
        Pedidos.selectAll().where { (Pedidos.estado eq "LISTO") and (Pedidos.meseroId eq meseroId) }.orderBy(Pedidos.id).map { dto(it) }
    }

    /** Resumen de pedidos activos por mesa (consultado por el BFF para enriquecer el mapa de mesas). */
    fun activosResumen(): List<PedidoActivoResumenDto> = transaction {
        Pedidos.selectAll().where { Pedidos.estado inList EstadoPedido.ACTIVOS.map { it.name } }.map {
            PedidoActivoResumenDto(it[Pedidos.id].value, it[Pedidos.mesaId], it[Pedidos.estado])
        }
    }

    fun activoDeMesa(mesaId: Long, uid: Long, rol: Rol): PedidoDto = transaction {
        val r = Pedidos.selectAll().where {
            (Pedidos.mesaId eq mesaId) and (Pedidos.estado inList EstadoPedido.ACTIVOS.map { it.name })
        }.singleOrNull() ?: throw NoEncontradoException("La mesa no tiene pedido activo")
        if (rol == Rol.MESERO && r[Pedidos.meseroId] != uid) throw NoEncontradoException("La mesa no tiene pedido activo")
        dto(r)
    }
}
