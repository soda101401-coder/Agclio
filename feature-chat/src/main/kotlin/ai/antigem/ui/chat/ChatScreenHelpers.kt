package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.AppToastHelper
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import ai.antigem.ui.components.ToolCallExpansionCache
import ai.antigem.ui.components.CodeBlockExpansionCache
import android.app.Activity
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

@Stable
internal class ChatDraftState(
    val activeConversationKey: String,
    val inputState: TextFieldState,
    val slashTrigger: SlashTrigger?,
    val mentionTrigger: MentionTrigger?,
)

@Composable
internal fun rememberChatDraftState(
    viewModel: ChatViewModel,
    conversationId: String?,
): ChatDraftState {
    val lifecycleOwner = LocalLifecycleOwner.current
    var activeConversationKey by remember { mutableStateOf(conversationId ?: "new") }
    val requestedScope = viewModel.composerDraftScope(conversationId ?: "new")
    var activeStorageScope by remember { mutableStateOf(requestedScope) }
    val warningContext = LocalContext.current
    val inputState = remember {
        viewModel.getDraft(conversationId ?: "new", requestedScope).let { TextFieldState(it.text, it.selection) }
    }
    LaunchedEffect(conversationId, requestedScope) {
        val newKey = conversationId ?: "new"
        if (newKey != activeConversationKey || requestedScope != activeStorageScope) {
            viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection), activeStorageScope)
            val draft = viewModel.getDraft(newKey, requestedScope)
            androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                activeConversationKey = newKey
                activeStorageScope = requestedScope
                inputState.edit {
                    replace(0, length, draft.text)
                    selection = draft.selection
                }
            }
            ToolCallExpansionCache.setChat(newKey)
            CodeBlockExpansionCache.setChat(newKey)
        }
    }
    LaunchedEffect(activeStorageScope) {
        if (viewModel.hasUnconfirmedEditorInput(activeStorageScope)) AppToastHelper.showToast(warningContext.getString(R.string.chat_send_pending_unknown), ChatToastType.INFO)
    }
    LaunchedEffect(inputState) {
        snapshotFlow {
            val key = activeStorageScope
            Triple(key, viewModel.draftVersion(activeConversationKey, key), TextFieldValue(inputState.text.toString(), inputState.selection))
        }
            .distinctUntilChanged()
            .collectLatest { (key, expectedVersion, value) ->
                delay(180L)
                if (key == activeStorageScope) {
                    viewModel.setDraftIfVersionMatches(activeConversationKey, value, expectedVersion, key)
                }
            }
    }
    DisposableEffect(lifecycleOwner, inputState) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection), activeStorageScope)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection), activeStorageScope)
        }
    }
    val runHandoff by ai.antigem.data.run.RunPanel.chatHandoff.collectAsStateWithLifecycle()
    LaunchedEffect(runHandoff) {
        val text = runHandoff ?: return@LaunchedEffect
        val current = inputState.text.toString()
        inputState.setTextAndPlaceCursorAtEnd(if (current.isBlank()) text else current.trimEnd() + "\n\n" + text)
        ai.antigem.data.run.RunPanel.chatHandoff.value = null
    }
    val designContext=LocalContext.current
    val designHandoff by ai.antigem.data.run.RunPanel.designHandoff.collectAsStateWithLifecycle()
    LaunchedEffect(designHandoff,activeConversationKey) {
        val handoff = designHandoff ?: return@LaunchedEffect
        // Never deliver to a different or newly replaced CLI session.
        if (activeConversationKey != handoff.target.key.conversationId || !viewModel.designTargetStillSelected(handoff.target)) return@LaunchedEffect
        try{ai.antigem.data.session.AgclioV2ServicesClient.forPinnedSharedBridge().verifyDesignTarget(handoff.target)}
        catch(c:kotlinx.coroutines.CancellationException){throw c}catch(_:Exception){return@LaunchedEffect}
        if(activeConversationKey!=handoff.target.key.conversationId||!viewModel.designTargetStillSelected(handoff.target))return@LaunchedEffect
        val current = inputState.text.toString()
        inputState.setTextAndPlaceCursorAtEnd(if(current.isBlank()) handoff.text else current.trimEnd()+"\n\n"+handoff.text)
        handoff.imagePath?.let{path->
            viewModel.addAttachmentsFromUrisImpl(listOf(FileProvider.getUriForFile(designContext,"${designContext.packageName}.fileprovider",java.io.File(path))),designContext,sameDestination={viewModel.designTargetStillSelected(handoff.target)})
        }
        ai.antigem.data.run.RunPanel.designHandoff.compareAndSet(handoff,null)
    }
    val slashTrigger by remember { derivedStateOf { findSlashTrigger(inputState.text) } }
    val mentionTrigger by remember {
        derivedStateOf {
            val text = inputState.text
            val index = text.lastIndexOf('@')
            if (index >= 0 && !text.subSequence(index + 1, text.length).contains(' ')) {
                MentionTrigger(index, text.subSequence(index + 1, text.length).toString())
            } else null
        }
    }
    return ChatDraftState(activeConversationKey, inputState, slashTrigger, mentionTrigger)
}

@Stable
internal class ChatAttachmentActions(
    val pickerLauncher: androidx.activity.compose.ManagedActivityResultLauncher<String, List<Uri>>,
    val onTakePhotoClick: () -> Unit,
    val onPickImage: () -> Unit,
)

@Composable
internal fun rememberChatAttachmentActions(viewModel: ChatViewModel): ChatAttachmentActions {
    val context = LocalContext.current
    val attachmentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.addAttachmentsFromUris(uris, context)
        }
    }
    val onPickImage = rememberScreenshotAnnotationPicker(viewModel)
    var tempCameraUri by remember { mutableStateOf<Uri?>(null) }
    val cameraPhotoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        if (success) {
            tempCameraUri?.let { uri -> viewModel.addAttachmentsFromUris(listOf(uri), context) }
        }
    }
    val scope = rememberCoroutineScope()
    val appContext = context.applicationContext
    val launchCamera: () -> Unit = {
        scope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val photoFile = File.createTempFile("camera_", ".jpg", appContext.cacheDir)
                    FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", photoFile)
                }
                tempCameraUri = uri
                cameraPhotoLauncher.launch(uri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                Log.e("ChatScreen", "Failed to launch camera", e)
            }
        }
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { launchCamera() }
    val onTakePhotoClick: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchCamera()
        } else {
            cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
        }
    }
    return ChatAttachmentActions(attachmentPickerLauncher, onTakePhotoClick, onPickImage)
}

@Stable
internal class ChatListScrollState(
    val listState: LazyListState,
    val emptyScrollState: androidx.compose.foundation.ScrollState,
    val chatInputFocusRequester: androidx.compose.ui.focus.FocusRequester,
    val isAtBottom: Boolean,
    val showScrollButton: Boolean,
    val showWorkspaceCapsuleState: State<Boolean>,
    val shouldAutoScroll: Boolean,
    val isUserDragging: Boolean,
    val onResumeFollowTail: () -> Unit,
    val onPauseFollowTail: () -> Unit,
    val onUserSentMessage: () -> Unit,
) {
    val showWorkspaceCapsule: Boolean
        get() = showWorkspaceCapsuleState.value
}

@Composable
internal fun rememberChatListScrollState(
    convKey: String,
    feedItems: List<ChatFeedItem>,
    viewportKey: String,
): ChatListScrollState {
    val focusManager = LocalFocusManager.current
    val hasFeedItems = feedItems.isNotEmpty()
    val initialSavedPos = remember(viewportKey) { ConversationScrollCache.get(convKey) }
    // Keep the same scroll state while the asynchronous feed is prepared. The first real
    // layout clamps a restored index; the timeline owns any subsequent tail positioning.
    val listState = remember(viewportKey) {
        LazyListState(
            firstVisibleItemIndex = initialSavedPos?.index?.coerceAtLeast(0) ?: 0,
            firstVisibleItemScrollOffset = initialSavedPos?.offset?.coerceAtLeast(0) ?: 0
        )
    }
    val isScrollInProgress by remember(listState) {
        derivedStateOf { listState.isScrollInProgress }
    }
    ai.antigem.ui.designsystem.DsRouteMotionToken(
        active = isScrollInProgress,
        kind = ai.antigem.ui.designsystem.DsRouteMotionKind.Gesture,
    )
    val density = LocalDensity.current
    val scrollAwayThresholdPx = remember(density) { with(density) { 120.dp.toPx() } }
    val isAtBottom by remember(listState) {
        computedStateOf { listState.layoutInfo.totalItemsCount > 0 && !listState.canScrollForward }
    }
    val isAwayFromBottom by remember(listState, scrollAwayThresholdPx) {
        computedStateOf {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            if (total <= 0 || !listState.canScrollForward) return@computedStateOf false
            val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return@computedStateOf false
            if (lastVisible.index < total - 2) return@computedStateOf true
            val contentEnd = info.viewportEndOffset - info.afterContentPadding
            val overflowPx = (lastVisible.offset + lastVisible.size) - contentEnd
            overflowPx > scrollAwayThresholdPx
        }
    }
    val showWorkspaceCapsuleState = remember(listState) { mutableStateOf(true) }
    var shouldAutoScroll by remember(listState) { mutableStateOf(initialSavedPos?.isNearBottom ?: true) }
    val hideWorkspaceThresholdPx = remember(density) { with(density) { 80.dp.toPx() } }
    val showWorkspaceThresholdPx = remember(density) { with(density) { 36.dp.toPx() } }
    var isUserDragging by remember(listState) { mutableStateOf(false) }
    var pendingSendFeed by remember(listState) {
        mutableStateOf<List<ChatFeedItem>?>(null, referentialEqualityPolicy())
    }
    val latestFeed by rememberUpdatedState(feedItems)
    LaunchedEffect(feedItems) {
        if (pendingSendFeed !== feedItems) pendingSendFeed = null
    }

    val focusCoordinator = ai.antigem.ui.components.LocalAppFocusCoordinator.current
    val chatInputFocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    val emptyScrollState = rememberScrollState()

    DisposableEffect(focusCoordinator) {
        focusCoordinator.registerScreen(
            mode = ai.antigem.AppViewMode.CHAT,
            isNativeViewHost = false,
            onRequestFocus = { runCatching { chatInputFocusRequester.requestFocus(); true }.getOrDefault(false) },
            onClearFocus = { focusManager.clearFocus(force = true) }
        )
        onDispose { focusCoordinator.unregisterScreen(ai.antigem.AppViewMode.CHAT) }
    }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    isUserDragging = true
                    shouldAutoScroll = false
                    pendingSendFeed = null
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> isUserDragging = false
            }
        }
    }
    LaunchedEffect(listState, hideWorkspaceThresholdPx, showWorkspaceThresholdPx) {
        var prevIndex = listState.firstVisibleItemIndex
        var prevOffset = listState.firstVisibleItemScrollOffset
        var accumUpPx = 0f
        var accumDownPx = 0f
        snapshotFlow {
            Triple(
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
                listState.canScrollForward
            )
        }.collect { (index, offset, canScrollForward) ->
            if (!canScrollForward) {
                if (!isUserDragging) {
                    showWorkspaceCapsuleState.value = true
                }
                accumUpPx = 0f
                accumDownPx = 0f
            } else if (listState.isScrollInProgress && (index < prevIndex || (index == prevIndex && offset < prevOffset))) {
                val delta = if (index < prevIndex) hideWorkspaceThresholdPx else (prevOffset - offset).toFloat()
                accumUpPx += delta
                accumDownPx = 0f
                if (accumUpPx >= hideWorkspaceThresholdPx) {
                    showWorkspaceCapsuleState.value = false
                }
            } else if (listState.isScrollInProgress && (index > prevIndex || (index == prevIndex && offset > prevOffset))) {
                val delta = if (index > prevIndex) showWorkspaceThresholdPx else (offset - prevOffset).toFloat()
                accumDownPx += delta
                accumUpPx = 0f
                if (accumDownPx >= showWorkspaceThresholdPx) {
                    showWorkspaceCapsuleState.value = true
                }
            }
            prevIndex = index
            prevOffset = offset
        }
    }
    // Do not resume while a drag or its fling is still moving the viewport.
    LaunchedEffect(isAtBottom, isUserDragging, isScrollInProgress) {
        if (isAtBottom && !isUserDragging && !isScrollInProgress) {
            shouldAutoScroll = true
            showWorkspaceCapsuleState.value = true
        }
    }
    LaunchedEffect(isScrollInProgress) {
        if (!isScrollInProgress) {
            isUserDragging = false
        }
    }
    var hadFeedItems by remember(listState) { mutableStateOf(false) }
    SideEffect { if (hasFeedItems) hadFeedItems = true }
    DisposableEffect(convKey, listState) {
        onDispose {
            if (convKey != "empty") saveVisibleConversationScroll(convKey, hadFeedItems, listState, isAtBottom)
        }
    }
    return ChatListScrollState(
        listState = listState,
        emptyScrollState = emptyScrollState,
        chatInputFocusRequester = chatInputFocusRequester,
        isAtBottom = isAtBottom,
        showScrollButton = isAwayFromBottom && !shouldAutoScroll,
        showWorkspaceCapsuleState = showWorkspaceCapsuleState,
        shouldAutoScroll = shouldAutoScroll && pendingSendFeed !== feedItems,
        isUserDragging = isUserDragging,
        onResumeFollowTail = {
            pendingSendFeed = null
            shouldAutoScroll = true
            showWorkspaceCapsuleState.value = true
        },
        onPauseFollowTail = {
            pendingSendFeed = null
            shouldAutoScroll = false
        },
        // When sending from history, wait for the projected message rather than jumping
        // to the old tail first. Already-following and empty chats need no extra request.
        onUserSentMessage = {
            if (!shouldAutoScroll && latestFeed.isNotEmpty()) pendingSendFeed = latestFeed
            shouldAutoScroll = true
            showWorkspaceCapsuleState.value = true
        },
    )
}

@Composable
internal fun ChatScreenGlobalEffects(
    viewModel: ChatViewModel,
    drawerState: DrawerState,
    isVisible: Boolean,
    systemCanSend: Boolean,
    cloudEnabled: Boolean,
    onOpenOpenCodeProviders: () -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isAnyGenerationOrTaskActive by viewModel.isAnyGenerationOrTaskActive.collectAsStateWithLifecycle()

    LaunchedEffect(isVisible) {
        if (!isVisible) drawerState.snapTo(DrawerValue.Closed)
        else {
            withFrameNanos { }
            withFrameNanos { }
            ai.antigem.data.local.LocalAgentLifecycleSignal.rendered()
        }
    }
    val drawerScreenWidthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val drawerValueBeforeResize = remember(drawerScreenWidthDp) { drawerState.targetValue }
    LaunchedEffect(drawerScreenWidthDp) {
        withFrameNanos { }
        withFrameNanos { }
        if (drawerState.currentValue != drawerValueBeforeResize && !drawerState.isAnimationRunning) {
            drawerState.snapTo(drawerValueBeforeResize)
        }
    }
    DisposableEffect(lifecycleOwner) {
        var lastBackgroundedAtMs = 0L
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    lastBackgroundedAtMs = android.os.SystemClock.elapsedRealtime()
                    viewModel.onAppBackgrounded()
                }
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> {
                    val backgroundedAt = lastBackgroundedAtMs
                    if (backgroundedAt > 0L) {
                        lastBackgroundedAtMs = 0L
                        val awayMs = android.os.SystemClock.elapsedRealtime() - backgroundedAt
                        viewModel.onAppReturnedFromBackground(awayMs)
                    } else if (event == Lifecycle.Event.ON_RESUME &&
                        !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode &&
                        ai.antigem.data.local.LocalServerManager.rustHostStatus.value is ai.antigem.data.local.LocalServerStatus.Error
                    ) {
                        viewModel.onAppForegrounded()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(isAnyGenerationOrTaskActive) {
        val window = (context as? Activity)?.window
        if (isAnyGenerationOrTaskActive) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    val drawerKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(drawerState.targetValue) {
        if (drawerState.targetValue == DrawerValue.Open) {
            focusManager.clearFocus(force = true)
            drawerKeyboard?.hide()
        }
    }
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) viewModel.onDrawerOpened()
    }
    val enabledAgents by viewModel.enabledAgents.collectAsStateWithLifecycle()
    val isActiveAgent: (ai.antigem.domain.model.AgentKind) -> Boolean = { kind ->
        kind in viewModel.enabledAgents.value &&
            (viewModel.currentConversation.value?.agent ?: viewModel.newChatAgent.value) == kind
    }
    listOf(
        ai.antigem.domain.model.AgentKind.OPENCODE,
        ai.antigem.domain.model.AgentKind.CODEX,
        ai.antigem.domain.model.AgentKind.CLAUDE,
        ai.antigem.domain.model.AgentKind.DSH,
    ).forEach { kind ->
        LaunchedEffect(kind) {
            viewModel.agentToastsFor(kind).collect {
                if (isActiveAgent(kind)) AppToastHelper.showToast(it, null)
            }
        }
    }
    LaunchedEffect(Unit) {
        ai.antigem.ui.opencode.OpenCodeUiEvents.openProviders.collect { onOpenOpenCodeProviders() }
    }
    LaunchedEffect(systemCanSend, cloudEnabled, enabledAgents) {
        if (ai.antigem.domain.model.AgentKind.AGY in enabledAgents && systemCanSend && cloudEnabled) {
            ai.antigem.data.session.RustBridgeControlStore.refreshAgyCloudProjects()
        }
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.authFeedbackMessage.collect { msg ->
                if (ai.antigem.domain.model.AgentKind.AGY in viewModel.enabledAgents.value) {
                    AppToastHelper.showToast(msg)
                }
            }
        }
    }
    LaunchedEffect(viewModel, context) {
        IdeDaemonManager.refreshProjectsOnConnectionChanges(context) { viewModel.conversations.value }
    }
}
