package com.agclio

import com.agclio.core.resources.R
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Window
import androidx.activity.ComponentActivity
import com.agclio.ui.designsystem.LocalMaterialPageActive
import androidx.compose.runtime.*
import androidx.core.view.drawToBitmap
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.agclio.ui.chat.ChatViewModel
import com.agclio.data.agent.team.DotIsolatedSessionRegistry
import com.agclio.navigation.AppRoute
import com.agclio.navigation.toAppRoute
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal fun copySharedImageForPreview(
    cacheDir: java.io.File,
    name: String,
    openInput: () -> java.io.InputStream?
): java.io.File {
    val dir = java.io.File(cacheDir, "shared_open").apply { mkdirs() }
    val suffix = "." + com.agclio.data.files.FileKinds.extOf(name)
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
    val dotSessions = remember(activity) { DotIsolatedSessionRegistry.get(activity.applicationContext) }
    fun isDotConversation(conv: com.agclio.domain.model.Conversation): Boolean = dotSessions.isKnownDotConversation(conv)
    LaunchedEffect(chatViewModel) {
        com.agclio.data.agent.ChatCompletionMonitor.events.collect { completion ->
            val (conv, run) = completion
            // DOT publishes actual public messages through the Android message channel, not developer task toasts.
            if (!completion.notifyUser || isDotConversation(conv)) return@collect
            val owner = completion.owner ?: return@collect
            if (!chatViewModel.canOpenRunOwner(owner)) return@collect
            val viewingSameChat = currentModeState.value() == AppViewMode.CHAT &&
                chatViewModel.currentConversation.value?.let(chatViewModel.activeRunStates.value::owner) == owner
            if (!viewingSameChat) {
                val agentLabel = conv.acpProviderName?.takeIf { it.isNotBlank() }
                    ?: when (conv.agent) {
                        com.agclio.domain.model.AgentKind.CLAUDE -> "Claude Code"
                        com.agclio.domain.model.AgentKind.CODEX -> "Codex"
                        com.agclio.domain.model.AgentKind.OPENCODE -> "OpenCode"
                        com.agclio.domain.model.AgentKind.DSH -> "DSH"
                        com.agclio.domain.model.AgentKind.AGY -> "AGY"
                    }
                val failed = run.phase != com.agclio.domain.model.AgentRunPhase.COMPLETED
                val title = activity.getString(
                    if (failed) R.string.agent_live_update_notice_interrupted else R.string.agent_live_update_notice_done,
                    agentLabel
                )
                val convSubtitle = conv.title.trim().ifEmpty { conv.modelId.substringAfterLast(':') }
                com.agclio.ui.components.AppToastHelper.showNotice(
                    message = title,
                    subtitle = convSubtitle.takeIf { it.isNotBlank() },
                    type = if (failed) com.agclio.ui.components.ChatToastType.ERROR else com.agclio.ui.components.ChatToastType.SUCCESS,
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
        com.agclio.data.agent.ChatCompletionMonitor.liveRunStates.collect { states ->
            if (!com.agclio.data.local.LocalAgentLifecycleSignal.window.value.foreground) return@collect
            states.forEach { (owner, snap) ->
                if (snap.phase.needsAttention && !dotSessions.contains(owner.key.conversationId) &&
                    chatViewModel.allConversations.value.none { c -> c.id == owner.key.conversationId &&
                        chatViewModel.activeRunStates.value.owner(c) == owner && isDotConversation(c) } &&
                    chatViewModel.canOpenRunOwner(owner)) {
                    val viewingSameChat = currentModeState.value() == AppViewMode.CHAT &&
                        chatViewModel.currentConversation.value?.let(chatViewModel.activeRunStates.value::owner) == owner
                    val fresh = snap.attentionRequestIds.filter { requestId ->
                        com.agclio.data.agent.ChatCompletionMonitor.claimAttention(activity, owner, requestId)
                    }
                    if (!viewingSameChat && fresh.isNotEmpty() &&
                        com.agclio.data.local.LocalAgentLifecycleSignal.window.value.foreground &&
                        chatViewModel.canOpenRunOwner(owner)) {
                        val agentLabel = snap.displayName.takeIf { it.isNotBlank() } ?: snap.agent.name
                        com.agclio.ui.components.AppToastHelper.showNotice(
                            message = activity.getString(R.string.agent_live_update_notice_waiting, agentLabel),
                            subtitle = snap.label.takeIf { it.isNotBlank() },
                            type = com.agclio.ui.components.ChatToastType.INFO,
                            longDuration = true,
                            actionLabel = activity.getString(R.string.agent_live_update_action_review),
                            showAppLogo = true,
                            dedupeKey = "bg_agent_attn:${owner.hashCode()}:${fresh.joinToString()}",
                            onAction = { if (chatViewModel.canOpenRunOwner(owner)) openChatState.value(snap.conversationId) }
                        )
                    }
                }
            }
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
    prepareSelectionDraft: (() -> ((String) -> Boolean)?)?,
    onClose: () -> Unit,
) {
    val keepForNavigation = isTerminalVisible || isPreview ||
        (hasEverOpenedTerminal && isBackDestination)
    val hasHiddenSessions = if (hasEverOpenedTerminal && !keepForNavigation) {
        val sessions = com.agclio.data.local.LocalTerminalManager.sessions
        remember(sessions) { sessions.map { it.isNotEmpty() }.distinctUntilChanged() }
            .collectAsStateWithLifecycle(initialValue = sessions.value.isNotEmpty()).value
    } else false
    if (keepForNavigation || hasHiddenSessions) {
        CompositionLocalProvider(LocalMaterialPageActive provides (isTerminalVisible || isPreview)) {
            com.agclio.ui.components.LocalTerminalContent(
                onInstallRuntime = installRuntime,
                isVisible = isTerminalVisible,
                prepareSelectionDraft = prepareSelectionDraft,
                onClose = onClose
            )
        }
    }
}

@Composable
internal fun IncomingShareHost(
    context: android.content.Context,
    chatViewModel: ChatViewModel,
    onOpenInEditor: (com.agclio.data.files.IncomingItem) -> Unit,
    onNavigateToRoute: (AppRoute) -> Unit,
) {
    val incomingFiles by com.agclio.data.files.IncomingShare.pending.collectAsStateWithLifecycle()
    val shareScope = rememberCoroutineScope()
    incomingFiles?.let { batch ->
        key(batch.id) { com.agclio.ui.files.IncomingShareDialog(
            items = batch.items,
            onOpenInEditor = onOpenInEditor,
            onPreviewMarkdown = { item -> item.uri?.let { chatViewModel.loadMarkdownFromUri(context, it) } },
            onOpenSavedInIde = { path, name, size ->
                shareScope.launch {
                    when (val r = com.agclio.data.files.IdeFileLauncher.open(path, name, size)) {
                        is com.agclio.data.files.IdeFileLauncher.Outcome.Opened -> {
                            onNavigateToRoute(AppRoute.Ide)
                        }
                        is com.agclio.data.files.IdeFileLauncher.Outcome.Failed ->
                            com.agclio.ui.components.AppToastHelper.showToast(r.message, com.agclio.ui.components.ChatToastType.ERROR)
                        is com.agclio.data.files.IdeFileLauncher.Outcome.NeedsConfirm -> {
                            com.agclio.data.files.ExplorerNav.open("screen", path.substringBeforeLast('/'))
                            onNavigateToRoute(AppRoute.Files)
                        }
                    }
                }
            },
            onShowInFiles = { folder ->
                com.agclio.data.files.ExplorerNav.open("screen", folder)
                onNavigateToRoute(AppRoute.Files)
            },
            onDismiss = { com.agclio.data.files.IncomingShare.consume(batch.id) }
        ) }
    }
}
