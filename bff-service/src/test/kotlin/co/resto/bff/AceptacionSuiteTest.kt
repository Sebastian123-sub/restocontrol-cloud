package co.resto.bff

import co.resto.catalogo.CatalogoService
import co.resto.catalogo.moduloCatalogo
import co.resto.nucleo.LoginRes
import co.resto.nucleo.MesaDto
import co.resto.nucleo.MesaEstadoReq
import co.resto.nucleo.PedidoDto
import co.resto.nucleo.ProductoDto
import co.resto.nucleo.dominio.DependenciaNoDisponibleException
import co.resto.nucleo.dominio.NoEncontradoException
import co.resto.nucleo.dominio.Rol
import co.resto.nucleo.seguridad.generarTokenRS256
import co.resto.pedidos.CatalogoCliente
import co.resto.pedidos.moduloPedidos
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.sql.Database
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import kotlin.test.*

/**
 * Suite automatizada de los 10 casos de prueba de aceptación (Criterio G1)
 * ejecutada de extremo a extremo a través del BFF (rc-bff -> rc-catalogo + rc-pedidos)
 * con JWT RS256, trazas W3C traceparent, bcrypt, RBAC, anti-BOLA y pago atómico.
 */
class AceptacionSuiteTest {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val claveDemo = "ClaveAceptacion2026!"

    private fun crearBaseDatosIntegrada(): HikariDataSource {
        val ds = HikariDataSource(HikariConfig().apply {
            jdbcUrl = "jdbc:h2:mem:aceptacion_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1"
            maximumPoolSize = 5
            connectionTestQuery = "SELECT 1"
        })
        ds.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS usuarios (
                        id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        nombre VARCHAR(100) NOT NULL,
                        usuario VARCHAR(50) NOT NULL UNIQUE,
                        clave_hash VARCHAR(100) NOT NULL,
                        rol VARCHAR(10) NOT NULL,
                        activo BOOLEAN NOT NULL DEFAULT TRUE
                    );
                    CREATE TABLE IF NOT EXISTS productos (
                        id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        nombre VARCHAR(100) NOT NULL,
                        categoria VARCHAR(50) NOT NULL,
                        precio NUMERIC(10,2) NOT NULL,
                        disponible BOOLEAN NOT NULL DEFAULT TRUE
                    );
                    CREATE TABLE IF NOT EXISTS mesas (
                        id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        numero INT NOT NULL UNIQUE,
                        capacidad INT NOT NULL,
                        estado VARCHAR(10) NOT NULL DEFAULT 'LIBRE'
                    );
                    CREATE TABLE IF NOT EXISTS pedidos (
                        id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        mesa_id BIGINT NOT NULL,
                        mesa_numero INT NOT NULL DEFAULT 0,
                        mesero_id BIGINT NOT NULL,
                        mesero_nombre VARCHAR(100) NOT NULL DEFAULT '',
                        estado VARCHAR(10) NOT NULL DEFAULT 'ABIERTO',
                        fecha_apertura TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                        fecha_envio TIMESTAMP WITH TIME ZONE,
                        fecha_cierre TIMESTAMP WITH TIME ZONE
                    );
                    CREATE TABLE IF NOT EXISTS detalle_pedido (
                        id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        pedido_id BIGINT NOT NULL REFERENCES pedidos(id) ON DELETE CASCADE,
                        producto_id BIGINT NOT NULL,
                        nombre VARCHAR(100) NOT NULL,
                        cantidad INT NOT NULL,
                        precio_unitario NUMERIC(10,2) NOT NULL,
                        nota VARCHAR(200)
                    );
                    CREATE TABLE IF NOT EXISTS pagos (
                        id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        pedido_id BIGINT NOT NULL UNIQUE REFERENCES pedidos(id),
                        metodo VARCHAR(15) NOT NULL,
                        subtotal NUMERIC(12,2) NOT NULL,
                        impuesto NUMERIC(12,2) NOT NULL,
                        propina NUMERIC(12,2) NOT NULL DEFAULT 0,
                        total NUMERIC(12,2) NOT NULL,
                        fecha TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
                    );
                    """.trimIndent()
                )
            }
        }
        Database.connect(ds)
        CatalogoService.sembrar(claveDemo)
        return ds
    }

    private fun clienteCatalogoSobreHttp(http: HttpClient, baseUrl: String): CatalogoCliente = object : CatalogoCliente {
        override suspend fun obtenerMesa(mesaId: Long, authHeader: String, traceparent: String): MesaDto {
            val r = http.get("$baseUrl/mesas/$mesaId") {
                header(HttpHeaders.Authorization, authHeader)
                header("traceparent", traceparent)
            }
            if (r.status == HttpStatusCode.NotFound) throw NoEncontradoException("Mesa no encontrada")
            if (!r.status.isSuccess()) throw DependenciaNoDisponibleException("Error consultando mesa")
            return r.body()
        }

        override suspend fun cambiarEstadoMesa(mesaId: Long, estado: String, authHeader: String, traceparent: String) {
            val r = http.patch("$baseUrl/mesas/$mesaId/estado") {
                header(HttpHeaders.Authorization, authHeader)
                header("traceparent", traceparent)
                contentType(ContentType.Application.Json)
                setBody(MesaEstadoReq(estado))
            }
            if (!r.status.isSuccess()) throw DependenciaNoDisponibleException("Error actualizando mesa")
        }

        override suspend fun obtenerProducto(productoId: Long, authHeader: String, traceparent: String): ProductoDto {
            val r = http.get("$baseUrl/productos/$productoId") {
                header(HttpHeaders.Authorization, authHeader)
                header("traceparent", traceparent)
            }
            if (r.status == HttpStatusCode.NotFound) throw NoEncontradoException("Producto no encontrado")
            if (!r.status.isSuccess()) throw DependenciaNoDisponibleException("Error consultando producto")
            return r.body()
        }
    }

    @Test
    fun `suite completa de 10 pruebas de aceptacion end-to-end a traves del BFF`() = testApplication {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pub = kp.public as RSAPublicKey
        val priv = kp.private as RSAPrivateKey
        val ds = crearBaseDatosIntegrada()

        val httpInterno = createClient {
            install(ContentNegotiation) { json(json) }
        }

        externalServices {
            hosts("http://catalogo.local") {
                moduloCatalogo(dataSourceOverride = ds, publicKeyOverride = pub, privateKeyOverride = priv)
            }
            hosts("http://pedidos.local") {
                moduloPedidos(
                    dataSourceOverride = ds,
                    publicKeyOverride = pub,
                    catalogoClienteOverride = clienteCatalogoSobreHttp(httpInterno, "http://catalogo.local")
                )
            }
        }

        application {
            moduloBff(
                urlCatalogoOverride = "http://catalogo.local",
                urlPedidosOverride = "http://pedidos.local",
                httpClientOverride = httpInterno,
                publicKeyOverride = pub
            )
        }

        val api = createClient {
            install(ContentNegotiation) { json(json) }
        }

        val traceEntrante = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"

        // Test 1: Sondas de salud /salud, /health/live y /health/ready devuelven 200 OK + trazas W3C
        val salud = api.get("/salud") { header("traceparent", traceEntrante) }
        assertEquals(HttpStatusCode.OK, salud.status, "Test 1 fallo en /salud")
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", salud.headers["X-Trace-Id"])
        assertEquals(HttpStatusCode.OK, api.get("/health/live").status, "Test 1 fallo en /health/live")
        assertEquals(HttpStatusCode.OK, api.get("/health/ready").status, "Test 1 fallo en /health/ready")

        // Test 2: Autenticación exitosa POST /v1/auth/login emite JWT RS256 válido
        val loginAnaResp = api.post("/v1/auth/login") {
            contentType(ContentType.Application.Json)
            header("traceparent", traceEntrante)
            setBody("""{"usuario":"ana","clave":"$claveDemo"}""")
        }
        assertEquals(HttpStatusCode.OK, loginAnaResp.status, "Test 2 fallo en login valido")
        val loginAna = loginAnaResp.body<LoginRes>()
        assertTrue(loginAna.token.startsWith("eyJ"), "Test 2 debe emitir token JWT")
        assertEquals("MESERO", loginAna.rol)

        val loginLuis = api.post("/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"usuario":"luis","clave":"$claveDemo"}""")
        }.body<LoginRes>()
        val loginCaja = api.post("/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"usuario":"caja","clave":"$claveDemo"}""")
        }.body<LoginRes>()

        // Test 3: Rechazo de autenticación POST /v1/auth/login con clave incorrecta -> 401
        val loginMal = api.post("/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"usuario":"ana","clave":"clave-incorrecta"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, loginMal.status, "Test 3 debe devolver 401")

        // Test 4: Rechazo de token malformado o manipulado -> 401 Unauthorized
        val tokenInvalido = api.get("/v1/mesas") {
            header(HttpHeaders.Authorization, "Bearer token.invalido.manipulado")
        }
        assertEquals(HttpStatusCode.Unauthorized, tokenInvalido.status, "Test 4 debe devolver 401")

        // Test 5: Restricción RBAC y Scopes: Mesero intentando consultar reportes gerenciales -> 403 Forbidden
        val rbacResp = api.get("/v1/reportes/resumen") {
            header(HttpHeaders.Authorization, "Bearer ${loginAna.token}")
        }
        assertEquals(HttpStatusCode.Forbidden, rbacResp.status, "Test 5 debe devolver 403")

        // Test 6: Apertura de comanda en mesa libre -> 201 y pasa mesa a OCUPADA
        val abrirResp = api.post("/v1/pedidos") {
            header(HttpHeaders.Authorization, "Bearer ${loginAna.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"mesaId":1}""")
        }
        assertEquals(HttpStatusCode.Created, abrirResp.status, "Test 6 debe devolver 201")
        val pedido = abrirResp.body<PedidoDto>()
        val mesasTrasAbrir = api.get("/v1/mesas") {
            header(HttpHeaders.Authorization, "Bearer ${loginAna.token}")
        }.body<List<MesaDto>>()
        assertEquals("OCUPADA", mesasTrasAbrir.first { it.id == 1L }.estado, "Test 6 debe ocupar la mesa")

        // Test 7: Restricción anti-duplicados: abrir segunda comanda en mesa OCUPADA -> 409 Conflict
        val dupResp = api.post("/v1/pedidos") {
            header(HttpHeaders.Authorization, "Bearer ${loginAna.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"mesaId":1}""")
        }
        assertEquals(HttpStatusCode.Conflict, dupResp.status, "Test 7 debe devolver 409")

        // Test 8: Validación anti-BOLA: Mesero B intenta leer pedido del Mesero A -> 404 Not Found
        val tokenMeseroB = generarTokenRS256(priv, 999L, "Pedro Otro", Rol.MESERO)
        val bolaResp = api.get("/v1/pedidos/${pedido.id}") {
            header(HttpHeaders.Authorization, "Bearer $tokenMeseroB")
        }
        assertEquals(HttpStatusCode.NotFound, bolaResp.status, "Test 8 debe devolver 404")

        // Test 9: Validación de comanda vacía: intentar enviar pedido sin productos -> 409 Conflict
        val vacioResp = api.post("/v1/pedidos/${pedido.id}/enviar") {
            header(HttpHeaders.Authorization, "Bearer ${loginAna.token}")
        }
        assertEquals(HttpStatusCode.Conflict, vacioResp.status, "Test 9 debe devolver 409")

        // Test 10: Flujo completo y pago atómico: agregar producto -> enviar -> listo -> entregar -> pagar -> mesa LIBRE + PDF
        assertEquals(HttpStatusCode.Created, api.post("/v1/pedidos/${pedido.id}/lineas") {
            header(HttpHeaders.Authorization, "Bearer ${loginAna.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"productoId":1,"cantidad":2,"nota":"Bien calientes"}""")
        }.status)
        assertEquals(HttpStatusCode.OK, api.post("/v1/pedidos/${pedido.id}/enviar") {
            header(HttpHeaders.Authorization, "Bearer ${loginAna.token}")
        }.status)
        assertEquals(HttpStatusCode.OK, api.post("/v1/pedidos/${pedido.id}/listo") {
            header(HttpHeaders.Authorization, "Bearer ${loginLuis.token}")
        }.status)
        assertEquals(HttpStatusCode.OK, api.post("/v1/pedidos/${pedido.id}/entregar") {
            header(HttpHeaders.Authorization, "Bearer ${loginAna.token}")
        }.status)
        val pagoResp = api.post("/v1/pedidos/${pedido.id}/pago") {
            header(HttpHeaders.Authorization, "Bearer ${loginCaja.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"metodo":"EFECTIVO","propinaPct":0.10}""")
        }
        assertEquals(HttpStatusCode.Created, pagoResp.status, "Test 10 debe liquidar el pago con 201")

        val pdfResp = api.get("/v1/pedidos/${pedido.id}/recibo.pdf") {
            header(HttpHeaders.Authorization, "Bearer ${loginCaja.token}")
        }
        assertEquals(HttpStatusCode.OK, pdfResp.status)
        assertEquals(ContentType.Application.Pdf, pdfResp.contentType())

        val mesasTrasPago = api.get("/v1/mesas") {
            header(HttpHeaders.Authorization, "Bearer ${loginAna.token}")
        }.body<List<MesaDto>>()
        assertEquals("LIBRE", mesasTrasPago.first { it.id == 1L }.estado, "Test 10 debe liberar la mesa a LIBRE")

        ds.close()
    }
}
