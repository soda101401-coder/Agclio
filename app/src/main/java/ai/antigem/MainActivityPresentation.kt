package ai.antigem

import ai.antigem.core.resources.R
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Window
import androidx.activity.ComponentActivity
import ai.antigem.ui.designsystem.LocalMaterialPageActive
import androidx.compose.runtime.*
import androidx.core.view.drawToBitmap
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import ai.antigem.ui.chat.ChatViewModel
import ai.antigem.navigation.AppRoute
import ai.antigem.navigation.toAppRoute
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal fun copySharedImageForPreview(
    cacheDir: java.io.File,
    name: String,
    openInput: () -> java.io.InputStream?
): java.io.File {
    val dir = java.io.File(cacheDir, "shared_open").apply { mkdirs() }
    val suffix = "." + ai.antigem.data.files.FileKinds.extOf(name)
    val file = java.io.File.createTempFile("image-", suffix, dir)
    var copied = false
    try {
        val size = openInput()?.use { input -> file.outputStream().use { input.copyTo(it) } } ?: 0L
        if (size == 0L) throw java.io.IOException("No image data")
        copied = true
        return file
    } finally {
        if (!copied) file.delete()
    }
}

internal suspend fun captureWindowSnapshotAsync(
    window: Window,
    rootView: android.view.View,
): Bitmap? {
    val width = rootView.width
    val height = rootView.height
    if (width <= 0 || height <= 0) return null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val pixelCopyBitmap = runCatching {
            val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val result = suspendCancellableCoroutine<Int> { cont ->
                val handler = Handler(Looper.getMainLooper())
                PixelCopy.request(
                    window,
                    target,
                    { copyResult ->
                        if (cont.isActive) cont.resume(copyResult)
                    },
                    handler
                )
            }
            if (result == PixelCopy.SUCCESS) {
                target
            } else {
                target.recycle()
                null
            }
        }.getOrNull()
        if (pixelCopyBitmap != null) return pixelCopyBitmap
    }
    return runCatching {
        rootView.drawToBitmap(Bitmap.Config.ARGB_8888)
    }.getOrNull()
}

@Composable
internal fun RequestedViewModeEffect(
    chatViewModel: ChatViewModel,
    onNavigate: (AppRoute) -> Unit,
) {
    val requestedMode by chatViewModel.requestedViewMode.collectAsStateWithLifecycle()
    LaunchedEffect(requestedMode) {
        requestedMode?.let { mode ->
            AppViewMode.entries.firstOrNull { it.name == mode }?.let { onNavigate(it.toAppRoute()) }
            chatViewModel.consumeRequestedViewMode()
        }
    }
}

@Composable
internal fun ChatCompletionNoticeEffects(
    activity: ComponentActivity,
    chatViewModel: ChatViewModel,
    currentModeProvider: () -> AppViewMode,
    onOpenChatConversation: (String) -> Unit,
) {
    val currentModeState = rememberUpdatedState(currentModeProvider)
    val openChatState = rememberUpdatedState(onOpenChatConversation)
    LaunchedEffect(chatViewModel) {
        ai.antigem.data.agent.ChatCompletionMonitor.events.collect { completion ->
            val (conv, run) = completion
            val owner = completion.owner ?: return@collect
            if (!chatViewModel.canOpenRunOwner(owner)) return@collect
            val viewingSameChat = currentModeState.value() == AppViewMode.CHAT &&
                chatViewModel.currentConversation.value?.let(chatViewModel.activeRunStates.value::owner) == owner
            if (!viewingSameChat) {
                val agentLabel = conv.acpProviderName?.takeIf { it.isNotBlank() }
                    ?: conv.paseoProvider?.takeIf { it.isNotBlank() }
                    ?: when (conv.agent) {
                        ai.antigem.domain.model.AgentKind.CLAUDE -> "Claude Code"
                        ai.antigem.domain.model.AgentKind.CODEX -> "Codex"
                        ai.antigem.domain.model.AgentKind.OPENCODE -> "OpenCode"
                        ai.antigem.domain.model.AgentKind.DSH -> "DSH"
                        ai.antigem.domain.model.AgentKind.AGY -> "AGY"
                    }
                val failed = run.phase != ai.antigem.domain.model.AgentRunPhase.COMPLETED
                val title = activity.getString(
                    if (failed) R.string.agent_live_update_notice_interrupted else R.string.agent_live_update_notice_done,
                    agentLabel
                )
                val convSubtitle = conv.title.trim().ifEmpty { conv.modelId.substringAfterLast(':') }
                ai.antigem.ui.components.AppToastHelper.showNotice(
                    message = title,
                    subtitle = convSubtitle.takeIf { it.isNotBlank() },
                    type = if (failed) ai.antigem.ui.components.ChatToastType.ERROR else ai.antigem.ui.components.ChatToastType.SUCCESS,
                    longDuration = true,
                    actionLabel = activity.getString(if (failed) R.string.agent_live_update_action_details else R.string.agent_live_update_action_open),
                    showAppLogo = true,
                    dedupeKey = "bg_agent_done:${owner.hashCode()}:${run.turnId}",
                    onAction = { if (chatViewModel.canOpenRunOwner(owner)) openChatState.value(conv.id) }
                )
            }
        }
    }

    LaunchedEffect(chatViewModel) {
        val notifiedAttention = mutableSetOf<String>()
        ai.antigem.data.agent.ChatCompletionMonitor.liveRunStates.collect { states ->
            val currentKeys = HashSet<String>()
            states.forEach { (owner, snap) ->
                if (snap.phase.needsAttention && chatViewModel.canOpenRunOwner(owner)) {
                    val key = "${owner.hashCode()}:${snap.phase}"
                    currentKeys += key
                    val viewingSameChat = currentModeState.value() == AppViewMode.CHAT &&
                        chatViewModel.currentConversation.value?.let(chatViewModel.activeRunStates.value::owner) == owner
                    if (!viewingSameChat && notifiedAttention.add(key)) {
                        val agentLabel = snap.displayName.takeIf { it.isNotBlank() } ?: snap.agent.name
                        ai.antigem.ui.components.AppToastHelper.showNotice(
                            message = activity.getString(R.string.agent_live_update_notice_waiting, agentLabel),
                            subtitle = snap.label.takeIf { it.isNotBlank() },
                            type = ai.antigem.ui.components.ChatToastType.INFO,
                            longDuration = true,
                            actionLabel = activity.getString(R.string.agent_live_update_action_review),
                            showAppLogo = true,
                            dedupeKey = "bg_agent_attn:$key",
                            onAction = { if (chatViewModel.canOpenRunOwner(owner)) openChatState.value(snap.conversationId) }
                        )
                    }
                }
            }
            notifiedAttention.retainAll(currentKeys)
        }
    }
}

@Composable
internal fun RetainedTerminalRouteHost(
    hasEverOpenedTerminal: Boolean,
    isTerminalVisible: Boolean,
    isPreview: Boolean,
    isBackDestination: Boolean,
    installRuntime: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val keepForNavigation = isTerminalVisible || isPreview ||
        (hasEverOpenedTerminal && isBackDestination)
    val hasHiddenSessions = if (hasEverOpenedTerminal && !keepForNavigation) {
        val sessions = ai.antigem.data.local.LocalTerminalManager.sessions
        remember(sessions) { sessions.map { it.isNotEmpty() }.distinctUntilChanged() }
            .collectAsStateWithLifecycle(initialValue = sessions.value.isNotEmpty()).value
    } else false
    if (keepForNavigation || hasHiddenSessions) {
        CompositionLocalProvider(LocalMaterialPageActive provides (isTerminalVisible || isPreview)) {
            ai.antigem.ui.components.LocalTerminalContent(
                onInstallRuntime = installRuntime,
                isVisible = isTerminalVisible,
                onClose = onClose
            )
        }
    }
}

@Composable
internal fun IncomingShareHost(
    context: android.content.Context,
    chatViewModel: ChatViewModel,
    onOpenInEditor: (ai.antigem.data.files.IncomingItem) -> Unit,
    onNavigateToRoute: (AppRoute) -> Unit,
) {
    val incomingFiles by ai.antigem.data.files.IncomingShare.pending.collectAsStateWithLifecycle()
    val shareScope = rememberCoroutineScope()
    incomingFiles?.let { items ->
        ai.antigem.ui.files.IncomingShareDialog(
            items = items,
            onOpenInEditor = onOpenInEditor,
            onPreviewMarkdown = { item -> item.uri?.let { chatViewModel.loadMarkdownFromUri(context, it) } },
            onOpenSavedInIde = { path, name, size ->
                shareScope.launch {
                    when (val r = ai.antigem.data.files.IdeFileLauncher.open(path, name, size)) {
                        is ai.antigem.data.files.IdeFileLauncher.Outcome.Opened -> {
                            onNavigateToRoute(AppRoute.Ide)
                        }
                        is ai.antigem.data.files.IdeFileLauncher.Outcome.Failed ->
                            ai.antigem.ui.components.AppToastHelper.showToast(r.message, ai.antigem.ui.components.ChatToastType.ERROR)
                        is ai.antigem.data.files.IdeFileLauncher.Outcome.NeedsConfirm -> {
                            ai.antigem.data.files.ExplorerNav.open("screen", path.substringBeforeLast('/'))
                            onNavigateToRoute(AppRoute.Files)
                        }
                    }
                }
            },
            onShowInFiles = { folder ->
                ai.antigem.data.files.ExplorerNav.open("screen", folder)
                onNavigateToRoute(AppRoute.Files)
            },
            onDismiss = { ai.antigem.data.files.IncomingShare.clear() }
        )
    }
}
