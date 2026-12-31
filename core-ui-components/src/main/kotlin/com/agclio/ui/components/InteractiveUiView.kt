package com.agclio.ui.components

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsLoadingRow
import android.annotation.SuppressLint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class InteractiveUiBodyState {
    MISSING,
    LOADING,
    CANVAS
}

/** A revision may go temporarily unavailable without ending the user's open preview. */
internal data class InteractiveUiPresentation(
    val bodyState: InteractiveUiBodyState,
    val showFullscreen: Boolean,
    val document: PreparedPreviewDocument?
)

internal fun interactiveUiPresentation(
    fullscreenRequested: Boolean,
    prepared: PreparedPreviewDocument?,
    missing: Boolean,
): InteractiveUiPresentation {
    val document = prepared?.takeUnless { missing || it.raw.isBlank() || it.html.isBlank() }
    return InteractiveUiPresentation(
        bodyState = when {
            missing -> InteractiveUiBodyState.MISSING
            document == null -> InteractiveUiBodyState.LOADING
            else -> InteractiveUiBodyState.CANVAS
        },
        showFullscreen = fullscreenRequested,
        document = document,
    )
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

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isDark = isAppInDarkTheme()
    val previewCache = LocalChatWebViewCache.current
    val previewSlot = keptWebViewSlot("interactive_ui")
    val window = LocalChatPreviewWindow.current?.value ?: ChatPreviewWindow.Unrestricted
    val source = remember(previewCache, context) { previewCache?.previewFiles ?: PreviewFileSource() }
    DisposableEffect(source, previewCache) {
        onDispose { if (previewCache == null) source.close() }
    }
    var parsedSpec by remember(htmlCode, title, filePath) {
        mutableStateOf<InteractiveUiSpec?>(filePath?.takeIf { it.isNotBlank() }?.let { InteractiveUiSpec(htmlCode, title, it) })
    }
    LaunchedEffect(htmlCode, title, filePath, window.prepare) {
        if (window.prepare && parsedSpec == null) {
            parsedSpec = withContext(Dispatchers.Default) { parseInteractiveUiSpec(htmlCode, title) }
        }
    }
    val spec = parsedSpec
    if (spec == null) {
        InteractivePreviewLoadingShell(modifier, previewCache, previewSlot, window.visible)
        return
    }
    var isFullscreen by remember(previewCache, previewSlot, spec.filePath) { mutableStateOf(false) }
    var reloadKey by remember(previewCache, previewSlot, spec.filePath) {
        mutableIntStateOf(previewSlot?.let { previewCache?.previewReloadRevision(it) } ?: 0)
    }
    val linkHandler = LocalFileLinkHandler.current
    val path = spec.filePath?.let { raw ->
        val ideWorkspace = if (!linkHandler.previewWorkspaceRequired && linkHandler.previewWorkspace.isNullOrBlank() &&
            !raw.removePrefix("file://").startsWith("/")) {
            com.agclio.data.daemon.IdeDaemonManager.activeProject.collectAsStateWithLifecycle().value?.path
        } else null
        previewPath(raw, linkHandler.previewWorkspace, ideWorkspace, chatPreview = linkHandler.previewWorkspaceRequired)
    }
    val watchedFile = remember(path, context) { path?.let { resolvePreviewFile(context, it) } }
    var runtimeError by remember(watchedFile, htmlCode) { mutableStateOf<String?>(null) }
    var watchedHtml by remember(watchedFile) { mutableStateOf<String?>(null) }
    var fileMissing by remember(watchedFile) { mutableStateOf(false) }
    var directoryRevision by remember(watchedFile) { mutableStateOf<String?>(null) }
    var requestedReload by remember(watchedFile) { mutableIntStateOf(reloadKey) }
    var loadedFileRevision by remember(watchedFile) { mutableStateOf<String?>(null) }
    var loadedManualRevision by remember(watchedFile) { mutableIntStateOf(reloadKey) }
    var ready by remember(previewCache, previewSlot, watchedFile, spec.filePath) {
        mutableStateOf<Pair<PreparedPreviewDocument, String>?>(null)
    }
    val shouldPrepare = isFullscreen || window.prepare || (window.visible && ready != null)

    LaunchedEffect(source, watchedFile, shouldPrepare) {
        if (watchedFile != null && shouldPrepare) {
            source.watch(watchedFile).collect { directoryRevision = it }
        }
    }
    LaunchedEffect(source, watchedFile, directoryRevision, reloadKey, shouldPrepare) {
        val revision = directoryRevision
        if (watchedFile == null || revision == null || !shouldPrepare) return@LaunchedEffect
        val force = requestedReload != reloadKey
        requestedReload = reloadKey
        val loaded = source.read(watchedFile, revision, force)
        watchedHtml = loaded
        fileMissing = loaded == null
        // Truncate-and-write may expose an empty file between real filesystem revisions.
        // Don't publish a previous document as current during that interval.
        if (loaded.isNullOrBlank()) ready = null
        loadedFileRevision = revision
        loadedManualRevision = reloadKey
        runtimeError = null
    }

    val effectiveRawHtml = watchedHtml ?: spec.htmlCode
    val baseUrl = remember(watchedFile) {
        val dir = watchedFile?.parentFile
        if (dir != null) android.net.Uri.fromFile(dir).toString().trimEnd('/') + "/" else "https://antigravity.local/"
    }
    val allowLocalFileAccess = watchedFile != null
    val documentRevision = if (watchedFile == null) reloadKey.toString()
        else "${loadedFileRevision.orEmpty()}:$loadedManualRevision"
    LaunchedEffect(source, effectiveRawHtml, isDark, baseUrl, documentRevision, spec.title, spec.filePath, shouldPrepare, fileMissing) {
        if (!shouldPrepare) return@LaunchedEffect
        if (watchedFile != null && loadedFileRevision == null) return@LaunchedEffect
        if (fileMissing || effectiveRawHtml.isBlank()) {
            ready = null
            return@LaunchedEffect
        }
        val document = source.prepare(effectiveRawHtml, isDark, baseUrl, documentRevision)
        val displayTitle = withContext(Dispatchers.Default) {
            resolveInteractiveUiTitle(document.raw, spec.title, spec.filePath)
        }
        ready = document to displayTitle
    }
    // A same-owner refresh keeps the actual displayed document until its new projection
    // is prepared, but missing/empty revisions explicitly invalidate that document.
    val presentation = interactiveUiPresentation(
        fullscreenRequested = isFullscreen,
        prepared = ready?.first?.takeUnless { effectiveRawHtml.isBlank() },
        missing = (fileMissing && watchedFile != null) ||
            (ready == null && spec.filePath != null && path == null),
    )
    val missingMessage = if (presentation.bodyState == InteractiveUiBodyState.MISSING) {
        if (watchedFile == null) stringResource(R.string.interactive_ui_view_unbound_workspace)
        else stringResource(R.string.interactive_ui_view_waiting_local_file, watchedFile.name)
    } else null
    val displayedRawHtml = presentation.document?.raw.orEmpty()
    val resolvedTitle = if (presentation.document != null) ready?.second ?: spec.title else spec.title
    val documentLease = presentation.document?.lease.orEmpty()
    val inlineHtml = presentation.document?.html.orEmpty()
    val previewSession = remember(context, previewCache, previewSlot, watchedFile, spec.filePath) {
        InteractiveWebPreviewSession(context, previewCache, previewSlot)
    }
    DisposableEffect(previewSession) {
        onDispose { previewSession.close() }
    }

    val onDownloadHtml: () -> Unit = {
        val payload = displayedRawHtml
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
            val bodyState = presentation.bodyState
            // Keep AndroidView(WebView) out of AnimatedContent/SizeTransform to avoid detached LayoutNode placement crashes in LazyColumn/fullscreen handoff.
            // Keep the inactive inline placeholder at its measured height while fullscreen
            // is open. Otherwise a temporary missing revision could move its lazy-list anchor.
            when {
                bodyState == InteractiveUiBodyState.CANVAS || isFullscreen -> {
                    InteractiveWebCanvas(
                        session = previewSession,
                        html = inlineHtml,
                        documentLease = documentLease,
                        baseUrl = baseUrl,
                        allowFileAccess = allowLocalFileAccess,
                        reloadKey = documentLease.hashCode(),
                        isDark = isDark,
                        fill = false,
                        active = !isFullscreen,
                        cornerRadius = cardRadius,
                        onError = { runtimeError = it }
                    )
                }
                bodyState == InteractiveUiBodyState.MISSING -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(scheme.surfaceContainerLow)
                            .padding(AgclioDesign.spacing.md)
                    ) {
                        Text(
                            text = missingMessage.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
                else -> {
                    InteractivePreviewLoadingShell(Modifier, previewCache, previewSlot, window.visible)
                }
            }

            if (bodyState == InteractiveUiBodyState.CANVAS && displayedRawHtml.isNotBlank()) {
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

    // A writer's temporary missing/empty revision changes the body, never the window owner.
    if (presentation.showFullscreen) {
        InteractiveUiFullscreenDialog(
            session = previewSession,
            title = resolvedTitle,
            html = inlineHtml,
            documentLease = documentLease,
            rawHtml = displayedRawHtml,
            baseUrl = baseUrl,
            allowLocalFileAccess = allowLocalFileAccess,
            reloadKey = documentLease.hashCode(),
            isDark = isDark,
            missingMessage = missingMessage,
            onDownloadHtml = onDownloadHtml,
            onCopyCode = {
                copyPlainTextToClipboard(context, resolvedTitle, displayedRawHtml, context.getString(R.string.interactive_ui_view_copied_code), ChatToastType.INFO)
            },
            onRestartApp = {
                runtimeError = null
                reloadKey++
                if (previewSlot != null) previewCache?.setPreviewReloadRevision(previewSlot, reloadKey)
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

@Composable
private fun InteractivePreviewLoadingShell(modifier: Modifier, cache: ChatWebViewCache?, slot: String?, visible: Boolean) {
    val raw = slot?.let { cache?.height(it) } ?: 120
    val expanded = slot?.let { cache?.isPreviewExpanded(it) } == true
    Box(modifier.fillMaxWidth().height(inlinePreviewHeight(raw, expanded).dp)
        .background(MaterialTheme.colorScheme.surfaceContainerLow).padding(AgclioDesign.spacing.md),
        contentAlignment = Alignment.Center) {
        if (visible) DsLoadingRow(label = stringResource(R.string.a2ui_loading))
    }
}
