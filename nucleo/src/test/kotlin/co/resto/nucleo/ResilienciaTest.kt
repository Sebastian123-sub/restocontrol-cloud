package co.resto.nucleo

import co.resto.nucleo.dominio.ConflictoException
import co.resto.nucleo.resiliencia.*
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.test.*

class ResilienciaTest {

    @Test fun `reintentos con backoff exponencial y jitter ante errores transitorios`() = runBlocking {
        val esperas = mutableListOf<Long>()
        var intentos = 0

        val resultado = PoliticaResiliencia.ejecutarConReintentos(
            maxIntentos = 3,
            baseDelayMs = 100L,
            maxDelayMs = 1000L,
            delayFn = { ms -> esperas.add(ms) }
        ) {
            intentos++
            if (intentos < 3) throw IOException("Timeout temporal")
            "ok"
        }

        assertEquals("ok", resultado)
        assertEquals(3, intentos)
        assertEquals(2, esperas.size)
        // Intento 0: base 100 + jitter [0..50) -> [100..150)
        assertTrue(esperas[0] in 100L until 150L, "Espera 0 fuera de rango: ${esperas[0]}")
        // Intento 1: base 200 + jitter [0..100) -> [200..300)
        assertTrue(esperas[1] in 200L until 300L, "Espera 1 fuera de rango: ${esperas[1]}")
    }

    @Test fun `no reintenta errores de negocio 4xx`() = runBlocking {
        var intentos = 0
        assertFailsWith<ConflictoException> {
            PoliticaResiliencia.ejecutarConReintentos(maxIntentos = 3, delayFn = {}) {
                intentos++
                throw ConflictoException("Regla de negocio 409")
            }
        }
        assertEquals(1, intentos)
    }

    @Test fun `circuit breaker transiciona CLOSED a OPEN, HALF_OPEN y vuelve a CLOSED`() = runBlocking {
        var ahoraMs = 1000L
        val breaker = CircuitBreaker(
            nombre = "test-svc",
            ventanaTamano = 10,
            minimoMuestras = 5,
            umbralFalloPct = 50,
            cooldownMs = 15_000L,
            relojMs = { ahoraMs }
        )

        // 5 fallos consecutivos -> debe abrir el Circuit Breaker
        repeat(5) {
            assertFailsWith<ServicioTransitorioException> {
                PoliticaResiliencia.ejecutarResiliente(breaker, maxIntentos = 1, delayFn = {}) {
                    throw ServicioTransitorioException(503, "Base caída")
                }
            }
        }
        assertEquals(EstadoBreaker.OPEN, breaker.estadoActual())

        // Estando OPEN rechaza inmediatamente sin ejecutar el bloque
        var ejecutado = false
        assertFailsWith<CircuitBreakerAbiertoException> {
            PoliticaResiliencia.ejecutarResiliente(breaker, maxIntentos = 1, delayFn = {}) {
                ejecutado = true
                "no"
            }
        }
        assertFalse(ejecutado)

        // Avanza el reloj 15 segundos -> pasa a HALF_OPEN y al tener éxito vuelve a CLOSED
        ahoraMs += 15_000L
        assertEquals(EstadoBreaker.HALF_OPEN, breaker.estadoActual())

        val ok = PoliticaResiliencia.ejecutarResiliente(breaker, maxIntentos = 1, delayFn = {}) { "recuperado" }
        assertEquals("recuperado", ok)
        assertEquals(EstadoBreaker.CLOSED, breaker.estadoActual())
    }
}
