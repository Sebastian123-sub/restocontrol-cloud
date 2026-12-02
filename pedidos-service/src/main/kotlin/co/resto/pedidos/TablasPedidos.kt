package co.resto.pedidos

import org.jetbrains.exposed.dao.id.LongIdTable
import org.jetbrains.exposed.sql.javatime.timestampWithTimeZone
import java.time.OffsetDateTime

object Pedidos : LongIdTable("pedidos") {
    val mesaId = long("mesa_id")
    val mesaNumero = integer("mesa_numero").default(0)
    val meseroId = long("mesero_id")
    val meseroNombre = varchar("mesero_nombre", 100).default("")
    val estado = varchar("estado", 10).default("ABIERTO")
    val fechaApertura = timestampWithTimeZone("fecha_apertura").clientDefault { OffsetDateTime.now() }
    val fechaEnvio = timestampWithTimeZone("fecha_envio").nullable()
    val fechaCierre = timestampWithTimeZone("fecha_cierre").nullable()
}

object DetallePedido : LongIdTable("detalle_pedido") {
    val pedidoId = long("pedido_id").references(Pedidos.id)
    val productoId = long("producto_id")
    val nombre = varchar("nombre", 100)
    val cantidad = integer("cantidad")
    val precioUnitario = decimal("precio_unitario", 10, 2)
    val nota = varchar("nota", 200).nullable()
}

object Pagos : LongIdTable("pagos") {
    val pedidoId = long("pedido_id").references(Pedidos.id).uniqueIndex()
    val metodo = varchar("metodo", 15)
    val subtotal = decimal("subtotal", 12, 2)
    val impuesto = decimal("impuesto", 12, 2)
    val propina = decimal("propina", 12, 2).default(java.math.BigDecimal.ZERO)
    val total = decimal("total", 12, 2)
    val fecha = timestampWithTimeZone("fecha").clientDefault { OffsetDateTime.now() }
}
