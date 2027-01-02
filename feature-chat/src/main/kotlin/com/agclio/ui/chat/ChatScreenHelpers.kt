package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.AppToastHelper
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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import com.agclio.data.preferences.AuthPreferences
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
import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.domain.model.AgentKind
import com.agclio.theme.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.agclio.ui.components.ToolCallExpansionCache
import com.agclio.ui.components.CodeBlockExpansionCache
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
    terminalDraftBinding: ChatTerminalDraftBinding? = null,
    developmentEditorSelected: () -> Boolean = { false },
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
    // The editor's initial text is an in-memory projection. Restore delivery/chips
    // after composition, under the same editor owner, not while the field is being mounted.
    LaunchedEffect(activeConversationKey, activeStorageScope) {
        viewModel.restoreDraftDelivery(activeConversationKey, activeStorageScope)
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
    val currentDevelopmentEditorSelected by rememberUpdatedState(developmentEditorSelected)
    DisposableEffect(terminalDraftBinding, inputState) {
        val release = terminalDraftBinding?.bind capture@{
            val key = activeConversationKey
            val storage = activeStorageScope
            fun target() = viewModel.screenshotDraftTarget().forTerminalDraft()
            val destination = target()
            // Only the currently mounted writable editor can own the handoff.
            if (!currentDevelopmentEditorSelected() || !destination.writable || (destination.focus.first ?: "new") != key ||
                viewModel.composerDraftScope(key) != storage) return@capture null
            val action: (String) -> Boolean = append@{ selection ->
                if (!currentDevelopmentEditorSelected() || activeConversationKey != key || activeStorageScope != storage ||
                    viewModel.composerDraftScope(key) != storage || target() != destination) return@append false
                val combined = appendTerminalSelection(inputState.text.toString(), selection) ?: return@append false
                inputState.setTextAndPlaceCursorAtEnd(combined)
                viewModel.setDraft(key, TextFieldValue(combined, inputState.selection), storage)
                true
            }
            action
        }
        onDispose { release?.invoke() }
    }
    val runHandoff by com.agclio.data.run.RunPanel.chatHandoff.collectAsStateWithLifecycle()
    LaunchedEffect(runHandoff) {
        val text = runHandoff ?: return@LaunchedEffect
        val current = inputState.text.toString()
        inputState.setTextAndPlaceCursorAtEnd(if (current.isBlank()) text else current.trimEnd() + "\n\n" + text)
        com.agclio.data.run.RunPanel.chatHandoff.value = null
    }
    val designContext=LocalContext.current
    val designHandoff by com.agclio.data.run.RunPanel.designHandoff.collectAsStateWithLifecycle()
    LaunchedEffect(designHandoff,activeConversationKey) {
        val handoff = designHandoff ?: return@LaunchedEffect
        // Never deliver to a different or newly replaced CLI session.
        if (activeConversationKey != handoff.target.key.conversationId || !viewModel.designTargetStillSelected(handoff.target)) return@LaunchedEffect
        try{com.agclio.data.session.AgclioV2ServicesClient.forPinnedSharedBridge().verifyDesignTarget(handoff.target)}
        catch(c:kotlinx.coroutines.CancellationException){throw c}catch(_:Exception){return@LaunchedEffect}
        if(activeConversationKey!=handoff.target.key.conversationId||!viewModel.designTargetStillSelected(handoff.target))return@LaunchedEffect
        val current = inputState.text.toString()
        inputState.setTextAndPlaceCursorAtEnd(if(current.isBlank()) handoff.text else current.trimEnd()+"\n\n"+handoff.text)
        handoff.imagePath?.let{path->
            viewModel.addAttachmentsFromUrisImpl(listOf(FileProvider.getUriForFile(designContext,"${designContext.packageName}.fileprovider",java.io.File(path))),designContext,sameDestination={viewModel.designTargetStillSelected(handoff.target)})
        }
        com.agclio.data.run.RunPanel.designHandoff.compareAndSet(handoff,null)
    }
    val slashTrigger by remember { computedStateOf { findSlashTrigger(inputState.text) } }
    val mentionTrigger by remember {
        computedStateOf {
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
    val isAtBottomState: State<Boolean>,
    val showScrollButtonState: State<Boolean>,
    val showWorkspaceCapsuleState: State<Boolean>,
    val shouldAutoScrollState: State<Boolean>,
    val isUserDraggingState: State<Boolean>,
    val onResumeFollowTail: () -> Unit,
    val onExpandComposer: () -> Unit,
    val onPauseFollowTail: () -> Unit,
    val onUserSentMessage: () -> Unit,
) {
    val isAtBottom: Boolean
        get() = isAtBottomState.value
    val showScrollButton: Boolean
        get() = showScrollButtonState.value
    val shouldAutoScroll: Boolean
        get() = shouldAutoScrollState.value
    val showWorkspaceCapsule: Boolean
        get() = showWorkspaceCapsuleState.value
    val isUserDragging: Boolean
        get() = isUserDraggingState.value
}

@Composable
private fun ChatScrollMotionToken(listState: LazyListState) {
    val isScrollInProgress by remember(listState) {
        computedStateOf { listState.isScrollInProgress }
    }
    com.agclio.ui.designsystem.DsRouteMotionToken(
        active = isScrollInProgress,
        kind = com.agclio.ui.designsystem.DsRouteMotionKind.Gesture,
    )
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
    var anchorRestored by remember(viewportKey) { mutableStateOf(false) }
    LaunchedEffect(feedItems, viewportKey) {
        val saved = initialSavedPos ?: return@LaunchedEffect
        val anchor = saved.itemKey ?: return@LaunchedEffect
        if (anchorRestored || saved.isNearBottom || listState.isScrollInProgress) return@LaunchedEffect
        val index = feedItems.indexOfFirst { it.key == anchor }
        if (index >= 0) {
            anchorRestored = true
            listState.scrollToItem(index, saved.offset.coerceAtLeast(0))
        }
    }

    ChatScrollMotionToken(listState)
    val density = LocalDensity.current
    val scrollAwayThresholdPx = remember(density) { with(density) { 120.dp.toPx() } }
    val isAtBottomState = remember(listState) {
        computedStateOf { listState.layoutInfo.totalItemsCount > 0 && !listState.canScrollForward }
    }
    val isAwayFromBottomState = remember(listState, scrollAwayThresholdPx) {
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
    val shouldAutoScrollRawState = remember(listState) { mutableStateOf(initialSavedPos?.isNearBottom ?: true) }
    val hideWorkspaceThresholdPx = remember(density) { with(density) { 80.dp.toPx() } }
    val showWorkspaceThresholdPx = remember(density) { with(density) { 36.dp.toPx() } }
    val isUserDraggingState = remember(listState) { mutableStateOf(false) }
    val composerMotion = remember(listState, hideWorkspaceThresholdPx, showWorkspaceThresholdPx) {
        ComposerScrollMotion(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset,
            hideWorkspaceThresholdPx, showWorkspaceThresholdPx)
    }
    val pendingSendFeedState = remember(listState) {
        mutableStateOf<List<ChatFeedItem>?>(null, referentialEqualityPolicy())
    }
    val latestFeedState = rememberUpdatedState(feedItems)
    LaunchedEffect(feedItems) {
        if (pendingSendFeedState.value !== feedItems) pendingSendFeedState.value = null
    }
    val showScrollButtonState = remember(isAwayFromBottomState, shouldAutoScrollRawState) {
        computedStateOf { isAwayFromBottomState.value && !shouldAutoScrollRawState.value }
    }
    val effectiveShouldAutoScrollState = remember(shouldAutoScrollRawState, pendingSendFeedState, latestFeedState) {
        computedStateOf { shouldAutoScrollRawState.value && pendingSendFeedState.value !== latestFeedState.value }
    }

    val focusCoordinator = com.agclio.ui.components.LocalAppFocusCoordinator.current
    val chatInputFocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    val emptyScrollState = rememberScrollState()

    val expandComposer = {
        composerMotion.onScrollIdle()
        showWorkspaceCapsuleState.value = true
    }
    val latestExpandComposer by rememberUpdatedState(expandComposer)
    DisposableEffect(focusCoordinator) {
        focusCoordinator.registerScreen(
            mode = com.agclio.AppViewMode.CHAT,
            isNativeViewHost = false,
            onRequestFocus = {
                latestExpandComposer()
                runCatching { chatInputFocusRequester.requestFocus(); true }.getOrDefault(false)
            },
            onClearFocus = { focusManager.clearFocus(force = true) }
        )
        onDispose { focusCoordinator.unregisterScreen(com.agclio.AppViewMode.CHAT) }
    }
    LaunchedEffect(listState, composerMotion) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    composerMotion.onDragStarted()
                    isUserDraggingState.value = true
                    shouldAutoScrollRawState.value = false
                    pendingSendFeedState.value = null
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> isUserDraggingState.value = false
            }
        }
    }
    LaunchedEffect(listState, composerMotion) {
        snapshotFlow {
            val index = listState.firstVisibleItemIndex.toLong()
            val offset = (listState.firstVisibleItemScrollOffset and 0x7FFFFFFF).toLong()
            val canForward = if (listState.canScrollForward) 1L else 0L
            (index shl 33) or (offset shl 1) or canForward
        }.collect { packed ->
            val index = (packed ushr 33).toInt()
            val offset = ((packed ushr 1) and 0x7FFFFFFFL).toInt()
            val canScrollForward = (packed and 1L) != 0L
            composerMotion.update(index, offset, canScrollForward, listState.isScrollInProgress, isUserDraggingState.value)
                ?.let { showWorkspaceCapsuleState.value = it }
        }
    }
    // Do not resume while a drag or its fling is still moving the viewport.
    LaunchedEffect(listState, composerMotion) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (!scrolling) {
                    composerMotion.onScrollIdle()
                    isUserDraggingState.value = false
                }
            }
    }
    LaunchedEffect(listState) {
        snapshotFlow { isAtBottomState.value && !isUserDraggingState.value && !listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { settledAtBottom ->
                if (settledAtBottom) {
                    shouldAutoScrollRawState.value = true
                    showWorkspaceCapsuleState.value = true
                }
            }
    }
    var hadFeedItems by remember(listState) { mutableStateOf(false) }
    SideEffect { if (hasFeedItems) hadFeedItems = true }
    DisposableEffect(convKey, listState) {
        onDispose {
            if (convKey != "empty") saveVisibleConversationScroll(convKey, hadFeedItems, listState, isAtBottomState.value)
        }
    }
    return ChatListScrollState(
        listState = listState,
        emptyScrollState = emptyScrollState,
        chatInputFocusRequester = chatInputFocusRequester,
        isAtBottomState = isAtBottomState,
        showScrollButtonState = showScrollButtonState,
        showWorkspaceCapsuleState = showWorkspaceCapsuleState,
        shouldAutoScrollState = effectiveShouldAutoScrollState,
        isUserDraggingState = isUserDraggingState,
        onResumeFollowTail = {
            pendingSendFeedState.value = null
            shouldAutoScrollRawState.value = true
            expandComposer()
        },
        // Tapping the input capsule expands it in place. It is not a request
        // to jump over the entire historical transcript to the live tail.
        onExpandComposer = expandComposer,
        onPauseFollowTail = {
            pendingSendFeedState.value = null
            shouldAutoScrollRawState.value = false
        },
        // When sending from history, wait for the projected message rather than jumping
        // to the old tail first. Already-following and empty chats need no extra request.
        onUserSentMessage = {
            if (!shouldAutoScrollRawState.value && latestFeedState.value.isNotEmpty()) {
                pendingSendFeedState.value = latestFeedState.value
            }
            shouldAutoScrollRawState.value = true
            expandComposer()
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
            com.agclio.data.local.LocalAgentLifecycleSignal.rendered()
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
                        !com.agclio.data.preferences.AuthPreferences.currentRemoteMode &&
                        com.agclio.data.local.LocalServerManager.rustHostStatus.value is com.agclio.data.local.LocalServerStatus.Error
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
    val isActiveAgent: (com.agclio.domain.model.AgentKind) -> Boolean = { kind ->
        kind in viewModel.enabledAgents.value &&
            (viewModel.currentConversation.value?.agent ?: viewModel.newChatAgent.value) == kind
    }
    listOf(
        com.agclio.domain.model.AgentKind.OPENCODE,
        com.agclio.domain.model.AgentKind.CODEX,
        com.agclio.domain.model.AgentKind.CLAUDE,
        com.agclio.domain.model.AgentKind.DSH,
    ).forEach { kind ->
        LaunchedEffect(kind) {
            viewModel.agentToastsFor(kind).collect {
                if (isActiveAgent(kind)) AppToastHelper.showToast(it, null)
            }
        }
    }
    LaunchedEffect(Unit) {
        com.agclio.ui.opencode.OpenCodeUiEvents.openProviders.collect { onOpenOpenCodeProviders() }
    }
    LaunchedEffect(systemCanSend, cloudEnabled, enabledAgents) {
        if (com.agclio.domain.model.AgentKind.AGY in enabledAgents && systemCanSend && cloudEnabled) {
            com.agclio.data.session.RustBridgeControlStore.refreshAgyCloudProjects()
        }
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.authFeedbackMessage.collect { msg ->
                if (com.agclio.domain.model.AgentKind.AGY in viewModel.enabledAgents.value) {
                    AppToastHelper.showToast(msg)
                }
            }
        }
    }
    LaunchedEffect(viewModel, context) {
        IdeDaemonManager.refreshProjectsOnConnectionChanges(context) { viewModel.conversations.value }
    }
}
