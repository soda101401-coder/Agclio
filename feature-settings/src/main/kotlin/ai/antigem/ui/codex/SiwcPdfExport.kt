package ai.antigem.ui.codex

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import ai.antigem.data.agent.openai.SiwcWorkArtifact
import java.io.OutputStream

/** Native text PDF export. The source is shown verbatim, not parsed as HTML or executed.
 * Android performs Unicode shaping, wrapping and glyph fallback through StaticLayout.
 */
internal object SiwcPdfExport {
    private const val WIDTH = 595
    private const val HEIGHT = 842
    private const val MARGIN = 48
    private const val FOOTER = 32
    private const val MAX_PAGES = 500

    fun write(artifact: SiwcWorkArtifact, output: OutputStream) {
        require(artifact.mimeType in setOf("text/plain", "text/markdown"))
        val text = artifact.content.replace("\r\n", "\n").replace('\r', '\n')
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(24, 24, 24)
            textSize = 11f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, WIDTH - MARGIN * 2)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(true)
            .setLineSpacing(3f, 1f)
            .setUseLineSpacingFromFallbacks(true)
            .build()
        val pages = mutableListOf<Pair<Int, Int>>()
        var start = 0
        val available = HEIGHT - MARGIN * 2 - FOOTER
        while (start < layout.lineCount) {
            val top = layout.getLineTop(start)
            var end = start + 1
            while (end < layout.lineCount && layout.getLineTop(end + 1) - top <= available) end++
            require(layout.getLineTop(end) - top <= available)
            pages += top to layout.getLineTop(end)
            require(pages.size <= MAX_PAGES)
            start = end
        }
        val document = PdfDocument()
        try {
            val footer = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.DKGRAY; textSize = 9f }
            pages.forEachIndexed { index, (top, bottom) ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(WIDTH, HEIGHT, index + 1).create())
                try {
                    val canvas = page.canvas
                    canvas.drawColor(Color.WHITE)
                    canvas.save()
                    canvas.clipRect(MARGIN.toFloat(), MARGIN.toFloat(), (WIDTH - MARGIN).toFloat(), (MARGIN + bottom - top).toFloat())
                    canvas.translate(MARGIN.toFloat(), (MARGIN - top).toFloat())
                    layout.draw(canvas)
                    canvas.restore()
                    canvas.drawText("${index + 1} / ${pages.size}", MARGIN.toFloat(), (HEIGHT - MARGIN / 2).toFloat(), footer)
                } finally { document.finishPage(page) }
            }
            document.writeTo(output)
        } finally { document.close() }
    }
}
