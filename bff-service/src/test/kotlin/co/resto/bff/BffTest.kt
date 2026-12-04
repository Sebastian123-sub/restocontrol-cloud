package co.resto.bff

import co.resto.nucleo.dominio.Rol
import co.resto.nucleo.resiliencia.CircuitBreaker
import co.resto.nucleo.resiliencia.EstadoBreaker
import co.resto.nucleo.seguridad.generarTokenRS256
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import kotlin.test.*

class BffTest {
    @Test fun `agrega mesas y pedidos y propaga traceparent W3C`() = testApplication {
        var sawTrace = false
        val mockEngine = MockEngine { req ->
            if (!req.headers["traceparent"].isNullOrBlank()) sawTrace = true
            when {
                req.url.encodedPath == "/mesas" -> respond(
                    content = """[{"id":1,"numero":1,"capacidad":4,"estado":"OCUPADA"}]""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
                req.url.encodedPath == "/pedidos/activos" -> respond(
                    content = """[{"id":10,"mesaId":1,"estado":"LISTO"}]""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
                else -> respond("{}", HttpStatusCode.OK)
            }
        }
        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        application { moduloBff("http://cat", "http://ped", mockClient) }

        val resp = client.get("/v1/mesas") {
            header("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        assertTrue(sawTrace)
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", resp.headers["X-Trace-Id"])
        assertTrue(resp.bodyAsText().contains("LISTO"))
    }

    @Test fun `reintenta 503 con backoff y se recupera sin fallar`() = testApplication {
        var intentos = 0
        val mockEngine = MockEngine { req ->
            intentos++
            if (intentos < 2) {
                respond("""{"error":"Transitorio"}""", HttpStatusCode.ServiceUnavailable)
            } else {
                respond(
                    content = """[{"id":1,"nombre":"Bandeja","categoria":"Platos","precio":32000.0,"disponible":true}]""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
            }
        }
        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        application { moduloBff("http://cat", "http://ped", mockClient) }

        val resp = client.get("/productos")
        assertEquals(HttpStatusCode.OK, resp.status)
        assertEquals(2, intentos)
    }

    @Test fun `circuit breaker OPEN y degradacion graceful en GET mesas`() = testApplication {
        val breakerPed = CircuitBreaker("rc-pedidos", minimoMuestras = 2, umbralFalloPct = 50)
        var llamadasPedidos = 0

        val mockEngine = MockEngine { req ->
            when {
                req.url.encodedPath == "/mesas" -> respond(
                    content = """[{"id":1,"numero":1,"capacidad":4,"estado":"LIBRE"}]""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                )
                else -> {
                    llamadasPedidos++
                    respond(
                        content = """{"error":"Caído"}""",
                        status = HttpStatusCode.ServiceUnavailable,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    )
                }
            }
        }
        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        application { moduloBff("http://cat", "http://ped", mockClient, breakerPedidosOverride = breakerPed) }

        // Dos peticiones provocan apertura del breaker en rc-pedidos
        repeat(2) {
            val r = client.get("/mesas")
            assertEquals(HttpStatusCode.OK, r.status)
            assertEquals("true", r.headers["X-Degraded"])
        }
        assertEquals(EstadoBreaker.OPEN, breakerPed.estadoActual())

        val llamadasAntes = llamadasPedidos
        // En estado OPEN, la petición /pedidos/1 falla rápido (503 + X-Circuit-Breaker: OPEN) sin llamar a rc-pedidos
        val openResp = client.get("/pedidos/1")
        assertEquals(HttpStatusCode.ServiceUnavailable, openResp.status)
        assertEquals("OPEN", openResp.headers["X-Circuit-Breaker"])
        assertEquals(llamadasAntes, llamadasPedidos)

        // Y GET /mesas sigue degradando gracefully con X-Degraded: true y X-Circuit-Breaker: OPEN
        val degradedResp = client.get("/mesas")
        assertEquals(HttpStatusCode.OK, degradedResp.status)
        assertEquals("true", degradedResp.headers["X-Degraded"])
        assertEquals("OPEN", degradedResp.headers["X-Circuit-Breaker"])
    }

    @Test fun `sondas health live y ready del BFF devuelven 200 cuando los core estan listos y 503 si uno cae`() = testApplication {
        var pedidosReady = true
        val mockEngine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/health/ready" -> {
                    val esPedidos = req.url.host == "ped"
                    if (!esPedidos || pedidosReady) {
                        respond("""{"estado":"ready","servicio":"core"}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                    } else {
                        respond("""{"estado":"not_ready","servicio":"rc-pedidos"}""", HttpStatusCode.ServiceUnavailable, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                    }
                }
                else -> respond("{}", HttpStatusCode.OK)
            }
        }
        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        application { moduloBff("http://cat", "http://ped", mockClient) }

        val live = client.get("/health/live")
        assertEquals(HttpStatusCode.OK, live.status)
        assertNotNull(live.headers["traceparent"])
        assertNotNull(live.headers["X-Trace-Id"])

        assertEquals(HttpStatusCode.OK, client.get("/health/ready").status)

        pedidosReady = false
        val notReady = client.get("/health/ready")
        assertEquals(HttpStatusCode.ServiceUnavailable, notReady.status)
        assertTrue(notReady.bodyAsText().contains("not_ready"))
    }

    @Test fun `BFF valida JWT RS256 en el borde y rechaza 401 sin token y 403 sin scope`() = testApplication {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pub = kp.public as RSAPublicKey
        val priv = kp.private as RSAPrivateKey

        val mockEngine = MockEngine { req ->
            when (req.url.encodedPath) {
                "/mesas" -> respond("""[{"id":1,"numero":1,"capacidad":4,"estado":"LIBRE"}]""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                "/pedidos/activos" -> respond("[]", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
                else -> respond("{}", HttpStatusCode.OK)
            }
        }
        val mockClient = HttpClient(mockEngine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        application { moduloBff("http://cat", "http://ped", mockClient, publicKeyOverride = pub) }

        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/mesas").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/mesas") {
            header(HttpHeaders.Authorization, "Bearer token.invalido")
        }.status)

        val sinScope = generarTokenRS256(priv, 1, "Ana", Rol.MESERO, scopes = listOf("pedidos:leer"))
        assertEquals(HttpStatusCode.Forbidden, client.get("/v1/mesas") {
            header(HttpHeaders.Authorization, "Bearer $sinScope")
        }.status)

        val valido = generarTokenRS256(priv, 1, "Ana", Rol.MESERO)
        assertEquals(HttpStatusCode.OK, client.get("/v1/mesas") {
            header(HttpHeaders.Authorization, "Bearer $valido")
        }.status)
    }
}
