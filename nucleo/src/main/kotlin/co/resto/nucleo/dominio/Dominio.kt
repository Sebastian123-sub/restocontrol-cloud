package co.resto.nucleo.dominio

import java.math.BigDecimal
import java.math.RoundingMode

class ConflictoException(mensaje: String) : RuntimeException(mensaje)
class NoEncontradoException(mensaje: String) : RuntimeException(mensaje)
class ProhibidoException(mensaje: String = "No tienes permiso") : RuntimeException(mensaje)
class SolicitudInvalidaException(mensaje: String) : RuntimeException(mensaje)
class DependenciaNoDisponibleException(mensaje: String) : RuntimeException(mensaje)

/** Máquina de estados: ABIERTO → EN_COCINA → LISTO → ENTREGADO → PAGADO; CANCELADO antes de pagar. */
enum class EstadoPedido {
    ABIERTO, EN_COCINA, LISTO, ENTREGADO, PAGADO, CANCELADO;

    fun permitidos(): Set<EstadoPedido> = when (this) {
        ABIERTO -> setOf(EN_COCINA, CANCELADO)
        EN_COCINA -> setOf(LISTO, CANCELADO)
        LISTO -> setOf(ENTREGADO, CANCELADO)
        ENTREGADO -> setOf(PAGADO, CANCELADO)
        PAGADO, CANCELADO -> emptySet()
    }

    fun validarHacia(nuevo: EstadoPedido) {
        if (nuevo !in permitidos()) throw ConflictoException("No se puede pasar de $name a ${nuevo.name}")
    }

    companion object {
        val ACTIVOS = setOf(ABIERTO, EN_COCINA, LISTO, ENTREGADO)
    }
}

enum class Rol { MESERO, COCINERO, CAJERO, ADMIN }

data class Cuenta(val subtotal: BigDecimal, val impuesto: BigDecimal, val propina: BigDecimal, val total: BigDecimal)

object CalculoCuenta {
    private val IMPUESTO = BigDecimal("0.08") // Impuesto al consumo 8%
    val PROPINA_SUGERIDA = BigDecimal("0.10")

    private fun redondear(v: BigDecimal) = v.setScale(0, RoundingMode.HALF_UP)

    fun calcular(subtotal: BigDecimal, propinaPct: BigDecimal = PROPINA_SUGERIDA): Cuenta {
        if (propinaPct < BigDecimal.ZERO || propinaPct > BigDecimal.ONE) throw SolicitudInvalidaException("Propina fuera de rango")
        val impuesto = redondear(subtotal * IMPUESTO)
        val propina = redondear(subtotal * propinaPct)
        return Cuenta(subtotal, impuesto, propina, subtotal + impuesto + propina)
    }

    fun dividir(total: BigDecimal, personas: Int): BigDecimal {
        require(personas >= 1) { "Debe haber al menos una persona" }
        return redondear(total.divide(personas.toBigDecimal(), 2, RoundingMode.HALF_UP))
    }
}
