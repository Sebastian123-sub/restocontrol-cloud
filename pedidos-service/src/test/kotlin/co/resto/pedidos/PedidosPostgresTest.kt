package co.resto.pedidos

import co.resto.nucleo.PedidoDto
import co.resto.nucleo.db.NeonDb
import co.resto.nucleo.dominio.Rol
import co.resto.nucleo.seguridad.generarTokenRS256
import com.zaxxer.hikari.HikariDataSource
import io.ktor.client.call.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import kotlin.test.*

/**
 * Pruebas de integración contra PostgreSQL real para rc-pedidos (Criterios B2, B4 y D2).
 * Verifica la migración Flyway real (incluyendo índice único parcial uq_pedido_mesa_activo),
 * anti-BOLA (404), validación de scopes (403) y pago atómico persistido en PostgreSQL.
 */
class PedidosPostgresTest {
    private val pgUrl = System.getenv("TEST_POSTGRES_PEDIDOS_URL")?.takeIf { it.isNotBlank() }
    private val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val pub = kp.public as RSAPublicKey
    private val priv = kp.private as RSAPrivateKey

    @Test
    fun `postgresql real - flyway con indice parcial, anti-BOLA, scopes y pago atomico`() = testApplication {
        assumeTrue(pgUrl != null, "Omitida: define TEST_POSTGRES_PEDIDOS_URL para ejecutar contra PostgreSQL real")
        val ds = NeonDb.init("classpath:db/pedidos", databaseUrlOverride = pgUrl!!)
        val fakeCat = FakeCatalogoCliente()
        application { moduloPedidos(ds, pub, fakeCat) }

        val api = createClient { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }

        assertEquals(HttpStatusCode.OK, api.get("/health/ready").status)

        val mesaId = (System.currentTimeMillis() % 100_000L) + 100L
        val meseroA = generarTokenRS256(priv, 1, "Ana", Rol.MESERO)
        val meseroB = generarTokenRS256(priv, 2, "Pedro", Rol.MESERO)
        val meseroSinScope = generarTokenRS256(priv, 1, "Ana", Rol.MESERO, scopes = listOf("pedidos:leer"))
        val cocinero = generarTokenRS256(priv, 3, "Luis", Rol.COCINERO)
        val cajero = generarTokenRS256(priv, 4, "Carla", Rol.CAJERO)

        // 1. Token sin scope pedidos:escribir -> 403
        assertEquals(HttpStatusCode.Forbidden, api.post("/pedidos") {
            header(HttpHeaders.Authorization, "Bearer $meseroSinScope")
            contentType(ContentType.Application.Json)
            setBody("""{"mesaId":$mesaId}""")
        }.status)

        // 2. Abrir comanda en PostgreSQL real -> 201
        val abrir = api.post("/pedidos") {
            header(HttpHeaders.Authorization, "Bearer $meseroA")
            contentType(ContentType.Application.Json)
            setBody("""{"mesaId":$mesaId}""")
        }
        assertEquals(HttpStatusCode.Created, abrir.status)
        val pedido = abrir.body<PedidoDto>()

        // 3. Anti-duplicados (índice parcial PostgreSQL) -> 409
        assertEquals(HttpStatusCode.Conflict, api.post("/pedidos") {
            header(HttpHeaders.Authorization, "Bearer $meseroA")
            contentType(ContentType.Application.Json)
            setBody("""{"mesaId":$mesaId}""")
        }.status)

        // 4. Anti-BOLA -> 404
        assertEquals(HttpStatusCode.NotFound, api.get("/pedidos/${pedido.id}") {
            header(HttpHeaders.Authorization, "Bearer $meseroB")
        }.status)

        // 5. Flujo completo + pago atómico persistido en tabla pagos de PostgreSQL
        assertEquals(HttpStatusCode.Created, api.post("/pedidos/${pedido.id}/lineas") {
            header(HttpHeaders.Authorization, "Bearer $meseroA")
            contentType(ContentType.Application.Json)
            setBody("""{"productoId":1,"cantidad":2}""")
        }.status)
        assertEquals(HttpStatusCode.OK, api.post("/pedidos/${pedido.id}/enviar") { header(HttpHeaders.Authorization, "Bearer $meseroA") }.status)
        assertEquals(HttpStatusCode.OK, api.post("/pedidos/${pedido.id}/listo") { header(HttpHeaders.Authorization, "Bearer $cocinero") }.status)
        assertEquals(HttpStatusCode.OK, api.post("/pedidos/${pedido.id}/entregar") { header(HttpHeaders.Authorization, "Bearer $meseroA") }.status)
        assertEquals(HttpStatusCode.Created, api.post("/pedidos/${pedido.id}/pago") {
            header(HttpHeaders.Authorization, "Bearer $cajero")
            contentType(ContentType.Application.Json)
            setBody("""{"metodo":"TARJETA","propinaPct":0.10}""")
        }.status)
        assertEquals("LIBRE", fakeCat.mesaEstado)

        (ds as HikariDataSource).close()
    }
}
