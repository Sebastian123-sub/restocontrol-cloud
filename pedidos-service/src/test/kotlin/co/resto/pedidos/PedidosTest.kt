package co.resto.pedidos

import co.resto.nucleo.MesaDto
import co.resto.nucleo.ProductoDto
import co.resto.nucleo.db.NeonDb
import co.resto.nucleo.dominio.Rol
import co.resto.nucleo.seguridad.generarTokenRS256
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import kotlin.test.*

class FakeCatalogoCliente : CatalogoCliente {
    var mesaEstado = "LIBRE"
    override suspend fun obtenerMesa(mesaId: Long, authHeader: String, traceparent: String) =
        MesaDto(mesaId, mesaId.toInt(), 4, mesaEstado)
    override suspend fun cambiarEstadoMesa(mesaId: Long, estado: String, authHeader: String, traceparent: String) {
        mesaEstado = estado
    }
    override suspend fun obtenerProducto(productoId: Long, authHeader: String, traceparent: String): ProductoDto =
        if (productoId == 99L) ProductoDto(99L, "Agotado", "Postres", 10000.0, false)
        else ProductoDto(productoId, "Bandeja Paisa", "Platos fuertes", 32000.0, true)
}

class PedidosTest {
    private val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val pub = kp.public as RSAPublicKey
    private val priv = kp.private as RSAPrivateKey

    private fun testDbUrl() = "jdbc:h2:mem:ped_${System.nanoTime()};MODE=PostgreSQL;DB_CLOSE_DELAY=-1"

    @Test fun `flujo completo pedido anti-BOLA y pago atomico`() = testApplication {
        val ds = NeonDb.init("classpath:db/pedidos_test", databaseUrlOverride = testDbUrl())
        val fakeCat = FakeCatalogoCliente()
        application { moduloPedidos(ds, pub, fakeCat) }

        val meseroA = generarTokenRS256(priv, 1, "Ana", Rol.MESERO)
        val meseroB = generarTokenRS256(priv, 2, "Pedro", Rol.MESERO)
        val cocinero = generarTokenRS256(priv, 3, "Luis", Rol.COCINERO)
        val cajero = generarTokenRS256(priv, 4, "Carla", Rol.CAJERO)

        // 1. Health ready -> 200
        assertEquals(HttpStatusCode.OK, client.get("/health/ready").status)

        // 2. Abrir comanda en mesa libre -> 201 y pasa mesa a OCUPADA vía API
        val abrir = client.post("/pedidos") {
            header(HttpHeaders.Authorization, "Bearer $meseroA")
            contentType(ContentType.Application.Json)
            setBody("""{"mesaId":1}""")
        }
        assertEquals(HttpStatusCode.Created, abrir.status)
        assertEquals("OCUPADA", fakeCat.mesaEstado)

        // 3. Anti-BOLA: Mesero B intenta leer el pedido de Mesero A -> 404
        assertEquals(HttpStatusCode.NotFound, client.get("/pedidos/1") {
            header(HttpHeaders.Authorization, "Bearer $meseroB")
        }.status)

        // 4. Enviar pedido vacío -> 409
        assertEquals(HttpStatusCode.Conflict, client.post("/pedidos/1/enviar") {
            header(HttpHeaders.Authorization, "Bearer $meseroA")
        }.status)

        // 5. Producto no disponible -> 409
        assertEquals(HttpStatusCode.Conflict, client.post("/pedidos/1/lineas") {
            header(HttpHeaders.Authorization, "Bearer $meseroA")
            contentType(ContentType.Application.Json)
            setBody("""{"productoId":99,"cantidad":1}""")
        }.status)

        // 6. Agregar producto disponible -> 201
        assertEquals(HttpStatusCode.Created, client.post("/pedidos/1/lineas") {
            header(HttpHeaders.Authorization, "Bearer $meseroA")
            contentType(ContentType.Application.Json)
            setBody("""{"productoId":1,"cantidad":2,"nota":"Sin chicharron"}""")
        }.status)

        // 7. Enviar -> Listo -> Entregar -> Pagar -> libera mesa a LIBRE
        assertEquals(HttpStatusCode.OK, client.post("/pedidos/1/enviar") { header(HttpHeaders.Authorization, "Bearer $meseroA") }.status)
        assertEquals(HttpStatusCode.OK, client.post("/pedidos/1/listo") { header(HttpHeaders.Authorization, "Bearer $cocinero") }.status)
        assertEquals(HttpStatusCode.OK, client.post("/pedidos/1/entregar") { header(HttpHeaders.Authorization, "Bearer $meseroA") }.status)
        assertEquals(HttpStatusCode.Created, client.post("/pedidos/1/pago") {
            header(HttpHeaders.Authorization, "Bearer $cajero")
            contentType(ContentType.Application.Json)
            setBody("""{"metodo":"EFECTIVO","propinaPct":0.10}""")
        }.status)
        assertEquals("LIBRE", fakeCat.mesaEstado)

        // 8. Recibo PDF generado
        val pdfResp = client.get("/pedidos/1/recibo.pdf") { header(HttpHeaders.Authorization, "Bearer $cajero") }
        assertEquals(HttpStatusCode.OK, pdfResp.status)
        assertEquals(ContentType.Application.Pdf, pdfResp.contentType())
    }

    @Test fun `cuerpo JSON incompleto o malformado devuelve 422 y nunca 500`() = testApplication {
        val ds = NeonDb.init("classpath:db/pedidos_test", databaseUrlOverride = testDbUrl())
        application { moduloPedidos(ds, pub, FakeCatalogoCliente()) }

        val mesero = generarTokenRS256(priv, 1, "Ana", Rol.MESERO)

        val faltanCampos = client.post("/pedidos") {
            header(HttpHeaders.Authorization, "Bearer $mesero")
            contentType(ContentType.Application.Json)
            setBody("""{"dias":99}""")
        }
        assertEquals(HttpStatusCode.UnprocessableEntity, faltanCampos.status)

        val vacio = client.post("/pedidos") {
            header(HttpHeaders.Authorization, "Bearer $mesero")
            contentType(ContentType.Application.Json)
            setBody("""{}""")
        }
        assertEquals(HttpStatusCode.UnprocessableEntity, vacio.status)

        val malformado = client.post("/pedidos") {
            header(HttpHeaders.Authorization, "Bearer $mesero")
            contentType(ContentType.Application.Json)
            setBody("""{"mesaId":""")
        }
        assertEquals(HttpStatusCode.UnprocessableEntity, malformado.status)
    }
}
