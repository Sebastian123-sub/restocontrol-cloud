package co.resto.pedidos

import co.resto.nucleo.*
import co.resto.nucleo.dominio.SolicitudInvalidaException
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import javax.sql.DataSource

/** Reportes SQL puros contra la base de pedidos/pagos de Neon #2. */
class ReporteService(private val dataSource: DataSource) {
    private val ZONA = ZoneId.of("America/Bogota")

    private fun rango(desde: LocalDate, hasta: LocalDate): Pair<OffsetDateTime, OffsetDateTime> {
        if (hasta.isBefore(desde)) throw SolicitudInvalidaException("Rango de fechas inválido")
        if (desde.plusDays(366).isBefore(hasta)) throw SolicitudInvalidaException("Rango máximo: 1 año")
        return desde.atStartOfDay(ZONA).toOffsetDateTime() to hasta.plusDays(1).atStartOfDay(ZONA).toOffsetDateTime()
    }

    private fun <T> consulta(sql: String, desde: LocalDate, hasta: LocalDate, mapa: (ResultSet) -> T): List<T> {
        val (a, b) = rango(desde, hasta)
        return dataSource.connection.use { c ->
            c.prepareStatement(sql).use { st: PreparedStatement ->
                st.setObject(1, a)
                st.setObject(2, b)
                st.executeQuery().use { rs -> buildList { while (rs.next()) add(mapa(rs)) } }
            }
        }
    }

    fun resumen(desde: LocalDate, hasta: LocalDate): ResumenDto {
        val (total, n) = consulta("SELECT COALESCE(SUM(total),0), COUNT(*) FROM pagos WHERE fecha >= ? AND fecha < ?", desde, hasta) {
            it.getDouble(1) to it.getInt(2)
        }.single()
        return ResumenDto(desde.toString(), hasta.toString(), total, n, if (n == 0) 0.0 else Math.round(total / n).toDouble())
    }

    fun masVendidos(desde: LocalDate, hasta: LocalDate): List<VentaProductoDto> = consulta(
        """SELECT d.nombre, SUM(d.cantidad), SUM(d.cantidad * d.precio_unitario)
           FROM detalle_pedido d JOIN pagos g ON g.pedido_id = d.pedido_id
           WHERE g.fecha >= ? AND g.fecha < ? GROUP BY d.nombre ORDER BY 2 DESC, 1 LIMIT 10""",
        desde, hasta
    ) { VentaProductoDto(it.getString(1), it.getLong(2), it.getDouble(3)) }

    fun porMesero(desde: LocalDate, hasta: LocalDate): List<VentaMeseroDto> = consulta(
        """SELECT COALESCE(NULLIF(p.mesero_nombre,''), CONCAT('Mesero #', p.mesero_id)), COUNT(*), SUM(g.total)
           FROM pagos g JOIN pedidos p ON p.id = g.pedido_id
           WHERE g.fecha >= ? AND g.fecha < ? GROUP BY 1 ORDER BY 3 DESC""",
        desde, hasta
    ) { VentaMeseroDto(it.getString(1), it.getLong(2), it.getDouble(3)) }

    fun cierreCaja(fecha: LocalDate): CierreCajaDto {
        val m = consulta("SELECT metodo, COUNT(*), SUM(total) FROM pagos WHERE fecha >= ? AND fecha < ? GROUP BY metodo ORDER BY metodo", fecha, fecha) {
            VentaMetodoDto(it.getString(1), it.getLong(2), it.getDouble(3))
        }
        return CierreCajaDto(fecha.toString(), m, m.sumOf { it.total })
    }

    private fun lineasTexto(desde: LocalDate, hasta: LocalDate): List<String> {
        val r = resumen(desde, hasta)
        return buildList {
            add("Rango: $desde a $hasta")
            add("Ventas totales: ${r.ventasTotales.toLong()}   Pedidos: ${r.pedidos}   Ticket promedio: ${r.ticketPromedio.toLong()}")
            add(""); add("Productos mas vendidos")
            masVendidos(desde, hasta).forEach { add("  ${it.nombre}: ${it.cantidad} u  (${it.total.toLong()})") }
            add(""); add("Ventas por mesero")
            porMesero(desde, hasta).forEach { add("  ${it.mesero}: ${it.pedidos} pedidos  (${it.total.toLong()})") }
        }
    }

    fun csv(desde: LocalDate, hasta: LocalDate): String = buildString {
        fun esc(s: String) = if (s.startsWith("=") || s.startsWith("+") || s.startsWith("-") || s.startsWith("@")) "'$s" else s
        appendLine("seccion,nombre,cantidad,total")
        masVendidos(desde, hasta).forEach { appendLine("producto,\"${esc(it.nombre).replace("\"", "\"\"")}\",${it.cantidad},${it.total}") }
        porMesero(desde, hasta).forEach { appendLine("mesero,\"${esc(it.mesero).replace("\"", "\"\"")}\",${it.pedidos},${it.total}") }
    }

    fun pdf(desde: LocalDate, hasta: LocalDate): ByteArray = pdfDeLineas("RestoControl - Reporte de ventas", lineasTexto(desde, hasta))
}
