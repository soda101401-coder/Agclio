package com.agclio.ui.ide

import android.util.Log
import com.agclio.ui.components.CodeSyntax
import com.agclio.ui.components.SyntaxRole
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.analysis.AsyncIncrementalAnalyzeManager
import io.github.rosemoe.sora.lang.analysis.IncrementalAnalyzeManager
import io.github.rosemoe.sora.lang.styling.Span
import io.github.rosemoe.sora.lang.styling.SpanFactory
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme

// Sora supports application-defined color IDs; keep native Java's standard IDs intact.
internal const val SHARED_CONTROL_COLOR = 1001
internal const val SHARED_TYPE_COLOR = 1002
internal const val SHARED_NUMBER_COLOR = 1003

data class CodeToken(val column: Int, val colorId: Int)

class UniversalCodeLanguage(val fileExt: String) : EmptyLanguage() {
    private val analyzeManager = UniversalCodeAnalyzer(fileExt)

    override fun getAnalyzeManager(): AnalyzeManager {
        return analyzeManager
    }
}

class UniversalCodeAnalyzer(private val fileExt: String) : AsyncIncrementalAnalyzeManager<Int, CodeToken>() {

    companion object {
        private const val TAG = "CodeEditorDebug"
    }

    @Volatile
    private var spanErrorLogged = false

    override fun getInitialState(): Int = 0
    override fun stateEquals(p0: Int, p1: Int): Boolean = p0 == p1

    override fun tokenizeLine(line: CharSequence, state: Int, lineIndex: Int): IncrementalAnalyzeManager.LineTokenizeResult<Int, CodeToken> {
        val result = CodeSyntax.tokenizeLine(line, state, fileExt)
        return IncrementalAnalyzeManager.LineTokenizeResult(result.state, result.tokens.map {
            CodeToken(it.column, when (it.role) {
                SyntaxRole.TEXT -> EditorColorScheme.TEXT_NORMAL
                SyntaxRole.KEYWORD -> EditorColorScheme.KEYWORD
                SyntaxRole.CONTROL -> SHARED_CONTROL_COLOR
                SyntaxRole.TYPE -> SHARED_TYPE_COLOR
                SyntaxRole.STRING -> EditorColorScheme.LITERAL
                SyntaxRole.NUMBER -> SHARED_NUMBER_COLOR
                SyntaxRole.COMMENT -> EditorColorScheme.COMMENT
                SyntaxRole.FUNCTION -> EditorColorScheme.FUNCTION_NAME
                SyntaxRole.ANNOTATION -> EditorColorScheme.ANNOTATION
                SyntaxRole.TAG -> EditorColorScheme.HTML_TAG
                SyntaxRole.ATTRIBUTE -> EditorColorScheme.ATTRIBUTE_NAME
            })
        })
    }

    override fun generateSpansForLine(result: IncrementalAnalyzeManager.LineTokenizeResult<Int, CodeToken>): List<Span> {
        try {
            val tokens = result.tokens
            if (tokens.isNullOrEmpty()) {
                return listOf(SpanFactory.obtain(0, TextStyle.makeStyle(EditorColorScheme.TEXT_NORMAL)))
            }
            val spans = ArrayList<Span>(tokens.size + 1)
            if (tokens[0].column != 0) {
                spans.add(SpanFactory.obtain(0, TextStyle.makeStyle(EditorColorScheme.TEXT_NORMAL)))
            }
            for (token in tokens) {
                spans.add(SpanFactory.obtain(token.column, TextStyle.makeStyle(token.colorId)))
            }
            return spans
        } catch (e: Throwable) {
            if (!spanErrorLogged) {
                spanErrorLogged = true
                Log.d(TAG, "generateSpansForLine fallback ($fileExt): ${e.javaClass.simpleName}")
            }
            return listOf(SpanFactory.obtain(0, TextStyle.makeStyle(EditorColorScheme.TEXT_NORMAL)))
        }
    }

    override fun computeBlocks(
        content: Content,
        delegate: CodeBlockAnalyzeDelegate
    ): Nothing? {
        return null
    }
}
