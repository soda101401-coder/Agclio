package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsLoadingRow
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class InteractiveUiBodyState {
    MISSING,
    LOADING,
    CANVAS
}

data class InteractiveUiMenuAction(
    val label: String,
    val icon: ImageVector,
    val onClick: () -> Unit
)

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
    var reloadKey by remember { mutableIntStateOf(0) }
    val linkHandler = LocalFileLinkHandler.current
    val path = spec.filePath?.let { raw ->
        val ideWorkspace = if (!linkHandler.previewWorkspaceRequired && linkHandler.previewWorkspace.isNullOrBlank() &&
            !raw.removePrefix("file://").startsWith("/")) {
            ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle().value?.path
        } else null
        previewPath(raw, linkHandler.previewWorkspace, ideWorkspace, chatPreview = linkHandler.previewWorkspaceRequired)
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

        // Periodic mtime fallback (1.2s) for bind-mounted Linux workspaces where inotify may not cross mounts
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
    val resolvedTitle = remember(effectiveRawHtml, spec.title, spec.filePath) {
        resolveInteractiveUiTitle(
            rawHtml = effectiveRawHtml,
            preferredTitle = spec.title,
            filePath = spec.filePath,
        )
    }
    val baseUrl = remember(watchedFile) {
        val dir = watchedFile?.parentFile
        if (dir != null) android.net.Uri.fromFile(dir).toString().trimEnd('/') + "/" else "https://antigravity.local/"
    }
    val allowLocalFileAccess = watchedFile != null
    val documentRevision = if (watchedFile == null) reloadKey else loadedRevision
    // Stable across inline/fullscreen and scroll-away cache reuse, changed on real document reload.
    val documentLease = remember(effectiveRawHtml, isDark, baseUrl, documentRevision) {
        java.util.UUID.nameUUIDFromBytes("$isDark:$documentRevision:$baseUrl\u0000$effectiveRawHtml".toByteArray()).toString()
    }
    val inlineHtml = remember(effectiveRawHtml, isDark, documentLease) {
        if (effectiveRawHtml.isBlank()) "" else buildInteractiveDocument(effectiveRawHtml, isDark, documentLease)
    }
    val previewCache = LocalChatWebViewCache.current
    val previewSlot = keptWebViewSlot("interactive_ui")
    val previewSession = remember(context, previewCache, previewSlot) {
        InteractiveWebPreviewSession(context, previewCache, previewSlot)
    }
    DisposableEffect(previewSession) {
        onDispose { previewSession.close() }
    }

    val onDownloadHtml: () -> Unit = {
        val payload = effectiveRawHtml
        if (payload.isNotBlank()) {
            val fileName = buildHtmlDownloadFileName(resolvedTitle, spec.filePath)
            scope.launch {
                val download = withContext(Dispatchers.IO) {
                    runCatching {
                        writePublicDownload(
                            context = context,
                            fileName = fileName,
                            mimeType = "text/html"
                        ) { out ->
                            out.write(payload.toByteArray(Charsets.UTF_8))
                        }
                    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
                }
                if (download != null) {
                    AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_downloaded, download.displayName))
                } else {
                    AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_download_failed))
                }
            }
        }
    }

    val cardRadius = AgclioDesign.radii.md
    val cardShape = RoundedCornerShape(cardRadius)
    Column(modifier = modifier.fillMaxWidth()) {
        Box(modifier = Modifier.fillMaxWidth().clip(cardShape)) {
            val bodyState = when {
                fileMissing && watchedFile != null -> InteractiveUiBodyState.MISSING
                inlineHtml.isBlank() && spec.filePath != null && path == null -> InteractiveUiBodyState.MISSING
                inlineHtml.isBlank() -> InteractiveUiBodyState.LOADING
                else -> InteractiveUiBodyState.CANVAS
            }
            // Keep AndroidView(WebView) out of AnimatedContent/SizeTransform to avoid detached LayoutNode placement crashes in LazyColumn/fullscreen handoff.
            when (bodyState) {
                InteractiveUiBodyState.MISSING -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(scheme.surfaceContainerLow)
                            .padding(AgclioDesign.spacing.md)
                    ) {
                        Text(
                            text = if (watchedFile == null) stringResource(R.string.interactive_ui_view_unbound_workspace)
                            else stringResource(R.string.interactive_ui_view_waiting_local_file, watchedFile.name),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
                InteractiveUiBodyState.LOADING -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(scheme.surfaceContainerLow)
                            .padding(AgclioDesign.spacing.md)
                    ) {
                        DsLoadingRow(label = stringResource(R.string.a2ui_loading))
                    }
                }
                InteractiveUiBodyState.CANVAS -> {
                    InteractiveWebCanvas(
                        session = previewSession,
                        html = inlineHtml,
                        documentLease = documentLease,
                        baseUrl = baseUrl,
                        allowFileAccess = allowLocalFileAccess,
                        reloadKey = if (watchedFile == null) reloadKey else loadedRevision,
                        isDark = isDark,
                        fill = false,
                        active = !isFullscreen,
                        cornerRadius = cardRadius,
                        onError = { runtimeError = it }
                    )
                }
            }

            if (bodyState == InteractiveUiBodyState.CANVAS && effectiveRawHtml.isNotBlank()) {
                InteractiveUiPreviewFooterOverlay(
                    title = resolvedTitle,
                    showLiveBadge = watchedFile != null && !fileMissing,
                    onOpenFullscreen = {
                        previewSession.fullscreen = true
                        isFullscreen = true
                    },
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }

        runtimeError?.let { err ->
            InteractiveUiRuntimeErrorBanner(error = err)
        }
    }

    if (isFullscreen && inlineHtml.isNotBlank()) {
        InteractiveUiFullscreenDialog(
            session = previewSession,
            title = resolvedTitle,
            html = inlineHtml,
            documentLease = documentLease,
            rawHtml = effectiveRawHtml,
            baseUrl = baseUrl,
            allowLocalFileAccess = allowLocalFileAccess,
            reloadKey = if (watchedFile == null) reloadKey else loadedRevision,
            isDark = isDark,
            onDownloadHtml = onDownloadHtml,
            onCopyCode = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(resolvedTitle, effectiveRawHtml))
                AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_copied_code))
            },
            onRestartApp = {
                runtimeError = null
                reloadKey++
            },
            extraMenuActions = extraMenuActions,
            prepareScreenshotAttachment = linkHandler.preparePreviewScreenshotAttachment,
            onDismiss = {
                previewSession.fullscreen = false
                isFullscreen = false
            }
        )
    }
}
