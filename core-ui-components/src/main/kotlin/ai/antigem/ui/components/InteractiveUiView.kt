package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.File

data class InteractiveUiMenuAction(
    val label: String,
    val icon: ImageVector,
    val onClick: () -> Unit
)

internal data class InteractiveUiSpec(
    val htmlCode: String,
    val title: String,
    val filePath: String? = null
)

private const val INLINE_COLLAPSED_MAX_DP = 520
private const val INLINE_EXPANDED_MAX_DP = 1400

private val interactiveSpecJson = Json { ignoreUnknownKeys = true; isLenient = true }
private val htmlTitleRegex = Regex("<title>\\s*([^<]{1,80})\\s*</title>", RegexOption.IGNORE_CASE)
private val viewportMetaRegex = Regex("<meta\\b[^>]*name\\s*=\\s*['\"]?viewport['\"]?", RegexOption.IGNORE_CASE)
private val watchedAssetExts = setOf("html", "htm", "css", "js", "mjs", "svg", "json")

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
    val extractedTitle = if (fallbackTitle == "交互式应用") {
        htmlTitleRegex.find(trimmed)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackTitle
    } else {
        fallbackTitle
    }
    return InteractiveUiSpec(htmlCode = raw, title = extractedTitle, filePath = null)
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

internal class InteractiveUiJsBridge(
    private val context: Context,
    private val onToast: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    var onHeight: ((Int) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    @JavascriptInterface
    fun showToast(message: String) {
        mainHandler.post { onToast(message) }
    }

    @JavascriptInterface
    fun copyToClipboard(text: String) {
        mainHandler.post {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Interactive UI", text)
            clipboard.setPrimaryClip(clip)
            onToast("已复制到剪贴板")
        }
    }

    @JavascriptInterface
    fun onHeight(cssHeight: Int) {
        if (cssHeight > 0) {
            mainHandler.post { onHeight?.invoke(cssHeight) }
        }
    }

    @JavascriptInterface
    fun onError(message: String) {
        val clean = message.trim()
        if (clean.isNotEmpty()) {
            mainHandler.post { onError?.invoke(clean) }
        }
    }
}

private class InteractiveWebPageView(
    context: Context,
    onToast: (String) -> Unit
) : WebView(context) {
    val bridge = InteractiveUiJsBridge(context, onToast)
}

/** Maps a guest/shared-project path (or a workspace-relative one) to the app-readable host file. */
internal fun previewPath(raw: String, workspace: String?): String {
    val path = raw.trim().trim('"', '\'').removePrefix("file://")
    val base = workspace?.removePrefix("file://")?.trimEnd('/')
    val resolved = if (path.startsWith("/") || base.isNullOrBlank()) path else "$base/$path"
    return File(resolved).normalize().path
}

private fun resolvePreviewFile(context: Context, absolute: String): File {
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
    inline: Boolean = true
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

    val themeVarsStyle = """
        <style id="agclio-theme-vars">
        :root {
            color-scheme: $themeName;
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
        </style>
    """.trimIndent()

    val inlineFitStyle = if (inline) {
        """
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
    } else {
        ""
    }

    val bridgeScript = """
        <script>
        (function(){
          window.AGCLIO_THEME = '$themeName';
          try { document.documentElement.dataset.theme = '$themeName'; } catch(_) {}
          var lastH = 0;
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
            try {
              var h = measure();
              if (h > 0 && Math.abs(h - lastH) >= 1 && window.antiGemini && window.antiGemini.onHeight) {
                lastH = h;
                window.antiGemini.onHeight(h);
              }
            } catch(_) {}
          }
          window.__agclioReportHeight = report;
          window.addEventListener('error', function(ev){
            try { if (window.antiGemini && window.antiGemini.onError) window.antiGemini.onError(ev.message || 'Script error'); } catch(_) {}
          });
          window.addEventListener('unhandledrejection', function(ev){
            try {
              var r = ev.reason;
              var msg = (r && r.message) ? r.message : String(r || 'Promise rejection');
              if (window.antiGemini && window.antiGemini.onError) window.antiGemini.onError(msg);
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

    if (isFullDoc) {
        val viewportMeta = if (viewportMetaRegex.containsMatchIn(htmlCode)) {
            ""
        } else if (inline) {
            """<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0">"""
        } else {
            """<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=3.0, user-scalable=yes">"""
        }
        val headInjectStart = listOf(viewportMeta, themeVarsStyle).filter { it.isNotBlank() }.joinToString("\n")
        val headInjectEnd = listOf(inlineFitStyle, bridgeScript).filter { it.isNotBlank() }.joinToString("\n")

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

    val viewportContent = if (inline) {
        "width=device-width, initial-scale=1.0, maximum-scale=1.0"
    } else {
        "width=device-width, initial-scale=1.0, maximum-scale=3.0, user-scalable=yes"
    }
    val bodyPadding = if (inline) "0" else "14px"

    return """
        <!DOCTYPE html>
        <html data-theme="$themeName">
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="$viewportContent">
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
                body { padding: $bodyPadding; }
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

private fun computeDirectorySignature(target: File): Long {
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

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun InteractiveUiView(
    htmlCode: String,
    title: String = "交互式应用",
    modifier: Modifier = Modifier,
    complete: Boolean = true,
    filePath: String? = null,
    extraMenuActions: List<InteractiveUiMenuAction> = emptyList()
) {
    val scheme = MaterialTheme.colorScheme
    if (!complete) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainerLow)
                .padding(AgclioDesign.spacing.md)
        ) {
            DsLoadingRow(label = stringResource(R.string.a2ui_loading))
        }
        return
    }

    val spec = remember(htmlCode, title, filePath) {
        if (!filePath.isNullOrBlank()) {
            InteractiveUiSpec(htmlCode = htmlCode, title = title, filePath = filePath)
        } else {
            parseInteractiveUiSpec(htmlCode, title)
        }
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isDark = isAppInDarkTheme()
    var isFullscreen by remember { mutableStateOf(false) }
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Preview, 1 = Code
    var reloadKey by remember { mutableIntStateOf(0) }
    var menuExpanded by remember { mutableStateOf(false) }
    val chatWorkspace = LocalFileLinkHandler.current.previewWorkspace
    val path = spec.filePath?.let { raw ->
        val workspace = if (chatWorkspace.isNullOrBlank() && !raw.removePrefix("file://").startsWith("/")) {
            ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState().value?.path
        } else chatWorkspace
        previewPath(raw, workspace)
    }
    val watchedFile = remember(path, context) { path?.let { resolvePreviewFile(context, it) } }
    var runtimeError by remember(watchedFile, htmlCode) { mutableStateOf<String?>(null) }
    var watchedHtml by remember(watchedFile) { mutableStateOf<String?>(null) }
    var fileMissing by remember(watchedFile) { mutableStateOf(false) }
    var loadedRevision by remember(watchedFile) { mutableIntStateOf(0) }
    var fileTick by remember(watchedFile) { mutableIntStateOf(0) }

    if (watchedFile != null) {
        DisposableEffect(watchedFile.absolutePath) {
            val parent = watchedFile.parentFile
            val observer: FileObserver? = if (parent != null && parent.isDirectory) {
                val mask = FileObserver.CLOSE_WRITE or FileObserver.MODIFY or FileObserver.MOVED_TO or FileObserver.CREATE or
                    FileObserver.DELETE or FileObserver.MOVED_FROM
                val onFsEvent: (String?) -> Unit = { name ->
                    val ext = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
                    if (name == null || name == watchedFile.name || ext in watchedAssetExts) {
                        Handler(Looper.getMainLooper()).post { fileTick++ }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    object : FileObserver(parent, mask) {
                        override fun onEvent(event: Int, path: String?) = onFsEvent(path)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    object : FileObserver(parent.absolutePath, mask) {
                        override fun onEvent(event: Int, path: String?) = onFsEvent(path)
                    }
                }.apply { runCatching { startWatching() } }
            } else null

            onDispose {
                runCatching { observer?.stopWatching() }
            }
        }

        // Periodic mtime fallback (1.2s) for bind-mounted Linux/PRoot workspaces where inotify may not cross mounts
        LaunchedEffect(watchedFile.absolutePath) {
            var lastSig = withContext(Dispatchers.IO) { computeDirectorySignature(watchedFile) }
            while (true) {
                delay(1200)
                val sig = withContext(Dispatchers.IO) { computeDirectorySignature(watchedFile) }
                if (sig != lastSig) {
                    lastSig = sig
                    fileTick++
                }
            }
        }

        LaunchedEffect(watchedFile.absolutePath, fileTick, reloadKey) {
            if (fileTick > 0) delay(180) // debounce rapid multi-file saves
            val loaded = withContext(Dispatchers.IO) {
                if (watchedFile.isFile && watchedFile.canRead()) {
                    runCatching { watchedFile.readText(Charsets.UTF_8) }.getOrNull()
                } else null
            }
            if (loaded != null) {
                fileMissing = false
                watchedHtml = loaded
                loadedRevision++
                runtimeError = null
            } else {
                watchedHtml = null
                runtimeError = null
                fileMissing = true
            }
        }
    }

    val effectiveRawHtml = watchedHtml ?: spec.htmlCode
    val baseUrl = remember(watchedFile) {
        val dir = watchedFile?.parentFile
        if (dir != null) android.net.Uri.fromFile(dir).toString().trimEnd('/') + "/" else "https://antigravity.local/"
    }
    val allowLocalFileAccess = watchedFile != null
    val inlineHtml = remember(effectiveRawHtml, isDark) {
        if (effectiveRawHtml.isBlank()) "" else buildInteractiveDocument(effectiveRawHtml, isDark, inline = true)
    }
    val fullscreenHtml = remember(effectiveRawHtml, isDark, isFullscreen) {
        if (!isFullscreen || effectiveRawHtml.isBlank()) "" else buildInteractiveDocument(effectiveRawHtml, isDark, inline = false)
    }

    val onDownloadHtml: () -> Unit = {
        val payload = effectiveRawHtml
        if (payload.isNotBlank()) {
            val fileName = buildHtmlDownloadFileName(spec.title, spec.filePath)
            scope.launch {
                val uri = withContext(Dispatchers.IO) {
                    runCatching {
                        writePublicDownload(
                            context = context,
                            fileName = fileName,
                            mimeType = "text/html"
                        ) { out ->
                            out.write(payload.toByteArray(Charsets.UTF_8))
                        }
                    }.getOrNull()
                }
                if (uri != null) {
                    AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_downloaded, fileName))
                } else {
                    AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_download_failed))
                }
            }
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        // Frameless rounded canvas: lets the HTML content speak directly without double borders
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
        ) {
            if (fileMissing && watchedFile != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(scheme.surfaceContainerLow)
                        .padding(16.dp)
                ) {
                    Text(
                        text = stringResource(R.string.interactive_ui_view_waiting_local_file, watchedFile.name),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant
                    )
                }
            } else if (selectedTab == 0) {
                if (inlineHtml.isBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(scheme.surfaceContainerLow)
                            .padding(AgclioDesign.spacing.md)
                    ) {
                        DsLoadingRow(label = stringResource(R.string.a2ui_loading))
                    }
                } else {
                    InteractiveWebCanvas(
                        html = inlineHtml,
                        baseUrl = baseUrl,
                        allowFileAccess = allowLocalFileAccess,
                        reloadKey = if (watchedFile == null) reloadKey else loadedRevision,
                        isDark = isDark,
                        fill = false,
                        onError = { runtimeError = it }
                    )
                }
            } else {
                CodeBlock(code = effectiveRawHtml, language = "html")
            }
        }

        runtimeError?.let { err ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(AppColors.dangerContainer.copy(alpha = 0.65f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Error,
                    contentDescription = null,
                    tint = AppColors.danger,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = err,
                    fontSize = 12.sp,
                    color = AppColors.danger,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                DsButton(
                    text = stringResource(R.string.interactive_ui_view_copy_error),
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Preview Error", err))
                        AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_copied_error))
                    },
                    kind = DsButtonKind.TEXT,
                    size = DsButtonSize.COMPACT
                )
            }
        }

        // Single-row bottom capsule bar: left = Live badge + subtle title, right = Download | Fullscreen | More
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (watchedFile != null && !fileMissing) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                            .background(AppColors.successContainer)
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(AppColors.success)
                        )
                        Text(
                            text = stringResource(R.string.interactive_ui_view_live_badge),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = AppColors.success
                        )
                    }
                }
                Text(
                    text = spec.title,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurfaceVariant.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            val capsuleShape = RoundedCornerShape(AgclioDesign.radii.pill)
            Row(
                modifier = Modifier
                    .clip(capsuleShape)
                    .background(scheme.surfaceContainerHigh)
                    .border(
                        width = AgclioDesign.borders.hairline,
                        color = scheme.outlineVariant.copy(alpha = 0.45f),
                        shape = capsuleShape
                    )
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(
                    modifier = Modifier
                        .clip(capsuleShape)
                        .clickable(
                            enabled = effectiveRawHtml.isNotBlank(),
                            role = Role.Button,
                            onClick = onDownloadHtml
                        )
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Download,
                        contentDescription = null,
                        tint = scheme.onSurface,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = stringResource(R.string.interactive_ui_view_download),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface
                    )
                }

                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(14.dp)
                        .background(scheme.outlineVariant.copy(alpha = 0.45f))
                )

                DsIconButton(
                    icon = DsRoundedIcons.Fullscreen,
                    label = stringResource(R.string.interactive_ui_view_open_fullscreen),
                    onClick = { isFullscreen = true },
                    modifier = Modifier.size(28.dp),
                    tint = scheme.onSurfaceVariant,
                    iconSize = 16.dp
                )

                Box {
                    DsIconButton(
                        icon = DsRoundedIcons.MoreHorizontal,
                        label = stringResource(R.string.interactive_ui_view_more_actions),
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(28.dp),
                        tint = scheme.onSurfaceVariant,
                        iconSize = 16.dp
                    )

                    DsAnchoredPopup(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        fitContent = true,
                        preferAbove = true
                    ) {
                        val isCodeView = selectedTab == 1
                        DsActionItem(
                            text = {
                                Text(
                                    stringResource(
                                        if (isCodeView) R.string.interactive_ui_view_back_to_preview
                                        else R.string.interactive_ui_view_view_source
                                    )
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = DsRoundedIcons.Code,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                selectedTab = if (isCodeView) 0 else 1
                            }
                        )
                        DsActionItem(
                            text = { Text(stringResource(R.string.interactive_ui_view_restart_app)) },
                            leadingIcon = {
                                Icon(
                                    imageVector = DsRoundedIcons.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                runtimeError = null
                                reloadKey++
                            }
                        )
                        if (effectiveRawHtml.isNotBlank()) {
                            DsActionItem(
                                text = { Text(stringResource(R.string.interactive_ui_view_copy_code)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = DsRoundedIcons.Copy,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                onClick = {
                                    menuExpanded = false
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText(spec.title, effectiveRawHtml))
                                    AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_copied_code))
                                }
                            )
                        }
                        if (extraMenuActions.isNotEmpty()) {
                            DsHairlineDivider(modifier = Modifier.padding(vertical = 4.dp))
                            extraMenuActions.forEach { action ->
                                DsActionItem(
                                    text = { Text(action.label) },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = action.icon,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    },
                                    onClick = {
                                        menuExpanded = false
                                        action.onClick()
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Fullscreen Canvas Dialog (shares live file-watch reloads and allows full-bleed 100vh layouts)
    if (isFullscreen && fullscreenHtml.isNotBlank()) {
        // ui-native: full-screen immersive interactive preview window
        Dialog(
            onDismissRequest = { isFullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = scheme.background
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(scheme.surface)
                            .statusBarsPadding()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Touch,
                                contentDescription = null,
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = spec.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            DsIconButton(
                                icon = DsRoundedIcons.Download,
                                label = stringResource(R.string.interactive_ui_view_download),
                                onClick = onDownloadHtml,
                                tint = scheme.onSurface
                            )
                            DsIconButton(
                                icon = DsRoundedIcons.Refresh,
                                label = stringResource(R.string.interactive_ui_view_restart_app),
                                onClick = {
                                    runtimeError = null
                                    reloadKey++
                                },
                                tint = scheme.onSurface
                            )
                            DsIconButton(
                                icon = DsRoundedIcons.FullscreenExit,
                                label = stringResource(R.string.interactive_ui_view_exit_fullscreen),
                                onClick = { isFullscreen = false },
                                tint = scheme.onSurfaceVariant
                            )
                        }
                    }

                    DsHairlineDivider()

                    InteractiveWebCanvas(
                        html = fullscreenHtml,
                        baseUrl = baseUrl,
                        allowFileAccess = allowLocalFileAccess,
                        reloadKey = if (watchedFile == null) reloadKey else loadedRevision,
                        isDark = isDark,
                        fill = true,
                        onError = { runtimeError = it },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun InteractiveWebCanvas(
    html: String,
    baseUrl: String,
    allowFileAccess: Boolean,
    reloadKey: Int,
    isDark: Boolean,
    fill: Boolean,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val kept = !fill
    val cache = LocalChatWebViewCache.current
    val slot = if (kept) keptWebViewSlot("interactive_ui") else null
    val cachedHeight = remember(slot) { slot?.let { cache?.height(it) } }
    var rawHeightDp by remember(slot) { mutableIntStateOf(cachedHeight ?: 120) }
    var expandedInline by remember(slot, reloadKey) { mutableStateOf(false) }
    var measured by remember(slot) { mutableStateOf(cachedHeight != null) }
    val onHeight: (Int) -> Unit = { cssHeight ->
        // The page reports CSS pixels, which are 1:1 dp when loadWithOverviewMode is off.
        val clampedRaw = cssHeight.coerceIn(48, INLINE_EXPANDED_MAX_DP)
        rawHeightDp = clampedRaw
        measured = true
        if (slot != null) cache?.setHeight(slot, clampedRaw)
    }
    // 兜底：JS 没能上报时（脚本报错、被 CSP 拦截）也要让内容可见
    LaunchedEffect(slot, reloadKey) {
        delay(900)
        measured = true
    }

    val isOverflowing = !fill && rawHeightDp > INLINE_COLLAPSED_MAX_DP
    val displayHeightDp = if (expandedInline) {
        rawHeightDp.coerceIn(48, INLINE_EXPANDED_MAX_DP)
    } else {
        rawHeightDp.coerceIn(48, INLINE_COLLAPSED_MAX_DP)
    }

    Box(modifier = if (fill) modifier.fillMaxSize() else modifier.fillMaxWidth()) {
        key(isDark) {
            KeptWebView(
                part = "interactive_ui",
                keep = kept,
                factory = { ctx ->
                    InteractiveWebPageView(ctx) { msg ->
                        AppToastHelper.showToast(msg)
                    }.apply {
                        setLayerType(android.view.View.LAYER_TYPE_HARDWARE, null)
                        setBackgroundColor(android.graphics.Color.TRANSPARENT)
                        isVerticalScrollBarEnabled = fill
                        isHorizontalScrollBarEnabled = false
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            loadWithOverviewMode = fill
                            useWideViewPort = true
                            builtInZoomControls = fill
                            displayZoomControls = false
                            cacheMode = WebSettings.LOAD_NO_CACHE
                            this.allowFileAccess = allowFileAccess
                            allowContentAccess = false
                        }
                        webChromeClient = WebChromeClient()
                        webViewClient = object : WebViewClient() {
                            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                ChatWebViewCache.onRendererGone(view)
                                return true
                            }
                        }
                        addJavascriptInterface(this.bridge, "antiGemini")
                    }
                },
                update = { view ->
                    (view as? InteractiveWebPageView)?.bridge?.let {
                        it.onHeight = onHeight
                        it.onError = onError
                    }
                    view.settings.allowFileAccess = allowFileAccess
                    view.settings.loadWithOverviewMode = fill
                    val pageKey = "$reloadKey:$isDark:$fill:$baseUrl:${html.hashCode()}:${html.length}"
                    if (view.tag != pageKey) {
                        view.tag = pageKey
                        view.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
                    } else if (!fill) {
                        view.evaluateJavascript("try{window.__agclioReportHeight&&window.__agclioReportHeight();}catch(e){}", null)
                    }
                },
                modifier = if (fill) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier
                        .fillMaxWidth()
                        .height(displayHeightDp.dp)
                        // 未测量前先隐藏：WebView 仍参与布局以便测量，但用户看不到那次高度跳变
                        .graphicsLayer { alpha = if (measured) 1f else 0f }
                }
            )
        }

        if (isOverflowing && measured && !expandedInline) {
            val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(64.dp)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, scheme.background.copy(alpha = 0.94f))
                        )
                    )
                    .padding(bottom = 10.dp),
                contentAlignment = Alignment.BottomCenter
            ) {
                Box(
                    modifier = Modifier
                        .clip(pillShape)
                        .background(scheme.surfaceContainerHigh)
                        .border(
                            width = AgclioDesign.borders.hairline,
                            color = scheme.outlineVariant.copy(alpha = 0.55f),
                            shape = pillShape
                        )
                        .clickable(role = Role.Button) { expandedInline = true }
                        .padding(horizontal = 12.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = stringResource(R.string.interactive_ui_view_expand_full),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface
                    )
                }
            }
        }
    }
}
