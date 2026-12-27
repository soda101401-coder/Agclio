package ai.antigem.ui.components


import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsTopBarSelector
import androidx.compose.ui.res.stringResource
import android.annotation.SuppressLint
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import ai.antigem.theme.*

/**
 * Checks whether a code block is runnable / previewable as an interactive Web/HTML/SVG Artifact.
 */
fun isPreviewableCode(code: String, language: String): Boolean {
    val lang = language.lowercase().trim()
    if (lang in listOf("html", "htm", "svg", "xhtml", "web", "webapp", "xml")) return true

    val trimmed = code.trim()
    return trimmed.startsWith("<!DOCTYPE html", ignoreCase = true) ||
            trimmed.startsWith("<html", ignoreCase = true) ||
            trimmed.startsWith("<svg", ignoreCase = true) ||
            (trimmed.contains("<script", ignoreCase = true) && trimmed.contains("</script>", ignoreCase = true)) ||
            (trimmed.contains("<style", ignoreCase = true) && trimmed.contains("</style>", ignoreCase = true))
}

private val HTML_HEAD_OPEN_REGEX = Regex("<head>", RegexOption.IGNORE_CASE)

/**
 * Builds standard responsive HTML wrapper for previewing code artifacts.
 */
fun prepareHtmlForPreview(rawCode: String, isDark: Boolean): String {
    val trimmed = rawCode.trim()
    val isRawSvg = trimmed.startsWith("<svg", ignoreCase = true)

    if (isRawSvg) {
        val bg = if (isDark) "#1E1E2E" else "#F8FAFC"
        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=3.0, user-scalable=yes">
                <style>
                    * { box-sizing: border-box; }
                    html, body {
                        margin: 0; padding: 12px;
                        background-color: $bg;
                        display: flex; justify-content: center; align-items: center;
                        min-height: 100vh; overflow: auto;
                    }
                    svg { max-width: 100%; height: auto; display: block; }
                </style>
            </head>
            <body>
                $trimmed
            </body>
            </html>
        """.trimIndent()
    }

    // If it's already a full HTML document, ensure responsive viewport
    if (trimmed.contains("<head", ignoreCase = true)) {
        if (!trimmed.contains("viewport", ignoreCase = true)) {
            return trimmed.replace(
                HTML_HEAD_OPEN_REGEX,
                "<head><meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0, maximum-scale=3.0, user-scalable=yes\">"
            )
        }
        return trimmed
    }

    // Wrap snippet in standard responsive container
    val bg = if (isDark) "#181825" else "#FFFFFF"
    val fg = if (isDark) "#CDD6F4" else "#1E293B"
    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=3.0, user-scalable=yes">
            <style>
                * { box-sizing: border-box; }
                body {
                    margin: 0; padding: 12px;
                    background-color: $bg;
                    color: $fg;
                    font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
                    overflow-x: hidden;
                }
            </style>
        </head>
        <body>
            $trimmed
        </body>
        </html>
    """.trimIndent()
}
@Composable
internal fun CodePreviewSelector(
    selected: Int,
    onSelect: (Int) -> Unit,
    onCodeSurface: Boolean
) {
    val options = listOf(
        DsSegmentOption(0, stringResource(R.string.code_block_code)),
        DsSegmentOption(1, stringResource(R.string.cloud_preview_preview))
    )
    if (onCodeSurface) {
        val codeInk = AppColors.current.codeText
        DsSlidingSelector(
            options = options,
            selected = selected,
            onSelect = onSelect,
            containerColor = codeInk.copy(alpha = 0.08f),
            border = null,
            indicatorColor = codeInk.copy(alpha = 0.16f),
            indicatorBorderColor = Color.Transparent,
            selectedContentColor = codeInk,
            unselectedContentColor = codeInk.copy(alpha = 0.7f),
            contentPadding = PaddingValues(2.dp),
            itemSpacing = 2.dp,
            itemContentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            textStyle = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp)
        )
    } else {
        DsTopBarSelector(
            options = options,
            selected = selected,
            onSelect = onSelect
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun HtmlPreviewWebView(
    session: InteractiveWebPreviewSession,
    code: String,
    isDark: Boolean,
    reloadKey: Int,
    fill: Boolean,
    active: Boolean = true,
    controller: HtmlLayerEditorController? = null
) {
    if (!active) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }
    val previewHtml = remember(code, isDark) {
        prepareHtmlForPreview(code, isDark = isDark)
    }
    val documentKey = remember(previewHtml, reloadKey) {
        "code_preview:${previewHtml.hashCode()}:$reloadKey"
    }
    var rendererRetry by remember(documentKey) { mutableIntStateOf(0) }
    var studioSyncedKey by remember(session, fill) { mutableStateOf<String?>(null) }
    val syncToken = "$documentKey#$rendererRetry"
    key(rendererRetry) {
        AndroidView(
            factory = { FrameLayout(it) },
            update = updatePreview@{ host ->
                val preview = session.attach(host, fill) ?: return@updatePreview
                preview.settings.loadWithOverviewMode = true
                preview.settings.builtInZoomControls = true
                preview.isVerticalScrollBarEnabled = true
                preview.isHorizontalScrollBarEnabled = true
                controller?.attach(preview)
                preview.onNavigationFinished = if (fill && controller != null) {
                    {
                        studioSyncedKey = syncToken
                        controller.onPageFinished(preview)
                    }
                } else {
                    null
                }
                preview.onRendererExit = {
                    studioSyncedKey = null
                    controller?.detach(preview)
                    session.forgetDead(preview)
                    if (rendererRetry == 0) rendererRetry++
                }
                preview.loadDocument(documentKey, "https://localhost", previewHtml)
                if (fill && controller != null && preview.documentVisible && studioSyncedKey != syncToken) {
                    studioSyncedKey = syncToken
                    controller.onPageFinished(preview)
                }
            },
            onRelease = session::detach,
            modifier = Modifier.fillMaxSize()
        )
    }
}
