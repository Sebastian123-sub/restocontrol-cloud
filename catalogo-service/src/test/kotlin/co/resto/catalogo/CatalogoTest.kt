package co.resto.catalogo

import co.resto.nucleo.db.NeonDb
import co.resto.nucleo.dominio.Rol
import co.resto.nucleo.seguridad.RsaKeys
import co.resto.nucleo.seguridad.generarTokenRS256
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import java.util.Date
import kotlin.test.*

class CatalogoTest {
    private val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val pub = kp.public as RSAPublicKey
    private val priv = kp.private as RSAPrivateKey

    private fun testDbUrl() = "jdbc:h2:mem:cat_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1"

    @Test fun `health live y ready devuelven 200 y ready devuelve 503 si la BD falla`() = testApplication {
        val ds = NeonDb.init("classpath:db/catalogo", databaseUrlOverride = testDbUrl()) {
            CatalogoService.sembrar("ClaveDemoSegura2026")
        }
        application { moduloCatalogo(ds, pub, priv) }

        val live = client.get("/health/live")
        assertEquals(HttpStatusCode.OK, live.status)
        assertNotNull(live.headers["traceparent"])
        assertNotNull(live.headers["X-Trace-Id"])
        assertEquals(HttpStatusCode.OK, client.get("/health/ready").status)

        (ds as com.zaxxer.hikari.HikariDataSource).close()
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/health/ready").status)
    }

    @Test fun `sembrar rechaza clave vacia o corta sin usar clave por defecto`() {
        NeonDb.init("classpath:db/catalogo", databaseUrlOverride = testDbUrl())
        assertFailsWith<IllegalStateException> { CatalogoService.sembrar("") }
        assertFailsWith<IllegalStateException> { CatalogoService.sembrar("1234567") }
    }

    @Test fun `login y pruebas de ataque JWT RS256 y RBAC`() = testApplication {
        val ds = NeonDb.init("classpath:db/catalogo", databaseUrlOverride = testDbUrl())
        val clavePrueba = "ClaveDemoSegura2026"
        CatalogoService.sembrar(clavePrueba)
        application { moduloCatalogo(ds, pub, priv) }

        // 1. Login válido emite JWT RS256
        val loginResp = client.post("/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"usuario":"admin","clave":"$clavePrueba"}""")
        }
        assertEquals(HttpStatusCode.OK, loginResp.status)
        assertNotNull(loginResp.headers["X-Trace-Id"])
        assertNotNull(loginResp.headers["traceparent"])

        // 2. Petición sin token -> 401
        assertEquals(HttpStatusCode.Unauthorized, client.get("/mesas").status)

        // 3. Token con alg=none -> 401
        val headerNone = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"alg":"none","typ":"JWT"}""".toByteArray())
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"iss":"restocontrol","aud":"restocontrol-api","uid":1,"rol":"ADMIN","exp":9999999999}""".toByteArray())
        assertEquals(HttpStatusCode.Unauthorized, client.get("/mesas") {
            header(HttpHeaders.Authorization, "Bearer $headerNone.$payload.")
        }.status)

        // 4. Token con otra audiencia -> 401
        val badAud = generarTokenRS256(priv, 1, "Ana", Rol.MESERO, audiencia = "otra-app")
        assertEquals(HttpStatusCode.Unauthorized, client.get("/mesas") {
            header(HttpHeaders.Authorization, "Bearer $badAud")
        }.status)

        // 5. Token expirado -> 401
        val expToken = generarTokenRS256(priv, 1, "Ana", Rol.MESERO, expiresAt = Instant.now().minusSeconds(120))
        assertEquals(HttpStatusCode.Unauthorized, client.get("/mesas") {
            header(HttpHeaders.Authorization, "Bearer $expToken")
        }.status)

        // 6. Token firmado con otra clave privada -> 401
        val otraPriv = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private as RSAPrivateKey
        val fakeSig = generarTokenRS256(otraPriv, 1, "Ana", Rol.MESERO)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/mesas") {
            header(HttpHeaders.Authorization, "Bearer $fakeSig")
        }.status)

        // 7. Token sin expiración -> 401
        val noExp = JWT.create().withIssuer("restocontrol").withAudience(RsaKeys.audiencia())
            .withClaim("uid", 1L).withClaim("rol", "MESERO").sign(Algorithm.RSA256(null, priv))
        assertEquals(HttpStatusCode.Unauthorized, client.get("/mesas") {
            header(HttpHeaders.Authorization, "Bearer $noExp")
        }.status)

        // 8. RBAC: Mesero intentando crear producto -> 403
        val meseroToken = generarTokenRS256(priv, 1, "Ana", Rol.MESERO)
        val forbiddenResp = client.post("/productos") {
            header(HttpHeaders.Authorization, "Bearer $meseroToken")
            contentType(ContentType.Application.Json)
            setBody("""{"nombre":"Test","categoria":"Entradas","precio":1000}""")
        }
        assertEquals(HttpStatusCode.Forbidden, forbiddenResp.status)

        // 8b. Scopes (C3): Admin sin scope productos:escribir -> 403
        val adminSinScope = generarTokenRS256(priv, 4, "Admin", Rol.ADMIN, scopes = listOf("productos:leer"))
        val sinScopeResp = client.post("/productos") {
            header(HttpHeaders.Authorization, "Bearer $adminSinScope")
            contentType(ContentType.Application.Json)
            setBody("""{"nombre":"SinScope","categoria":"Entradas","precio":1000}""")
        }
        assertEquals(HttpStatusCode.Forbidden, sinScopeResp.status)

        // 9. Admin con rol y scope creando producto -> 201
        val adminToken = generarTokenRS256(priv, 4, "Admin", Rol.ADMIN)
        val okResp = client.post("/productos") {
            header(HttpHeaders.Authorization, "Bearer $adminToken")
            contentType(ContentType.Application.Json)
            setBody("""{"nombre":"Ajiaco","categoria":"Platos fuertes","precio":26000}""")
        }
        assertEquals(HttpStatusCode.Created, okResp.status)
    }
}
