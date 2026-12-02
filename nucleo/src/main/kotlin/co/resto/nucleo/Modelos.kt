package co.resto.nucleo

import kotlinx.serialization.Serializable

@Serializable data class LoginReq(val usuario: String, val clave: String)
@Serializable data class LoginRes(val token: String, val usuarioId: Long, val nombre: String, val rol: String)

@Serializable data class UsuarioReq(val nombre: String, val usuario: String, val clave: String, val rol: String)
@Serializable data class UsuarioDto(val id: Long, val nombre: String, val usuario: String, val rol: String, val activo: Boolean)

@Serializable data class ProductoReq(val nombre: String, val categoria: String, val precio: Double, val disponible: Boolean = true)
@Serializable data class DisponibleReq(val disponible: Boolean)
@Serializable data class ProductoDto(val id: Long, val nombre: String, val categoria: String, val precio: Double, val disponible: Boolean)

@Serializable data class MesaDto(val id: Long, val numero: Int, val capacidad: Int, val estado: String, val pedidoId: Long? = null, val pedidoEstado: String? = null)
@Serializable data class MesaEstadoReq(val estado: String)

@Serializable data class AbrirPedidoReq(val mesaId: Long)
@Serializable data class LineaReq(val productoId: Long, val cantidad: Int, val nota: String? = null)
@Serializable data class LineaCambioReq(val cantidad: Int, val nota: String? = null)
@Serializable data class LineaDto(val id: Long, val productoId: Long, val nombre: String, val cantidad: Int, val precioUnitario: Double, val nota: String?, val subtotal: Double)
@Serializable data class PedidoDto(
    val id: Long, val mesaId: Long, val mesaNumero: Int, val meseroId: Long, val estado: String,
    val fechaApertura: String, val fechaEnvio: String?, val fechaCierre: String?,
    val lineas: List<LineaDto>, val totalParcial: Double,
)
@Serializable data class PedidoActivoResumenDto(val id: Long, val mesaId: Long, val estado: String)

@Serializable data class CuentaDto(
    val pedidoId: Long, val subtotal: Double, val impuesto: Double, val propina: Double, val total: Double,
    val propinaPct: Double, val personas: Int, val totalPorPersona: Double,
)
@Serializable data class PagoReq(val metodo: String, val propinaPct: Double = 0.10)
@Serializable data class PagoDto(val pedidoId: Long, val metodo: String, val subtotal: Double, val impuesto: Double, val propina: Double, val total: Double, val fecha: String)

@Serializable data class ResumenDto(val desde: String, val hasta: String, val ventasTotales: Double, val pedidos: Int, val ticketPromedio: Double)
@Serializable data class VentaProductoDto(val nombre: String, val cantidad: Long, val total: Double)
@Serializable data class VentaMeseroDto(val mesero: String, val pedidos: Long, val total: Double)
@Serializable data class VentaMetodoDto(val metodo: String, val pagos: Long, val total: Double)
@Serializable data class CierreCajaDto(val fecha: String, val porMetodo: List<VentaMetodoDto>, val total: Double)

@Serializable data class SaludDto(val estado: String, val servicio: String, val detalle: String? = null)
