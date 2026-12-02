package co.resto.catalogo

import co.resto.nucleo.ProductoDto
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
 * Pruebas de integración contra PostgreSQL real (Criterios B4 y D2).
 * Se ejecutan automáticamente en GitHub Actions (servicio postgres:16) o localmente
 * definiendo TEST_POSTGRES_CATALOGO_URL (por ejemplo contra Docker o una Branch temporal de Neon).
 */
class CatalogoPostgresTest {
    private val pgUrl = System.getenv("TEST_POSTGRES_CATALOGO_URL")?.takeIf { it.isNotBlank() }
    private val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val pub = kp.public as RSAPublicKey
    private val priv = kp.private as RSAPrivateKey

    @Test
    fun `postgresql real - flyway, health ready y CRUD persistente en catalogo`() = testApplication {
        assumeTrue(pgUrl != null, "Omitida: define TEST_POSTGRES_CATALOGO_URL para ejecutar contra PostgreSQL real")
        val ds = NeonDb.init("classpath:db/catalogo", databaseUrlOverride = pgUrl!!)
        CatalogoService.sembrar("ClavePgTest2026!")
        application { moduloCatalogo(ds, pub, priv) }

        val api = createClient { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }

        // 1. Sonda /health/ready contra PostgreSQL real -> 200 OK
        assertEquals(HttpStatusCode.OK, api.get("/health/ready").status)

        // 2. CRUD real: crear -> consultar -> editar -> cambiar disponibilidad
        val adminToken = generarTokenRS256(priv, 4, "Admin", Rol.ADMIN)
        val creado = api.post("/productos") {
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"nombre":"Ceviche PG ${System.nanoTime()}","categoria":"Entradas","precio":24000}""")
        }
        assertEquals(HttpStatusCode.Created, creado.status)
        val prod = creado.body<ProductoDto>()

        val editado = api.put("/productos/${prod.id}") {
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"nombre":"${prod.nombre} Especial","categoria":"Entradas","precio":26500,"disponible":true}""")
        }
        assertEquals(HttpStatusCode.OK, editado.status)
        assertEquals(26500.0, editado.body<ProductoDto>().precio)

        val desactivado = api.patch("/productos/${prod.id}/disponibilidad") {
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"disponible":false}""")
        }
        assertEquals(HttpStatusCode.OK, desactivado.status)
        assertFalse(desactivado.body<ProductoDto>().disponible)

        (ds as HikariDataSource).close()
    }

    @Test
    fun `postgresql real - login bcrypt, JWT RS256 y validacion de scopes 403`() = testApplication {
        assumeTrue(pgUrl != null, "Omitida: define TEST_POSTGRES_CATALOGO_URL para ejecutar contra PostgreSQL real")
        val ds = NeonDb.init("classpath:db/catalogo", databaseUrlOverride = pgUrl!!)
        CatalogoService.sembrar("ClavePgTest2026!")
        application { moduloCatalogo(ds, pub, priv) }

        val loginOk = client.post("/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"usuario":"ana","clave":"ClavePgTest2026!"}""")
        }
        assertEquals(HttpStatusCode.OK, loginOk.status)

        // Token válido de rol ADMIN pero SIN scope usuarios:admin -> 403
        val sinScope = generarTokenRS256(priv, 4, "Admin", Rol.ADMIN, scopes = listOf("productos:leer"))
        val resp403 = client.get("/usuarios") {
            header(HttpHeaders.Authorization, "Bearer $sinScope")
        }
        assertEquals(HttpStatusCode.Forbidden, resp403.status)

        (ds as HikariDataSource).close()
    }
}
