package co.resto.nucleo.resiliencia

import co.resto.nucleo.dominio.DependenciaNoDisponibleException
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.math.min
import kotlin.random.Random

enum class EstadoBreaker { CLOSED, OPEN, HALF_OPEN }

class CircuitBreakerAbiertoException(val servicio: String) :
    RuntimeException("Circuit Breaker OPEN para $servicio")

class ServicioTransitorioException(val statusCode: Int, mensaje: String) :
    RuntimeException(mensaje)

/**
 * Circuit Breaker con ventana deslizante y enfriamiento configurable:
 * - Ventana por defecto: 10 peticiones (mínimo 5 muestras)
 * - Umbral de apertura: 50% de fallos -> pasa a OPEN
 * - Enfriamiento: 15 segundos -> pasa a HALF_OPEN
 */
class CircuitBreaker(
    val nombre: String,
    private val ventanaTamano: Int = 10,
    private val minimoMuestras: Int = 5,
    private val umbralFalloPct: Int = 50,
    private val cooldownMs: Long = 15_000L,
    private val relojMs: () -> Long = { System.currentTimeMillis() }
) {
    private val log = LoggerFactory.getLogger("resiliencia.$nombre")
    private val lock = Any()
    private val ventana = ArrayDeque<Boolean>(ventanaTamano)
    private var estado = EstadoBreaker.CLOSED
    private var abiertoEnMs: Long = 0L

    fun estadoActual(): EstadoBreaker = synchronized(lock) {
        if (estado == EstadoBreaker.OPEN && relojMs() - abiertoEnMs >= cooldownMs) {
            estado = EstadoBreaker.HALF_OPEN
            log.info("CIRCUIT BREAKER [$nombre]: OPEN -> HALF_OPEN")
        }
        estado
    }

    fun permitirLlamada(): Boolean = estadoActual() != EstadoBreaker.OPEN

    fun registrarExito() = synchronized(lock) {
        if (estado == EstadoBreaker.HALF_OPEN) {
            estado = EstadoBreaker.CLOSED
            ventana.clear()
            log.info("CIRCUIT BREAKER [$nombre]: HALF_OPEN -> CLOSED")
        } else {
            agregarMuestra(true)
        }
    }

    fun registrarFallo() = synchronized(lock) {
        if (estado == EstadoBreaker.HALF_OPEN) {
            estado = EstadoBreaker.OPEN
            abiertoEnMs = relojMs()
            log.warn("CIRCUIT BREAKER [$nombre]: HALF_OPEN -> OPEN (fallo en prueba)")
            return@synchronized
        }
        agregarMuestra(false)
        if (ventana.size >= minimoMuestras) {
            val fallos = ventana.count { !it }
            val pct = (fallos * 100) / ventana.size
            if (pct >= umbralFalloPct && estado == EstadoBreaker.CLOSED) {
                estado = EstadoBreaker.OPEN
                abiertoEnMs = relojMs()
                log.warn("CIRCUIT BREAKER [$nombre]: CLOSED -> OPEN ($fallos/${ventana.size} fallos = $pct%)")
            }
        }
    }

    private fun agregarMuestra(exito: Boolean) {
        if (ventana.size >= ventanaTamano) ventana.removeFirst()
        ventana.addLast(exito)
    }
}

object PoliticaResiliencia {
    private val log = LoggerFactory.getLogger("resiliencia.retry")
    val CODIGOS_REINTENTABLES = setOf(502, 503, 504)

    fun esErrorReintentable(t: Throwable): Boolean = when (t) {
        is ServicioTransitorioException -> t.statusCode in CODIGOS_REINTENTABLES
        is DependenciaNoDisponibleException -> true
        is IOException -> true
        else -> false
    }

    /** Calcula backoff exponencial con jitter: min(max, base * 2^intento) + random(0..exp/2). */
    fun calcularEsperaConJitterMs(
        intento: Int,
        baseDelayMs: Long = 150L,
        maxDelayMs: Long = 2000L,
        rng: Random = Random.Default
    ): Long {
        val exp = min(maxDelayMs, baseDelayMs * (1L shl intento.coerceAtMost(10)))
        val jitterMax = (exp / 2).coerceAtLeast(1L)
        return exp + rng.nextLong(0L, jitterMax)
    }

    suspend fun <T> ejecutarConReintentos(
        maxIntentos: Int = 3,
        baseDelayMs: Long = 150L,
        maxDelayMs: Long = 2000L,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        bloque: suspend (intento: Int) -> T
    ): T {
        var ultimoError: Throwable? = null
        for (intento in 0 until maxIntentos) {
            try {
                return bloque(intento)
            } catch (t: Throwable) {
                ultimoError = t
                if (!esErrorReintentable(t) || intento == maxIntentos - 1) {
                    throw t
                }
                val esperaMs = calcularEsperaConJitterMs(intento, baseDelayMs, maxDelayMs)
                log.warn("Reintento ${intento + 1}/$maxIntentos tras error transitorio (${t.message}), esperando ${esperaMs}ms (backoff+jitter)")
                delayFn(esperaMs)
            }
        }
        throw ultimoError!!
    }

    suspend fun <T> ejecutarResiliente(
        breaker: CircuitBreaker,
        maxIntentos: Int = 3,
        baseDelayMs: Long = 150L,
        maxDelayMs: Long = 2000L,
        delayFn: suspend (Long) -> Unit = { delay(it) },
        bloque: suspend () -> T
    ): T {
        if (!breaker.permitirLlamada()) {
            throw CircuitBreakerAbiertoException(breaker.nombre)
        }
        return try {
            val res = ejecutarConReintentos(maxIntentos, baseDelayMs, maxDelayMs, delayFn) {
                bloque()
            }
            breaker.registrarExito()
            res
        } catch (t: Throwable) {
            if (esErrorReintentable(t)) {
                breaker.registrarFallo()
            }
            throw t
        }
    }
}
