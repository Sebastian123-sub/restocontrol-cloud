package co.resto.nucleo.observabilidad

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.LayoutBase
import co.resto.nucleo.dominio.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.util.*
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import java.security.SecureRandom
import java.time.Instant

/** Layout de Logback que formatea cada evento de log en una sola línea JSON con trace_id y span_id. */
class JsonLogLayout : LayoutBase<ILoggingEvent>() {
    private fun esc(s: String): String = buildString(s.length + 8) {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }

    override fun doLayout(event: ILoggingEvent): String {
        val mdc = event.mdcPropertyMap
        val servicio = mdc["servicio"] ?: System.getProperty("SERVICE_NAME") ?: "restocontrol"
        val traceId = mdc["trace_id"] ?: "00000000000000000000000000000000"
        val spanId = mdc["span_id"] ?: "0000000000000000"
        val ts = Instant.ofEpochMilli(event.timeStamp).toString()
        val msg = event.formattedMessage ?: ""
        return """{"timestamp":"$ts","nivel":"${event.level}","logger":"${esc(servicio)}","class":"${esc(event.loggerName)}","trace_id":"$traceId","span_id":"$spanId","msg":"${esc(msg)}"}""" + "\n"
    }
}

object Telemetria {
    private val rng = SecureRandom()
    val TRACE_ID_KEY = AttributeKey<String>("rc_trace_id")
    val SPAN_ID_KEY = AttributeKey<String>("rc_span_id")
    val TRACEPARENT_KEY = AttributeKey<String>("rc_traceparent")
    val START_NS_KEY = AttributeKey<Long>("rc_start_ns")

    private fun hex(bytesLen: Int): String {
        val b = ByteArray(bytesLen)
        rng.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    private val HEX_32 = Regex("^[0-9a-fA-F]{32}$")
    private val HEX_16 = Regex("^[0-9a-fA-F]{16}$")
    private const val ZERO_TRACE = "00000000000000000000000000000000"
    private const val ZERO_SPAN = "0000000000000000"

    fun nuevoTraceId(): String = hex(16) // 32 caracteres hex
    fun nuevoSpanId(): String = hex(8)   // 16 caracteres hex

    /**
     * Valida y extrae trace_id según la especificación W3C Trace Context:
     * version(2 hex)-trace_id(32 hex != 0)-parent_id(16 hex != 0)-flags(2 hex).
     * Si la cabecera está ausente o es inválida, genera un trace_id nuevo.
     */
    fun parseTraceparent(header: String?): Pair<String, String> {
        if (!header.isNullOrBlank()) {
            val parts = header.trim().split("-")
            if (parts.size == 4 &&
                parts[0].length == 2 &&
                parts[0] != "ff" &&
                HEX_32.matches(parts[1]) &&
                parts[1].lowercase() != ZERO_TRACE &&
                HEX_16.matches(parts[2]) &&
                parts[2].lowercase() != ZERO_SPAN &&
                parts[3].length == 2
            ) {
                return parts[1].lowercase() to nuevoSpanId()
            }
        }
        return nuevoTraceId() to nuevoSpanId()
    }

    fun configurarLogs(nombreServicio: String) {
        System.setProperty("SERVICE_NAME", nombreServicio)
        MDC.put("servicio", nombreServicio)
    }
}

fun ApplicationCall.traceparentSaliente(): String =
    attributes.getOrNull(Telemetria.TRACEPARENT_KEY)
        ?: "00-${Telemetria.nuevoTraceId()}-${Telemetria.nuevoSpanId()}-01"

fun Application.instrumentar(nombreServicio: String) {
    val log = LoggerFactory.getLogger("http.$nombreServicio")

    val plugin = createApplicationPlugin("RestoTelemetria") {
        onCall { call ->
            val (traceId, spanId) = Telemetria.parseTraceparent(call.request.header("traceparent"))
            val traceparent = "00-$traceId-$spanId-01"
            call.attributes.put(Telemetria.TRACE_ID_KEY, traceId)
            call.attributes.put(Telemetria.SPAN_ID_KEY, spanId)
            call.attributes.put(Telemetria.TRACEPARENT_KEY, traceparent)
            call.attributes.put(Telemetria.START_NS_KEY, System.nanoTime())

            MDC.put("servicio", nombreServicio)
            MDC.put("trace_id", traceId)
            MDC.put("span_id", spanId)

            call.response.header("traceparent", traceparent)
            call.response.header("X-Trace-Id", traceId)
        }

        onCallRespond { call, _ ->
            val traceId = call.attributes.getOrNull(Telemetria.TRACE_ID_KEY) ?: ""
            val spanId = call.attributes.getOrNull(Telemetria.SPAN_ID_KEY) ?: ""
            MDC.put("servicio", nombreServicio)
            MDC.put("trace_id", traceId)
            MDC.put("span_id", spanId)
            val start = call.attributes.getOrNull(Telemetria.START_NS_KEY) ?: System.nanoTime()
            val ms = (System.nanoTime() - start) / 1_000_000.0
            val status = call.response.status()?.value ?: 200
            log.info("${call.request.httpMethod.value} ${call.request.path()} -> $status (${"%.1f".format(ms)} ms)")
        }
    }
    install(plugin)
}

fun Application.configurarComun() {
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; encodeDefaults = true; isLenient = true })
    }
    install(StatusPages) {
        fun err(e: Throwable) = mapOf("error" to (e.message ?: "Error"))
        exception<NoEncontradoException> { c, e -> c.respond(HttpStatusCode.NotFound, err(e)) }
        exception<ConflictoException> { c, e -> c.respond(HttpStatusCode.Conflict, err(e)) }
        exception<ProhibidoException> { c, e -> c.respond(HttpStatusCode.Forbidden, err(e)) }
        exception<SolicitudInvalidaException> { c, e -> c.respond(HttpStatusCode.UnprocessableEntity, err(e)) }
        exception<BadRequestException> { c, _ -> c.respond(HttpStatusCode.UnprocessableEntity, mapOf("error" to "Cuerpo de la petición inválido")) }
        exception<SerializationException> { c, _ -> c.respond(HttpStatusCode.UnprocessableEntity, mapOf("error" to "Cuerpo de la petición inválido")) }
        exception<DependenciaNoDisponibleException> { c, e -> c.respond(HttpStatusCode.ServiceUnavailable, err(e)) }
        exception<Throwable> { c, e ->
            c.application.log.error("Error no controlado", e)
            c.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Error interno"))
        }
    }
}
