package co.resto.pedidos

import co.resto.nucleo.MesaDto
import co.resto.nucleo.MesaEstadoReq
import co.resto.nucleo.ProductoDto
import co.resto.nucleo.dominio.DependenciaNoDisponibleException
import co.resto.nucleo.dominio.NoEncontradoException
import co.resto.nucleo.resiliencia.CircuitBreaker
import co.resto.nucleo.resiliencia.CircuitBreakerAbiertoException
import co.resto.nucleo.resiliencia.PoliticaResiliencia
import co.resto.nucleo.resiliencia.ServicioTransitorioException
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.Json

/** Contrato para comunicación entre servicios Core (rc-pedidos -> rc-catalogo vía HTTP, nunca leyendo su BD). */
interface CatalogoCliente {
    suspend fun obtenerMesa(mesaId: Long, authHeader: String, traceparent: String): MesaDto
    suspend fun cambiarEstadoMesa(mesaId: Long, estado: String, authHeader: String, traceparent: String)
    suspend fun obtenerProducto(productoId: Long, authHeader: String, traceparent: String): ProductoDto
}

class CatalogoHttpCliente(
    baseUrlRaw: String,
    private val breaker: CircuitBreaker = CircuitBreaker("rc-catalogo-cliente")
) : CatalogoCliente {
    private val baseUrl = baseUrlRaw.trimEnd('/')
    private val client = HttpClient(CIO) {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; isLenient = true })
        }
        install(HttpTimeout) {
            connectTimeoutMillis = System.getenv("RC_TIMEOUT_CONEXION_MS")?.toLongOrNull() ?: 15_000L
            requestTimeoutMillis = System.getenv("RC_TIMEOUT_LECTURA_MS")?.toLongOrNull() ?: 60_000L
            socketTimeoutMillis = System.getenv("RC_TIMEOUT_LECTURA_MS")?.toLongOrNull() ?: 60_000L
        }
    }

    private suspend fun <T> ejecutar(bloque: suspend () -> T): T = try {
        PoliticaResiliencia.ejecutarResiliente(breaker, maxIntentos = 1) { bloque() }
    } catch (e: CircuitBreakerAbiertoException) {
        throw DependenciaNoDisponibleException("Circuit Breaker OPEN para catálogo")
    }

    override suspend fun obtenerMesa(mesaId: Long, authHeader: String, traceparent: String): MesaDto = ejecutar {
        val resp = try {
            client.get("$baseUrl/mesas/$mesaId") {
                header(HttpHeaders.Authorization, authHeader)
                header("traceparent", traceparent)
            }
        } catch (e: Exception) {
            throw DependenciaNoDisponibleException("Servicio de catálogo no disponible: ${e.message}")
        }
        if (resp.status.value in PoliticaResiliencia.CODIGOS_REINTENTABLES) {
            throw ServicioTransitorioException(resp.status.value, "Catálogo respondió ${resp.status.value}")
        }
        if (resp.status == HttpStatusCode.NotFound) throw NoEncontradoException("Mesa no encontrada")
        if (!resp.status.isSuccess()) throw DependenciaNoDisponibleException("Error consultando mesa en catálogo (${resp.status.value})")
        resp.body()
    }

    override suspend fun cambiarEstadoMesa(mesaId: Long, estado: String, authHeader: String, traceparent: String) = ejecutar {
        val resp = try {
            client.patch("$baseUrl/mesas/$mesaId/estado") {
                header(HttpHeaders.Authorization, authHeader)
                header("traceparent", traceparent)
                contentType(ContentType.Application.Json)
                setBody(MesaEstadoReq(estado))
            }
        } catch (e: Exception) {
            throw DependenciaNoDisponibleException("No se pudo actualizar mesa en catálogo: ${e.message}")
        }
        if (resp.status.value in PoliticaResiliencia.CODIGOS_REINTENTABLES) {
            throw ServicioTransitorioException(resp.status.value, "Catálogo respondió ${resp.status.value}")
        }
        if (!resp.status.isSuccess()) {
            throw DependenciaNoDisponibleException("Error actualizando mesa en catálogo (${resp.status.value})")
        }
    }

    override suspend fun obtenerProducto(productoId: Long, authHeader: String, traceparent: String): ProductoDto = ejecutar {
        val resp = try {
            client.get("$baseUrl/productos/$productoId") {
                header(HttpHeaders.Authorization, authHeader)
                header("traceparent", traceparent)
            }
        } catch (e: Exception) {
            throw DependenciaNoDisponibleException("Servicio de catálogo no disponible: ${e.message}")
        }
        if (resp.status.value in PoliticaResiliencia.CODIGOS_REINTENTABLES) {
            throw ServicioTransitorioException(resp.status.value, "Catálogo respondió ${resp.status.value}")
        }
        if (resp.status == HttpStatusCode.NotFound) throw NoEncontradoException("Producto no encontrado")
        if (!resp.status.isSuccess()) throw DependenciaNoDisponibleException("Error consultando producto en catálogo (${resp.status.value})")
        resp.body()
    }
}
