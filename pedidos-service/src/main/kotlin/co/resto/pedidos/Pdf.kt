package co.resto.pedidos

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import java.io.ByteArrayOutputStream

/** PDF sencillo de texto (recibos y reportes). Pagina cada 48 líneas. */
fun pdfDeLineas(titulo: String, lineas: List<String>): ByteArray = PDDocument().use { doc ->
    val normal = PDType1Font(Standard14Fonts.FontName.HELVETICA)
    val negrita = PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)
    val paginas = lineas.chunked(48).ifEmpty { listOf(emptyList()) }
    paginas.forEachIndexed { i, bloque ->
        val page = PDPage(PDRectangle.A4)
        doc.addPage(page)
        PDPageContentStream(doc, page).use { cs ->
            cs.beginText()
            cs.setLeading(15f)
            cs.newLineAtOffset(50f, 790f)
            if (i == 0) {
                cs.setFont(negrita, 16f)
                cs.showText(titulo)
                cs.newLine()
                cs.newLine()
            }
            cs.setFont(normal, 11f)
            bloque.forEach {
                cs.showText(it.replace(Regex("[^\\x20-\\x7E\\u00A0-\\u00FF]"), "?"))
                cs.newLine()
            }
            cs.endText()
        }
    }
    ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
}
