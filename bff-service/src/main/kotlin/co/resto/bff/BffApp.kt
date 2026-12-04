package co.resto.bff

import co.resto.nucleo.MesaDto
import co.resto.nucleo.PedidoActivoResumenDto
import co.resto.nucleo.SaludDto
import co.resto.nucleo.observabilidad.Telemetria
import co.resto.nucleo.observabilidad.configurarComun
import co.resto.nucleo.observabilidad.instrumentar
import co.resto.nucleo.observabilidad.traceparentSaliente
import co.resto.nucleo.resiliencia.*
import co.resto.nucleo.seguridad.configurarSeguridadRS256
import co.resto.nucleo.seguridad.requerirScope
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.security.interfaces.RSAPublicKey

private const val SERVICIO = "rc-bff"

fun main() {
    Telemetria.configurarLogs(SERVICIO)
    val puerto = System.getenv("PORT")?.toIntOrNull() ?: 8080
    embeddedServer(Netty, port = puerto, host = "0.0.0.0", module = Application::moduloBff).start(wait = true)
}

fun Application.moduloBff(
    urlCatalogoOverride: String? = null,
    urlPedidosOverride: String? = null,
    httpClientOverride: HttpClient? = null,
    breakerCatalogoOverride: CircuitBreaker? = null,
    breakerPedidosOverride: CircuitBreaker? = null,
    publicKeyOverride: RSAPublicKey? = null
) {
    val urlCatalogo = (urlCatalogoOverride
        ?: System.getenv("RC_URL_CATALOGO")?.takeIf { it.isNotBlank() }
        ?: error("Falta la variable de entorno RC_URL_CATALOGO")).trimEnd('/')
    val urlPedidos = (urlPedidosOverride
        ?: System.getenv("RC_URL_PEDIDOS")?.takeIf { it.isNotBlank() }
        ?: error("Falta la variable de entorno RC_URL_PEDIDOS")).trimEnd('/')

    val connectMs = System.getenv("RC_TIMEOUT_CONEXION_MS")?.toLongOrNull() ?: 15_000L
    val readMs = System.getenv("RC_TIMEOUT_LECTURA_MS")?.toLongOrNull() ?: 60_000L

    fun nuevoClienteHttp() = HttpClient(CIO) {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; isLenient = true })
        }
        install(HttpTimeout) {
            connectTimeoutMillis = connectMs
            requestTimeoutMillis = readMs
            socketTimeoutMillis = readMs
        }
    }

    // Un cliente (pool = bulkhead) y un Circuit Breaker independiente por dependencia
    val clientCatalogo = httpClientOverride ?: nuevoClienteHttp()
    val clientPedidos = httpClientOverride ?: nuevoClienteHttp()

    val breakerCatalogo = breakerCatalogoOverride ?: CircuitBreaker("rc-catalogo")
    val breakerPedidos = breakerPedidosOverride ?: CircuitBreaker("rc-pedidos")

    val validarJwtEnBorde = publicKeyOverride != null || !System.getenv("RC_JWT_PUBLIC_KEY").isNullOrBlank()

    instrumentar(SERVICIO)
    configurarComun()
    if (validarJwtEnBorde) {
        configurarSeguridadRS256(publicKeyOverride)
    }
    rutasBff(clientCatalogo, clientPedidos, urlCatalogo, urlPedidos, breakerCatalogo, breakerPedidos, validarJwtEnBorde)
}

fun Application.rutasBff(
    clientCatalogo: HttpClient,
    clientPedidos: HttpClient,
    urlCatalogo: String,
    urlPedidos: String,
    breakerCatalogo: CircuitBreaker,
    breakerPedidos: CircuitBreaker,
    validarJwtEnBorde: Boolean = false
) {
    val log = LoggerFactory.getLogger(SERVICIO)

    /** Ejecuta una llamada HTTP con Circuit Breaker, Backoff Exponencial y Jitter (solo reintenta 502/503/504 o red; máx 2 intentos en esta sola capa). */
    suspend fun llamarConResiliencia(
        breaker: CircuitBreaker,
        bloque: suspend () -> HttpResponse
    ): HttpResponse = PoliticaResiliencia.ejecutarResiliente(breaker, maxIntentos = 2) {
        val resp = bloque()
        if (resp.status.value in PoliticaResiliencia.CODIGOS_REINTENTABLES) {
            throw ServicioTransitorioException(resp.status.value, "${breaker.nombre} respondió ${resp.status.value}")
        }
        resp
    }

    /** Reenvía una petición HTTP preservando método, query, cuerpo, Authorization y traceparent (normalizando prefijo /v1). */
    suspend fun reenviar(call: ApplicationCall, cli: HttpClient, targetBase: String, breaker: CircuitBreaker) {
        val rawUri = call.request.uri
        val pathConQuery = when {
            rawUri.startsWith("/v1/") -> rawUri.removePrefix("/v1")
            rawUri.startsWith("/v1?") -> "/" + rawUri.removePrefix("/v1")
            rawUri == "/v1" -> "/"
            else -> rawUri
        }
        val destino = "$targetBase$pathConQuery"
        val metodo = call.request.httpMethod
        val auth = call.request.header(HttpHeaders.Authorization)
        val trace = call.traceparentSaliente()
        val reqBody = if (metodo in setOf(HttpMethod.Post, HttpMethod.Put, HttpMethod.Patch)) {
            call.receive<ByteArray>()
        } else {
            null
        }
        val reqContentType = call.request.contentType()

        val resp: HttpResponse = try {
            llamarConResiliencia(breaker) {
                cli.request(destino) {
                    method = metodo
                    auth?.let { header(HttpHeaders.Authorization, it) }
                    header("traceparent", trace)
                    if (reqBody != null && reqBody.isNotEmpty()) {
                        contentType(if (reqContentType == ContentType.Any) ContentType.Application.Json else reqContentType)
                        setBody(reqBody)
                    }
                }
            }
        } catch (e: CircuitBreakerAbiertoException) {
            log.warn("Circuit Breaker OPEN bloqueó llamada a $destino")
            call.response.header("X-Circuit-Breaker", "OPEN")
            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "Servicio ${e.servicio} temporalmente en contingencia"))
            return
        } catch (e: Exception) {
            log.warn("Falla comunicando con $destino tras reintentos: ${e.message}")
            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "Servicio aguas abajo no disponible"))
            return
        }

        val bytes = resp.readRawBytes()
        val ct = resp.contentType() ?: ContentType.Application.Json
        call.respondBytes(bytes = bytes, contentType = ct, status = resp.status)
    }

    fun Route.registrarRutasProtegidas() {
        // ---- Agregación en paralelo con Circuit Breaker + Reintentos + Degradación Graceful
        get("/mesas") {
            if (validarJwtEnBorde) {
                call.principal<JWTPrincipal>()!!.requerirScope("mesas:leer")
            }
            val auth = call.request.header(HttpHeaders.Authorization)
            val trace = call.traceparentSaliente()
            coroutineScope {
                val mesasDeferred = async {
                    llamarConResiliencia(breakerCatalogo) {
                        clientCatalogo.get("$urlCatalogo/mesas") {
                            auth?.let { header(HttpHeaders.Authorization, it) }
                            header("traceparent", trace)
                        }
                    }
                }
                val activosDeferred = async {
                    runCatching {
                        llamarConResiliencia(breakerPedidos) {
                            clientPedidos.get("$urlPedidos/pedidos/activos") {
                                auth?.let { header(HttpHeaders.Authorization, it) }
                                header("traceparent", trace)
                            }
                        }
                    }.getOrNull()
                }

                val mesasResp = try {
                    mesasDeferred.await()
                } catch (e: CircuitBreakerAbiertoException) {
                    call.response.header("X-Circuit-Breaker", "OPEN")
                    call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "Catálogo en contingencia (Breaker OPEN)"))
                    return@coroutineScope
                } catch (e: Exception) {
                    log.warn("Catálogo no disponible en /mesas: ${e.message}")
                    call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "Servicio de catálogo no disponible"))
                    return@coroutineScope
                }

                if (!mesasResp.status.isSuccess()) {
                    call.respondBytes(
                        bytes = mesasResp.readRawBytes(),
                        contentType = mesasResp.contentType() ?: ContentType.Application.Json,
                        status = mesasResp.status
                    )
                    return@coroutineScope
                }

                val mesas: List<MesaDto> = mesasResp.body()
                val activosResp = activosDeferred.await()
                if (activosResp == null || !activosResp.status.isSuccess()) {
                    log.warn("Degradación en /mesas: rc-pedidos no respondió (breaker=${breakerPedidos.estadoActual()}), retornando solo catálogo")
                    call.response.header("X-Degraded", "true")
                    call.response.header("X-Circuit-Breaker", breakerPedidos.estadoActual().name)
                    call.respond(mesas)
                } else {
                    val activos: List<PedidoActivoResumenDto> = activosResp.body()
                    val mapa = activos.associateBy { it.mesaId }
                    val enriquecidas = mesas.map { m ->
                        val p = mapa[m.id]
                        if (p != null) m.copy(pedidoId = p.id, pedidoEstado = p.estado) else m
                    }
                    call.respond(enriquecidas)
                }
            }
        }

        // ---- Rutas hacia rc-catalogo
        get("/productos") { reenviar(call, clientCatalogo, urlCatalogo, breakerCatalogo) }
        get("/productos/{id}") { reenviar(call, clientCatalogo, urlCatalogo, breakerCatalogo) }
        post("/productos") { reenviar(call, clientCatalogo, urlCatalogo, breakerCatalogo) }
        put("/productos/{id}") { reenviar(call, clientCatalogo, urlCatalogo, breakerCatalogo) }
        patch("/productos/{id}/disponibilidad") { reenviar(call, clientCatalogo, urlCatalogo, breakerCatalogo) }
        get("/usuarios") { reenviar(call, clientCatalogo, urlCatalogo, breakerCatalogo) }
        post("/usuarios") { reenviar(call, clientCatalogo, urlCatalogo, breakerCatalogo) }

        // ---- Rutas hacia rc-pedidos
        get("/mesas/{id}/pedido-activo") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        post("/pedidos") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        get("/pedidos/cocina") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        get("/pedidos/listos") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        get("/pedidos/{id}") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        post("/pedidos/{id}/lineas") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        patch("/pedidos/{id}/lineas/{lineaId}") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        delete("/pedidos/{id}/lineas/{lineaId}") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        post("/pedidos/{id}/enviar") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        post("/pedidos/{id}/entregar") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        post("/pedidos/{id}/cancelar") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        post("/pedidos/{id}/listo") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        get("/pedidos/{id}/cuenta") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        post("/pedidos/{id}/pago") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        get("/pedidos/{id}/recibo.pdf") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
        get("/reportes/{ruta}") { reenviar(call, clientPedidos, urlPedidos, breakerPedidos) }
    }

    fun Route.registrarRutasApi() {
        post("/auth/login") { reenviar(call, clientCatalogo, urlCatalogo, breakerCatalogo) }
        if (validarJwtEnBorde) {
            authenticate("auth-jwt") { registrarRutasProtegidas() }
        } else {
            registrarRutasProtegidas()
        }
    }

    routing {
        get("/salud") { call.respond(SaludDto("ok", SERVICIO)) }
        get("/health/live") { call.respond(SaludDto("ok", SERVICIO)) }
        get("/health/ready") {
            val trace = call.traceparentSaliente()
            val (catOk, pedOk) = coroutineScope {
                val a = async {
                    runCatching {
                        clientCatalogo.get("$urlCatalogo/health/ready") { header("traceparent", trace) }.status.isSuccess()
                    }.getOrDefault(false)
                }
                val b = async {
                    runCatching {
                        clientPedidos.get("$urlPedidos/health/ready") { header("traceparent", trace) }.status.isSuccess()
                    }.getOrDefault(false)
                }
                a.await() to b.await()
            }
            if (catOk && pedOk) {
                call.respond(HttpStatusCode.OK, SaludDto("ready", SERVICIO))
            } else {
                call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    SaludDto("not_ready", SERVICIO, "catalogo=$catOk, pedidos=$pedOk")
                )
            }
        }

        // Rutas oficiales versionadas /v1 (Criterio C1) + alias en raíz para retrocompatibilidad
        route("/v1") { registrarRutasApi() }
        registrarRutasApi()
    }
}
