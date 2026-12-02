package ai.antigem.ui.ide

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

class CodeSyntaxVisualTransformation(private val fileName: String) : VisualTransformation {

    private var lastRawText: String? = null
    private var lastPalette: ai.antigem.ui.components.SyntaxPalette? = null
    private var lastTransformed: AnnotatedString? = null

    override fun filter(text: AnnotatedString): TransformedText {
        val raw = text.text
        val cached = lastTransformed
        val palette = ai.antigem.ui.components.SyntaxPalette.current()
        val highlighted = if (lastRawText == raw && lastPalette == palette && cached != null) {
            cached
        } else {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val result = highlightCode(raw, ext)
            lastRawText = raw
            lastPalette = palette
            lastTransformed = result
            result
        }
        return TransformedText(highlighted, OffsetMapping.Identity)
    }

    companion object {
        fun highlightCode(code: String, ext: String): AnnotatedString =
            ai.antigem.ui.components.highlightSourceCode(code, ext)
    }
}
