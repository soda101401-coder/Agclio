package ai.antigem.ui.components

import ai.antigem.theme.AppMotion
import ai.antigem.theme.AppRadii
import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

internal data class InteractiveUiSpec(
    val htmlCode: String,
    val title: String,
    val filePath: String? = null
)

private val interactiveSpecJson = Json { ignoreUnknownKeys = true; isLenient = true }
private val htmlTitleRegex = Regex("<title[^>]*>\\s*([\\s\\S]{1,120}?)\\s*</title>", RegexOption.IGNORE_CASE)
private val htmlHeadingRegex = Regex("<h[12][^>]*>\\s*([\\s\\S]{1,120}?)\\s*</h[12]>", RegexOption.IGNORE_CASE)
private val stripHtmlTagsRegex = Regex("<[^>]+>")
private val whitespaceRegex = Regex("\\s+")
private val viewportMetaRegex = Regex("<meta\\b[^>]*name\\s*=\\s*['\"]?viewport['\"]?", RegexOption.IGNORE_CASE)
internal val watchedAssetExts = setOf("html", "htm", "css", "js", "mjs", "svg", "json")

/**
 * Parses either raw inline HTML or a local file-binding directive (`file: /path/to/index.html`
 * or `{"file": "/path/to/index.html", "title": "..."}`) and extracts a clean display title.
 */
internal fun parseInteractiveUiSpec(raw: String, fallbackTitle: String = "交互式应用"): InteractiveUiSpec {
    val trimmed = raw.trim()
    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
        val obj = runCatching { interactiveSpecJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
        val file = (obj?.get("file") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: (obj?.get("path") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        if (file != null) {
            val customTitle = (obj?.get("title") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            return InteractiveUiSpec(
                htmlCode = "",
                title = customTitle ?: File(file).name.ifBlank { fallbackTitle },
                filePath = file
            )
        }
    }
    val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.size in 1..2 && lines.first().startsWith("file:", ignoreCase = true)) {
        val path = lines.first().substringAfter(':').trim().trim('"', '\'')
        val customTitle = lines.getOrNull(1)
            ?.takeIf { it.startsWith("title:", ignoreCase = true) }
            ?.substringAfter(':')?.trim()?.trim('"', '\'')
        if (path.isNotEmpty()) {
            return InteractiveUiSpec(
                htmlCode = "",
                title = customTitle ?: File(path).name.ifBlank { fallbackTitle },
                filePath = path
            )
        }
    }
    val extractedTitle = resolveInteractiveUiTitle(
        rawHtml = trimmed,
        preferredTitle = fallbackTitle,
        filePath = null,
        fallbackTitle = "交互式应用",
    )
    return InteractiveUiSpec(htmlCode = raw, title = extractedTitle, filePath = null)
}

internal fun sanitizePreviewTitle(raw: String, maxLength: Int = 24): String {
    val decoded = raw
        .replace(stripHtmlTagsRegex, " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&nbsp;", " ")
        .replace(whitespaceRegex, " ")
        .trim()
    if (decoded.isEmpty()) return ""
    val cleaned = buildString(decoded.length) {
        var i = 0
        while (i < decoded.length) {
            val cp = decoded.codePointAt(i)
            val charCount = Character.charCount(cp)
            val type = Character.getType(cp)
            val dropSymbol = type == Character.OTHER_SYMBOL.toInt() ||
                type == Character.MODIFIER_SYMBOL.toInt() ||
                type == Character.FORMAT.toInt() ||
                cp == 0x2022 || cp == 0x00B7 || cp == 0x25CF || cp == 0x25CB || cp == 0x2726
            if (!dropSymbol) {
                appendCodePoint(cp)
            }
            i += charCount
        }
    }.replace(whitespaceRegex, " ")
        .trim { ch -> ch.isWhitespace() || ch in charArrayOf('-', '—', '–', '|', ':', '：', '/', '\\', '·', '•', '[', ']', '【', '】') }
    if (cleaned.isEmpty()) return ""
    if (cleaned.length <= maxLength) return cleaned
    return cleaned.take(maxLength).trimEnd()
}

internal fun resolveInteractiveUiTitle(
    rawHtml: String,
    preferredTitle: String,
    filePath: String? = null,
    fallbackTitle: String = "交互式应用",
): String {
    val defaultFileName = filePath?.takeIf { it.isNotBlank() }?.let { File(it).name }
    val isDefaultFileName = defaultFileName != null && preferredTitle.trim().equals(defaultFileName, ignoreCase = true)
    val cleanPreferred = sanitizePreviewTitle(preferredTitle)
    if (cleanPreferred.isNotEmpty() && cleanPreferred != fallbackTitle && !isDefaultFileName) {
        return cleanPreferred
    }
    if (rawHtml.isNotBlank()) {
        val fromTitle = htmlTitleRegex.find(rawHtml)?.groupValues?.getOrNull(1)?.let(::sanitizePreviewTitle)
        if (!fromTitle.isNullOrEmpty()) return fromTitle
        val fromHeading = htmlHeadingRegex.find(rawHtml)?.groupValues?.getOrNull(1)?.let(::sanitizePreviewTitle)
        if (!fromHeading.isNullOrEmpty()) return fromHeading
    }
    if (!filePath.isNullOrBlank()) {
        val baseName = File(filePath).name
            .removeSuffix(".html")
            .removeSuffix(".htm")
            .replace('_', ' ')
            .replace('-', ' ')
        val cleanFile = sanitizePreviewTitle(baseName)
        if (cleanFile.isNotEmpty()) return cleanFile
    }
    return fallbackTitle
}

internal fun buildHtmlDownloadFileName(title: String, filePath: String?): String {
    val fromFile = filePath?.let { File(it).name }?.takeIf { it.isNotBlank() }
    val rawBase = fromFile ?: title
    val sanitized = rawBase
        .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_")
        .trim('_', '.')
        .ifBlank { "interactive_preview" }
    return if (sanitized.endsWith(".html", ignoreCase = true) || sanitized.endsWith(".htm", ignoreCase = true)) {
        sanitized
    } else {
        "$sanitized.html"
    }
}

/** Maps a guest/shared-project path (or a workspace-relative one) to the app-readable host file. */
internal fun previewPath(raw: String, workspace: String?, ideWorkspace: String? = null, chatPreview: Boolean = false): String? {
    val path = raw.trim().trim('"', '\'').removePrefix("file://")
    if (path.startsWith("/")) return File(path).normalize().path
    val base = (workspace?.takeIf { it.isNotBlank() } ?: ideWorkspace.takeUnless { chatPreview })?.removePrefix("file://")
    if (chatPreview && base?.startsWith("/") != true) return null
    val resolved = if (base.isNullOrBlank()) path else "${base.trimEnd('/')}/$path"
    return File(resolved).normalize().path
}

internal fun resolvePreviewFile(context: Context, absolute: String): File {
    val host = runCatching {
        ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, absolute)
    }.getOrDefault(absolute)
    return File(host)
}

/** Injects viewport normalization, theme tokens, inline 1:1 fit rules, and a lightweight
 * ResizeObserver + runtime error bridge into both full HTML documents and HTML fragments.
 */
internal fun buildInteractiveDocument(
    htmlCode: String,
    isDark: Boolean,
    documentLease: String = ""
): String {
    val themeName = if (isDark) "dark" else "light"
    val primaryHex = if (isDark) "#60A5FA" else "#2563EB"
    val bgHex = if (isDark) "#18181B" else "#FFFFFF"
    val textHex = if (isDark) "#F4F4F5" else "#111827"
    val mutedHex = if (isDark) "#94A3B8" else "#64748B"
    val cardBgHex = if (isDark) "#232328" else "#F8FAFC"
    val borderHex = if (isDark) "#2E2E35" else "#E5E7EB"
    val successHex = if (isDark) "#34D399" else "#10B981"
    val warningHex = if (isDark) "#FBBF24" else "#D97706"
    val dangerHex = if (isDark) "#F87171" else "#E11D48"

    val pressAlpha = if (isDark) AppMotion.Press.HIGHLIGHT_ALPHA_DARK else AppMotion.Press.HIGHLIGHT_ALPHA_LIGHT
    val pressRadius = AppRadii().sm.value
    val pressChannel = if (isDark) 255 else 0

    val themeVarsStyle = """
        <style id="agclio-theme-vars">
        :root {
            color-scheme: $themeName;
            -webkit-tap-highlight-color: transparent;
            --agclio-bg: $bgHex;
            --agclio-surface: $cardBgHex;
            --agclio-text: $textHex;
            --agclio-muted: $mutedHex;
            --agclio-border: $borderHex;
            --agclio-accent: $primaryHex;
            --agclio-success: $successHex;
            --agclio-warning: $warningHex;
            --agclio-danger: $dangerHex;
            --primary: $primaryHex;
            --bg: $bgHex;
            --text: $textHex;
            --card-bg: $cardBgHex;
            --border: $borderHex;
        }
        @layer agclio-press {
            :where(button, a[href], summary, input[type=button], input[type=submit], input[type=reset],
                   [role=button], [role=tab]) {
                border-radius: ${pressRadius}px;
            }
            :where(button, a[href], summary, input[type=button], input[type=submit], input[type=reset],
                   [role=button], [role=tab]):where(:active:not(:disabled):not([aria-disabled=true])) {
                box-shadow: inset 0 0 0 100vmax rgb($pressChannel $pressChannel $pressChannel / $pressAlpha);
            }
        }
        </style>
    """.trimIndent()

    val inlineFitStyle = """
        <style id="agclio-inline-fit">
        html, body {
            background: transparent !important;
            background-image: none !important;
            margin: 0 !important;
            padding: 0 !important;
            min-height: 0 !important;
            height: auto !important;
            width: 100% !important;
            max-width: 100% !important;
            overflow-x: hidden !important;
        }
        </style>
    """.trimIndent()

    val bridgeScript = """
        <script>
        (function(){
          window.AGCLIO_THEME = '$themeName';
          try { document.documentElement.dataset.theme = '$themeName'; } catch(_) {}
          var agclioDocumentLease = '$documentLease';
          var lastH = 0;
          var measurePending = false;
          var measurementActive = true;
          function measure(){
            var b = document.body;
            if (!b) return 0;
            var cs = window.getComputedStyle ? window.getComputedStyle(b) : null;
            var padBottom = cs ? (parseFloat(cs.paddingBottom) || 0) : 0;
            var box = b.getBoundingClientRect();
            var base = box.top + (window.scrollY || 0);
            var h = box.height;
            for (var i = 0; i < b.children.length; i++) {
              var c = b.children[i];
              if (!c || c.nodeType !== 1) continue;
              var ccs = window.getComputedStyle ? window.getComputedStyle(c) : null;
              if (ccs && (ccs.display === 'none' || ccs.position === 'fixed')) continue;
              var mb = ccs ? (parseFloat(ccs.marginBottom) || 0) : 0;
              var r = c.getBoundingClientRect();
              if (r.width === 0 && r.height === 0) continue;
              var bottom = r.bottom + (window.scrollY || 0) - base + mb + padBottom;
              if (bottom > h) h = bottom;
            }
            var sh = b.scrollHeight || 0;
            if (sh > h && sh < 4000) h = sh;
            return Math.ceil(h);
          }
          function report(){
            if (!measurementActive || measurePending) return;
            measurePending = true;
            requestAnimationFrame(function(){
              measurePending = false;
              if (measurementActive) reportMeasuredHeight();
            });
          }
          function reportMeasuredHeight(){
            try {
              var h = measure();
              if (h > 0 && Math.abs(h - lastH) >= 1 && window.antiGemini && window.antiGemini.onDocumentHeight) {
                lastH = h;
                window.antiGemini.onDocumentHeight(agclioDocumentLease, h);
              }
            } catch(_) {}
          }
          window.__agclioReportHeight = report;
          window.__agclioSetInlineMeasurement = function(active){
            measurementActive = active;
            if (active) { lastH = 0; report(); }
          };
          window.addEventListener('error', function(ev){
            try { if (window.antiGemini && window.antiGemini.onDocumentError) window.antiGemini.onDocumentError(agclioDocumentLease, ev.message || 'Script error'); } catch(_) {}
          });
          window.addEventListener('unhandledrejection', function(ev){
            try {
              var r = ev.reason;
              var msg = (r && r.message) ? r.message : String(r || 'Promise rejection');
              if (window.antiGemini && window.antiGemini.onDocumentError) window.antiGemini.onDocumentError(agclioDocumentLease, msg);
            } catch(_) {}
          });
          window.addEventListener('load', function(){ report(); setTimeout(report, 120); setTimeout(report, 400); });
          document.addEventListener('DOMContentLoaded', function(){
            report();
            if (typeof ResizeObserver !== 'undefined' && document.body) {
              new ResizeObserver(function(){ report(); }).observe(document.body);
            }
            if (typeof MutationObserver !== 'undefined' && document.body) {
              new MutationObserver(function(){ report(); }).observe(document.body, { childList: true, subtree: true, attributes: true });
            }
          });
        })();
        </script>
    """.trimIndent()

    val trimmed = htmlCode.trimStart()
    val isFullDoc = trimmed.startsWith("<!DOCTYPE", ignoreCase = true) ||
        trimmed.startsWith("<html", ignoreCase = true)
    val defaultViewport =
        """<meta id="agclio-default-viewport" name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0">"""

    if (isFullDoc) {
        val viewportMeta = defaultViewport.takeUnless { viewportMetaRegex.containsMatchIn(htmlCode) }.orEmpty()
        val headInjectStart = listOf(viewportMeta, themeVarsStyle).filter { it.isNotBlank() }.joinToString("\n")
        val headInjectEnd = "$inlineFitStyle\n$bridgeScript"

        val headOpenMatch = Regex("<head\\b[^>]*>", RegexOption.IGNORE_CASE).find(htmlCode)
        val withTheme = if (headOpenMatch != null) {
            val insertAt = headOpenMatch.range.last + 1
            htmlCode.substring(0, insertAt) + "\n$headInjectStart\n" + htmlCode.substring(insertAt)
        } else {
            "$headInjectStart\n$htmlCode"
        }
        val headCloseIdx = withTheme.indexOf("</head>", ignoreCase = true)
        return if (headCloseIdx >= 0) {
            withTheme.substring(0, headCloseIdx) + "\n$headInjectEnd\n" + withTheme.substring(headCloseIdx)
        } else {
            "$headInjectEnd\n$withTheme"
        }
    }

    return """
        <!DOCTYPE html>
        <html data-theme="$themeName">
        <head>
            <meta charset="UTF-8">
            $defaultViewport
            $themeVarsStyle
            <style>
                * { box-sizing: border-box; margin: 0; padding: 0; }
                html, body {
                    background-color: transparent;
                    color: var(--agclio-text);
                    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                    width: 100%;
                    overflow-x: hidden;
                }
                button, input, select, textarea { font-family: inherit; }
            </style>
            $inlineFitStyle
            $bridgeScript
        </head>
        <body>
            $htmlCode
        </body>
        </html>
    """.trimIndent()
}

internal fun computeDirectorySignature(target: File): Long {
    var sig = if (target.isFile) target.lastModified() xor (target.length() shl 16) else -1L
    val parent = target.parentFile ?: return sig
    val siblings = parent.listFiles() ?: return sig
    for (f in siblings) {
        if (f.isFile && f.extension.lowercase() in watchedAssetExts) {
            sig = sig * 31L + (f.lastModified() xor f.length())
        }
    }
    return sig
}
