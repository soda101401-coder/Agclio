package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsMorphingContent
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
import androidx.compose.runtime.collectAsState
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
    CANVAS,
    CODE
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
    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Preview, 1 = Code
    var reloadKey by remember { mutableIntStateOf(0) }
    var menuExpanded by remember { mutableStateOf(false) }
    val linkHandler = LocalFileLinkHandler.current
    val path = spec.filePath?.let { raw ->
        val ideWorkspace = if (!linkHandler.previewWorkspaceRequired && linkHandler.previewWorkspace.isNullOrBlank() &&
            !raw.removePrefix("file://").startsWith("/")) {
            ai.antigem.data.daemon.IdeDaemonManager.activeProject.collectAsState().value?.path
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

    Column(modifier = modifier.fillMaxWidth()) {
        val placeholderShape = RoundedCornerShape(12.dp)
        Box(modifier = Modifier.fillMaxWidth()) {
            val bodyState = when {
                fileMissing && watchedFile != null -> InteractiveUiBodyState.MISSING
                selectedTab == 0 && inlineHtml.isBlank() && spec.filePath != null && path == null -> InteractiveUiBodyState.MISSING
                selectedTab == 0 && inlineHtml.isBlank() -> InteractiveUiBodyState.LOADING
                selectedTab == 0 -> InteractiveUiBodyState.CANVAS
                else -> InteractiveUiBodyState.CODE
            }
            DsMorphingContent(
                targetState = bodyState,
                modifier = Modifier.fillMaxWidth(),
                direction = { from, to ->
                    when {
                        from == InteractiveUiBodyState.CANVAS && to == InteractiveUiBodyState.CODE -> 1
                        from == InteractiveUiBodyState.CODE && to == InteractiveUiBodyState.CANVAS -> -1
                        else -> 0
                    }
                },
                label = "interactive_ui_body"
            ) { state ->
                when (state) {
                    InteractiveUiBodyState.MISSING -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(placeholderShape)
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
                                .clip(placeholderShape)
                                .background(scheme.surfaceContainerLow)
                                .padding(AgclioDesign.spacing.md)
                        ) {
                            DsLoadingRow(label = stringResource(R.string.a2ui_loading))
                        }
                    }
                    InteractiveUiBodyState.CANVAS -> {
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
                    InteractiveUiBodyState.CODE -> {
                        CodeBlock(code = effectiveRawHtml, language = "html")
                    }
                }
            }

            if (bodyState == InteractiveUiBodyState.CANVAS || bodyState == InteractiveUiBodyState.CODE) {
                InteractiveUiFloatingActions(
                    showLiveBadge = watchedFile != null && !fileMissing,
                    hasHtml = effectiveRawHtml.isNotBlank(),
                    isCodeView = selectedTab == 1,
                    menuExpanded = menuExpanded,
                    onMenuExpandedChange = { menuExpanded = it },
                    onDownloadHtml = onDownloadHtml,
                    onOpenFullscreen = { isFullscreen = true },
                    onToggleCodeView = { selectedTab = if (selectedTab == 1) 0 else 1 },
                    onRestartApp = {
                        runtimeError = null
                        reloadKey++
                    },
                    onCopyCode = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText(spec.title, effectiveRawHtml))
                        AppToastHelper.showToast(context.getString(R.string.interactive_ui_view_copied_code))
                    },
                    extraMenuActions = extraMenuActions,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                )
            }
        }

        runtimeError?.let { err ->
            InteractiveUiRuntimeErrorBanner(error = err)
        }
    }

    // Fullscreen Canvas Dialog (shares live file-watch reloads and allows full-bleed 100vh layouts)
    if (isFullscreen && fullscreenHtml.isNotBlank()) {
        InteractiveUiFullscreenDialog(
            title = spec.title,
            fullscreenHtml = fullscreenHtml,
            baseUrl = baseUrl,
            allowLocalFileAccess = allowLocalFileAccess,
            reloadKey = if (watchedFile == null) reloadKey else loadedRevision,
            isDark = isDark,
            onDownloadHtml = onDownloadHtml,
            onRestartApp = {
                runtimeError = null
                reloadKey++
            },
            onError = { runtimeError = it },
            onDismiss = { isFullscreen = false }
        )
    }
}
