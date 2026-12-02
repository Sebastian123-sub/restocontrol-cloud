package co.resto.nucleo

import co.resto.nucleo.db.NeonDb
import co.resto.nucleo.dominio.*
import co.resto.nucleo.observabilidad.Telemetria
import co.resto.nucleo.seguridad.RsaKeys
import java.math.BigDecimal
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import kotlin.test.*

class ReglasTest {
    @Test fun `cuenta con impuesto 8 y propina 10`() {
        val c = CalculoCuenta.calcular(BigDecimal("50000"))
        assertEquals(BigDecimal("4000"), c.impuesto)
        assertEquals(BigDecimal("5000"), c.propina)
        assertEquals(BigDecimal("59000"), c.total)
    }

    @Test fun `propina editable y redondeo half up`() {
        val c = CalculoCuenta.calcular(BigDecimal("12345"), BigDecimal("0.15"))
        assertEquals(BigDecimal("988"), c.impuesto)
        assertEquals(BigDecimal("1852"), c.propina)
        assertEquals(BigDecimal("15185"), c.total)
    }

    @Test fun `propina fuera de rango se rechaza`() {
        assertFailsWith<SolicitudInvalidaException> { CalculoCuenta.calcular(BigDecimal("1000"), BigDecimal("2")) }
    }

    @Test fun `dividir la cuenta`() {
        assertEquals(BigDecimal("19667"), CalculoCuenta.dividir(BigDecimal("59000"), 3))
        assertFailsWith<IllegalArgumentException> { CalculoCuenta.dividir(BigDecimal("100"), 0) }
    }

    @Test fun `flujo valido de estados`() {
        EstadoPedido.ABIERTO.validarHacia(EstadoPedido.EN_COCINA)
        EstadoPedido.EN_COCINA.validarHacia(EstadoPedido.LISTO)
        EstadoPedido.LISTO.validarHacia(EstadoPedido.ENTREGADO)
        EstadoPedido.ENTREGADO.validarHacia(EstadoPedido.PAGADO)
    }

    @Test fun `no se puede pagar un pedido que no paso por cocina`() {
        assertFailsWith<ConflictoException> { EstadoPedido.ABIERTO.validarHacia(EstadoPedido.PAGADO) }
        assertFailsWith<ConflictoException> { EstadoPedido.EN_COCINA.validarHacia(EstadoPedido.ENTREGADO) }
    }

    @Test fun `pagado y cancelado son finales`() {
        assertTrue(EstadoPedido.PAGADO.permitidos().isEmpty())
        assertTrue(EstadoPedido.CANCELADO.permitidos().isEmpty())
        assertFailsWith<ConflictoException> { EstadoPedido.PAGADO.validarHacia(EstadoPedido.CANCELADO) }
    }

    @Test fun `adapta cadena postgres de Neon a jdbc postgresql con ssl`() {
        val p = NeonDb.parseDatabaseUrl("postgres://user1:pass%231@ep-test.neon.tech/neondb")
        assertEquals("jdbc:postgresql://ep-test.neon.tech/neondb?sslmode=require", p.jdbcUrl)
        assertEquals("user1", p.username)
        assertEquals("pass#1", p.password)
    }

    @Test fun `parseo de clave publica RSA en una linea`() {
        val par = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pub = par.public as RSAPublicKey
        val single = RsaKeys.toSingleLinePem("PUBLIC KEY", pub.encoded)
        val parsed = RsaKeys.parsePublicKey(single)
        assertEquals(pub.modulus, parsed.modulus)
    }

    @Test fun `trazas W3C traceparent conservan trace_id valido y regeneran si es invalido`() {
        val valido = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
        val (traceOk, spanOk) = Telemetria.parseTraceparent(valido)
        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", traceOk)
        assertEquals(16, spanOk.length)
        assertNotEquals("00f067aa0ba902b7", spanOk)

        // trace_id con ceros es inválido según W3C Trace Context -> debe regenerar
        val invalido = "00-00000000000000000000000000000000-00f067aa0ba902b7-01"
        val (traceNuevo, _) = Telemetria.parseTraceparent(invalido)
        assertEquals(32, traceNuevo.length)
        assertNotEquals("00000000000000000000000000000000", traceNuevo)
    }
}
