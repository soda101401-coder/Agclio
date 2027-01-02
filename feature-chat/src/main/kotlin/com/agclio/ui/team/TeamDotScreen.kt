package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import androidx.compose.animation.AnimatedContent
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.SelectTextSheet
import com.agclio.data.files.FileOpener
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.ui.components.FullScreenImageDialog
import com.agclio.theme.rememberDsPopupTriggerState
import com.agclio.ui.chat.HudPull
import com.agclio.ui.components.AttachmentSelectorBottomSheet
import androidx.compose.ui.unit.IntRect
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.agclio.ui.components.copyPlainTextToClipboard
import android.os.Build
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.dsMaterialHasBackdrop
import com.agclio.ui.designsystem.LocalPageFooterHeight
import com.agclio.ui.designsystem.LocalPageHeaderHeight
import com.agclio.ui.designsystem.LocalMaterialPageActive
import com.agclio.ui.designsystem.DS_CHAT_TOP_EDGE_SOLID_FRACTION
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Pure Dots-style dual-sided IM screen.
 * Clean 3-point floating header (Back | Center Avatar + Name pill | Call) +
 * pure right/left chat bubbles + clean floating pill composer.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
private enum class TeamDotScreenPage { CHAT, GROUP_INFO, HUB }

private enum class TeamDotRoomSwitcherSource { HEADER, COMPOSER, SHEET }

@Composable
internal fun TeamDotConversation(
    controller: TeamDotController,
    onBackToChat: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
    onOpenVideoStudio: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    isBrowserSurfaceVisible: Boolean = true,
    dictation: com.agclio.ui.chat.DotDictationBinding? = null,
) {
    val state by controller.chromeStateFlow.collectAsStateWithLifecycle()
    val roomStates = rememberSaveableStateHolder()
    var savedRoomKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val existingRoomIds = state.rooms.map { it.id }
    LaunchedEffect(existingRoomIds, state.activeThreadId) {
        val retained = dotRetainedRoomStateKeys(savedRoomKeys, existingRoomIds.toSet(), state.activeThreadId)
        (savedRoomKeys - retained.toSet()).forEach(roomStates::removeState)
        savedRoomKeys = ArrayList(retained)
    }
    roomStates.SaveableStateProvider(state.activeThreadId) {
        TeamDotRoomConversation(state, controller, onBackToChat, onStartVoiceCall,
            onOpenVideoStudio, modifier, isBrowserSurfaceVisible, dictation)
    }
}

/** Keep only visited rooms still present in the authoritative room projection.
 * An empty/loading projection cannot prove deletion.
 */
internal fun dotRetainedRoomStateKeys(saved: List<String>, existing: Set<String>, active: String): List<String> =
    if (active.isBlank() || active !in existing) saved
    else (saved.filter { it in existing } + active).distinct()

/** A room owns its transient page/overlay instances; only its draft and scroll
 * are saveable across a switch. An outgoing room cannot reuse the next room's UI. */
@Composable
private fun TeamDotRoomConversation(
    state: TeamDotUiState,
    controller: TeamDotController,
    onBackToChat: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
    onOpenVideoStudio: (() -> Unit)?,
    modifier: Modifier,
    isBrowserSurfaceVisible: Boolean,
    dictation: com.agclio.ui.chat.DotDictationBinding?,
) {
    fun ownsRoom() = controller.convStore.activeThreadId.value == state.activeThreadId
    TeamDotScheduleConfirmation(controller, state.activeThreadId)
    var draft by rememberSaveable(state.activeThreadId) { mutableStateOf("") }
    val schedulingDraftRoomId by controller.schedulingDraftRoomId.collectAsStateWithLifecycle()
    val scheduleDraftPrefix = stringResource(R.string.local_automations_agent_draft)
    LaunchedEffect(schedulingDraftRoomId, state.activeThreadId) {
        if (schedulingDraftRoomId == state.activeThreadId && ownsRoom() &&
            controller.schedulingDraftRoomId.compareAndSet(state.activeThreadId, null) && draft.isBlank()) {
            draft = scheduleDraftPrefix
        }
    }
    var focusedReplyTarget by remember(state.activeThreadId) { mutableStateOf<TeamDotFocusedReplyTarget?>(null) }
    var replyFromSwipe by remember(state.activeThreadId) { mutableStateOf(false) }
    fun selectReply(target: TeamDotMessageMenuTarget, fromSwipe: Boolean = false) {
        if (!ownsRoom()) return
        val selected = controller.timelineMessagesFlow.value.focusedReplyTarget(state.activeThreadId, target) ?: return
        replyFromSwipe = fromSwipe
        focusedReplyTarget = selected
    }
    var contextTarget by remember(state.activeThreadId) { mutableStateOf<TeamDotMessageMenuTarget?>(null) }
    var liftedContextMessage by remember(state.activeThreadId) { mutableStateOf<TeamDotMessageMenuTarget?>(null) }
    var selectTextContent by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val reducedMotion = AgclioDesign.reducedMotion
    fun addPickedUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        if (ownsRoom()) controller.addAttachmentsFromUris(uris)
        else AppToastHelper.showToast(
            context.getString(R.string.team_dot_import_cancelled_room_changed), ChatToastType.ERROR,
        )
    }
    val inGroup = state.mode == TeamDotMode.GROUP_CHAT
    val isVideoRoom = inGroup && TeamDotGroupPreset.fromId(state.groupPresetId) == TeamDotGroupPreset.VIDEO_TEAM
    val activeVideoProject = rememberCurrentVideoProject(controller, state.activeThreadId, isVideoRoom)
    val videoPreview = rememberVideoLivePreview(activeVideoProject)
    val selfSenderLabel = if (inGroup) {
        state.ownerNickname.ifBlank { stringResource(R.string.team_dot_you) }
    } else {
        stringResource(R.string.team_dot_you)
    }
    // Existing room membership is independent of a transient model catalog read.
    // The same roster is used for @, read receipts and native dispatch.
    val members = state.groupMembers
    val membersById = remember(members) { members.associateBy { it.memberId } }
    val sendEnabled = if (inGroup) members.size >= 2 else true
    val startVoiceCall = onStartVoiceCall.takeUnless { inGroup }
    var activePage by remember { mutableStateOf(TeamDotScreenPage.CHAT) }
    val activeRoomVisible by androidx.compose.runtime.rememberUpdatedState(
        activePage == TeamDotScreenPage.CHAT && isBrowserSurfaceVisible,
    )
    val dotNativeAgy by androidx.compose.runtime.rememberUpdatedState(!inGroup && state.coordinatorAgent == com.agclio.domain.model.AgentKind.AGY)
    val mounted = remember { mutableStateOf(true) }
    val dictationDestination = remember(state.activeThreadId) {
        com.agclio.ui.chat.DotDictationDestination(
            isCurrent = { mounted.value && activeRoomVisible && ownsRoom() },
            readDraft = { draft },
            writeDraft = { draft = it },
            mayUseNativeAgy = { dotNativeAgy },
        )
    }
    val latestDictation by androidx.compose.runtime.rememberUpdatedState(dictation)
    androidx.compose.runtime.DisposableEffect(dictationDestination) {
        mounted.value = true
        onDispose {
            latestDictation?.cancel?.invoke(dictationDestination)
            mounted.value = false
        }
    }
    LaunchedEffect(activeRoomVisible) {
        if (!activeRoomVisible) latestDictation?.cancel?.invoke(dictationDestination)
    }

    // Keep the existing Hub-page holder at the room owner, not the outgoing
    // animated Hub content. Closing/reopening Hub restores list/filter for
    // this room; deleting the room removes the enclosing saved state.
    val hubPageState = rememberSaveableStateHolder()
    var hubReturnPage by remember { mutableStateOf(TeamDotScreenPage.CHAT) }
    var receiptSheetMessageId by remember { mutableStateOf<String?>(null) }
    var showQuickAnnouncementEditor by remember { mutableStateOf(false) }
    var hubInitialPage by remember { mutableStateOf(DotHubPage.PROFILE) }
    var showDotBuiltInPromptSheet by remember { mutableStateOf(false) }
    var showRoomSwitcher by remember { mutableStateOf(false) }
    var roomSwitcherSource by remember { mutableStateOf<TeamDotRoomSwitcherSource?>(null) }
    val roomHeaderTrigger = rememberDsPopupTriggerState()
    fun openRoomSwitcher(source: TeamDotRoomSwitcherSource) {
        if (roomSwitcherSource != null) return
        roomSwitcherSource = if (state.rooms.size >= DOT_ROOM_SHEET_UPGRADE_THRESHOLD) {
            TeamDotRoomSwitcherSource.SHEET
        } else source
        showRoomSwitcher = true
    }
    fun roomSwitcherClosed() {
        showRoomSwitcher = false
        roomSwitcherSource = null
    }
    var showAttachPicker by remember { mutableStateOf(false) }
    val attachmentAnchorState = remember { mutableStateOf<IntRect?>(null) }
    val attachmentMenuTrigger = rememberDsPopupTriggerState()
    val focusedAttachmentAnchorState = remember { mutableStateOf<IntRect?>(null) }
    val focusedAttachmentMenuTrigger = rememberDsPopupTriggerState()
    fun clearReplyState() {
        if (focusedReplyTarget != null) showAttachPicker = false
        focusedReplyTarget = null
        replyFromSwipe = false
    }
    val dotHudPull = remember { HudPull() }
    var previewImage by remember { mutableStateOf<Pair<String, String>?>(null) }
    var pendingSaveFile by remember { mutableStateOf<TeamDotOutputFile?>(null) }
    var tempCameraUri by remember { mutableStateOf<Uri?>(null) }
    val listState = rememberLazyListState()
    LaunchedEffect(activePage, isBrowserSurfaceVisible) {
        if (activePage != TeamDotScreenPage.CHAT || !isBrowserSurfaceVisible) {
            roomSwitcherClosed()
            showAttachPicker = false
            contextTarget = null
            clearReplyState()
            receiptSheetMessageId = null
            selectTextContent = null
            previewImage = null
            showQuickAnnouncementEditor = false
        }
    }
    val uiScope = rememberCoroutineScope()
    val isWorkMode = state.dotWorkProfile == DotWorkProfile.WORK
    val browser = rememberDotBrowserActions(controller, state, isBrowserSurfaceVisible)
    val runtimeHomePath = remember(context) {
        runCatching { RuntimeEnvironments.current(context).homePath }.getOrNull()
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 5),
    ) { uris ->
        addPickedUris(uris)
    }

    val cameraPhotoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { success ->
        val uri = tempCameraUri
        tempCameraUri = null
        if (success && uri != null) addPickedUris(listOf(uri))
    }

    val launchCameraCapture: () -> Unit = {
        runCatching {
            val photoFile = File.createTempFile("dot_camera_", ".jpg", context.cacheDir)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photoFile)
            tempCameraUri = uri
            cameraPhotoLauncher.launch(uri)
        }.onFailure {
            tempCameraUri = null
            AppToastHelper.showToast(context.getString(R.string.team_dot_file_open_failed), ChatToastType.ERROR)
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!ownsRoom()) return@rememberLauncherForActivityResult
        if (granted) {
            launchCameraCapture()
        } else {
            AppToastHelper.showNotice(
                message = context.getString(R.string.team_dot_camera_permission_denied),
                type = ChatToastType.ERROR,
                actionLabel = context.getString(R.string.team_dot_open_app_settings),
                onAction = {
                    runCatching {
                        val intent = android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null),
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    }
                },
                dedupeKey = "team_dot:camera_permission",
            )
        }
    }

    val onTakePhotoClick: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            launchCameraCapture()
        } else {
            cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        addPickedUris(uris)
    }

    val saveFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { destUri ->
        val target = pendingSaveFile
        pendingSaveFile = null
        if (destUri == null || target == null) return@rememberLauncherForActivityResult
        uiScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val localFile = FileOpener.materialize(context, target.path, target.sizeBytes).getOrThrow()
                    context.contentResolver.openOutputStream(destUri)?.use { out ->
                        localFile.inputStream().use { input -> input.copyTo(out) }
                    } ?: error("OutputStream unavailable")
                }
            }
            if (saved.isSuccess) {
                AppToastHelper.showToast(
                    context.getString(R.string.team_dot_file_saved, target.name),
                    ChatToastType.SUCCESS,
                )
            } else {
                AppToastHelper.showToast(
                    context.getString(R.string.team_dot_file_save_failed),
                    ChatToastType.ERROR,
                )
            }
        }
    }

    val openUserAttachment: (TeamDotAttachment) -> Unit = { att ->
        val target = att.localUri?.takeIf { it.isNotBlank() } ?: att.path
        if (target.isNotBlank()) {
            if (att.isImage) {
                previewImage = target to att.name
            } else if (target.startsWith("content://")) {
                FileOpener.view(
                    context = context,
                    uri = Uri.parse(target),
                    name = att.name,
                    contentMime = att.mimeType,
                )?.let { AppToastHelper.showToast(it, ChatToastType.ERROR) }
            } else {
                uiScope.launch {
                    val uriRes = FileOpener.uriFor(context, target, att.size)
                    uriRes.onSuccess { uri ->
                        FileOpener.view(context, uri, att.name, contentMime = att.mimeType)?.let {
                            AppToastHelper.showToast(it, ChatToastType.ERROR)
                        }
                    }.onFailure {
                        AppToastHelper.showToast(context.getString(R.string.team_dot_file_open_failed), ChatToastType.ERROR)
                    }
                }
            }
        }
    }

    val openOutputFile: (TeamDotOutputFile) -> Unit = { file ->
        if (file.isImage) {
            previewImage = file.path to file.name
        } else {
            uiScope.launch {
                val uriRes = FileOpener.uriFor(context, file.path, file.sizeBytes)
                uriRes.onSuccess { uri ->
                    FileOpener.view(context, uri, file.name, contentMime = file.mimeType)?.let {
                        AppToastHelper.showToast(it, ChatToastType.ERROR)
                    }
                }.onFailure {
                    AppToastHelper.showToast(context.getString(R.string.team_dot_file_open_failed), ChatToastType.ERROR)
                }
            }
        }
    }

    val saveOutputFile: (TeamDotOutputFile) -> Unit = { file ->
        pendingSaveFile = file
        runCatching { saveFileLauncher.launch(file.name) }.onFailure {
            pendingSaveFile = null
            AppToastHelper.showToast(context.getString(R.string.team_dot_file_save_failed), ChatToastType.ERROR)
        }
    }

    val shareOutputFile: (TeamDotOutputFile) -> Unit = { file ->
        uiScope.launch {
            val uriRes = FileOpener.uriFor(context, file.path, file.sizeBytes)
            uriRes.onSuccess { uri ->
                FileOpener.share(context, listOf(uri to file.name))?.let {
                    AppToastHelper.showToast(it, ChatToastType.ERROR)
                }
            }.onFailure {
                AppToastHelper.showToast(context.getString(R.string.team_dot_file_open_failed), ChatToastType.ERROR)
            }
        }
    }

    // Seed seen keys per thread so history never re-animates, while newly arriving messages animate in.
    val animatedIds = remember(state.activeThreadId) {
        controller.timelineMessagesFlow.value.messagesFor(state.activeThreadId).orEmpty().mapTo(hashSetOf()) { item ->
            (item as? TeamDotThreadItem.DotBubble)?.stableKey ?: item.id
        }
    }

    fun sendDraft(expectedReply: TeamDotFocusedReplyTarget?) {
        if (!ownsRoom() || !activeRoomVisible || focusedReplyTarget != expectedReply) return
        val toSend = draft.trim()
        controller.switchPendingAttachmentRoom(state.activeThreadId)
        val currentAttachments = controller.pendingAttachments.value
        val hasReadyAtt = currentAttachments.any { !it.isUploading }
        val anyUploading = currentAttachments.any { it.isUploading }
        val currentThread = controller.convStore.threads.value.firstOrNull { it.id == state.activeThreadId }
        val currentSendEnabled = !inGroup || (currentThread?.mode == TeamDotMode.GROUP_CHAT &&
            controller.prefs.config.value.forRoomProjection(currentThread).groupMembers.size >= 2)
        if (!currentSendEnabled || anyUploading || (toSend.isEmpty() && !hasReadyAtt)) return
        if (expectedReply != null &&
            !expectedReply.belongsTo(state.activeThreadId, controller.timelineMessagesFlow.value)) {
            AppToastHelper.showToast(context.getString(R.string.team_dot_reply_source_unavailable), ChatToastType.ERROR)
            clearReplyState()
            return
        }
        draft = ""
        clearReplyState()
        controller.sendMessage(toSend, replyTo = expectedReply?.replyRef)
    }

    val blurModifier = when {
        focusedReplyTarget != null && !reducedMotion && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            Modifier.blur(18.dp)
        contextTarget != null && !reducedMotion && dsMaterialHasBackdrop() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            Modifier.blur(12.dp)
        else -> Modifier
    }

    val isHeaderScrolled by remember(listState) {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 24
        }
    }
    val backBadgeCount = state.waitingApprovalNodes.size + state.activeNodes.size
    val reactionCoordinator = remember(state.activeThreadId) { TeamDotReactionFlightCoordinator() }
    LaunchedEffect(reducedMotion) {
        if (!reducedMotion) prewarmQuickReactionEmojis(context)
    }
    val density = LocalDensity.current.density

    CompositionLocalProvider(LocalDotEmojiAnimationMode provides state.dotEmojiAnimationMode) {
    Box(modifier = modifier.fillMaxSize()) {
    AnimatedContent(
        targetState = activePage,
        modifier = Modifier.fillMaxSize().clipToBounds(),
        transitionSpec = {
            AppMotion.Transitions.horizontalPush(
                forward = targetState.ordinal > initialState.ordinal,
                reducedMotion = reducedMotion,
            )
        },
        label = "team_dot_screen_stack",
    ) { page ->
    when (page) {
    TeamDotScreenPage.CHAT -> Box(modifier = Modifier.fillMaxSize()) {
    DsPageFrame(
        modifier = Modifier.fillMaxSize().then(blurModifier),
        overlayHeader = true,
        // Same progressive fade as the regular chat toolbar, over Dot's own canvas.
        overlayHeaderSolidFraction = DS_CHAT_TOP_EDGE_SOLID_FRACTION,
        overlayHeaderBackdrop = LocalMaterialPageActive.current ?: isBrowserSurfaceVisible,
        overlayHeaderFadeFrostedBoundary = true,
        header = {
            val activeExec = rememberDotActiveExecution(controller, state.activeThreadId)
            val activeVideoLive = videoPreview.value
            val headerLiveStatusOverride: String? = when {
                activeExec?.waitingApproval == true -> activeExec.label
                activeVideoLive?.running == true -> stringResource(videoPhaseLabelRes(activeVideoLive.phase))
                activeExec != null -> activeExec.label
                else -> null
            }

            Column(modifier = Modifier.fillMaxWidth()) {
                TeamDotTopHeader(
                    state = state,
                    members = members,
                    onBackToChat = onBackToChat,
                    onOpenHub = {
                        if (inGroup) {
                            activePage = TeamDotScreenPage.GROUP_INFO
                        } else {
                            hubReturnPage = TeamDotScreenPage.CHAT
                            hubInitialPage = DotHubPage.PROFILE
                            activePage = TeamDotScreenPage.HUB
                        }
                    },
                    onStartVoiceCall = startVoiceCall,
                    onOpenMore = {
                        hubReturnPage = TeamDotScreenPage.CHAT
                        hubInitialPage = DotHubPage.SETTINGS
                        activePage = TeamDotScreenPage.HUB
                    },
                    onSwitchMode = controller::setMode,
                    onLongPressCapsule = { openRoomSwitcher(TeamDotRoomSwitcherSource.HEADER) },
                    isScrolled = isHeaderScrolled,
                    badgeCount = backBadgeCount,
                    hudPull = dotHudPull,
                    roomSwitcherTrigger = roomHeaderTrigger,
                    roomSwitcherExpanded = showRoomSwitcher && roomSwitcherSource == TeamDotRoomSwitcherSource.HEADER,
                    roomSwitcherPopup = {
                        if (roomSwitcherSource == TeamDotRoomSwitcherSource.HEADER) {
                            TeamDotRoomSwitcherPopup(
                                expanded = showRoomSwitcher,
                                trigger = roomHeaderTrigger,
                                rooms = state.rooms,
                                activeRoomId = state.activeThreadId,
                                onDismiss = { showRoomSwitcher = false },
                                onClosed = ::roomSwitcherClosed,
                                onSelectRoom = controller::switchToRoom,
                                onCreateRoom = { preset, mode, work ->
                                    controller.createAndEnterRoom(preset, mode, customWorkProfile = work)
                                },
                            )
                        }
                    },
                    liveStatusOverride = headerLiveStatusOverride,
                )
                if (inGroup) {
                    TeamDotGroupBanners(
                        announcement = state.groupAnnouncement,
                        pinnedMessages = state.pinnedMessages,
                        onOpenAnnouncementEditor = { showQuickAnnouncementEditor = true },
                        onUnpinMessage = controller::unpinMessage,
                    )
                }
            }
        },
        footer = {
            Column(modifier = Modifier.fillMaxWidth()) {
                TeamDotComposerFooter(
                draft = draft,
                onDraftChange = { draft = it },
                replyTo = null,
                replyFromSwipe = false,
                onClearReply = ::clearReplyState,
                sendEnabled = sendEnabled,
                inGroup = inGroup,
                members = members,
                pendingAttachments = state.pendingAttachments,
                onOpenHub = {
                    if (inGroup) {
                        activePage = TeamDotScreenPage.GROUP_INFO
                    } else {
                        hubReturnPage = TeamDotScreenPage.CHAT
                        hubInitialPage = DotHubPage.SETTINGS
                        activePage = TeamDotScreenPage.HUB
                    }
                },
                isAttachmentMenuOpen = focusedReplyTarget == null && (showAttachPicker ||
                    (showRoomSwitcher && roomSwitcherSource == TeamDotRoomSwitcherSource.COMPOSER)),
                attachmentMenuTrigger = attachmentMenuTrigger,
                onAttachmentAnchorChanged = { attachmentAnchorState.value = it },
                onPickAttachment = {
                    if (focusedReplyTarget != null) return@TeamDotComposerFooter
                    if (roomSwitcherSource == TeamDotRoomSwitcherSource.COMPOSER) {
                        showRoomSwitcher = false
                    } else if (roomSwitcherSource == null) {
                        showAttachPicker = !showAttachPicker
                    }
                },
                onRemovePendingAttachment = { id ->
                    if (ownsRoom() && activeRoomVisible && focusedReplyTarget == null) controller.removePendingAttachment(id)
                },
                onSend = { sendDraft(null) },
                onStartDictation = dictation?.let { binding ->
                    { binding.start(dictationDestination) }
                },
                recording = dictation?.recording?.takeIf { dictation.owner === dictationDestination },
                roomSwitcherPopup = {
                    if (roomSwitcherSource == TeamDotRoomSwitcherSource.COMPOSER) {
                        TeamDotRoomSwitcherPopup(
                            expanded = showRoomSwitcher,
                            trigger = attachmentMenuTrigger,
                            preferAbove = true,
                            rooms = state.rooms,
                            activeRoomId = state.activeThreadId,
                            onDismiss = { showRoomSwitcher = false },
                            onClosed = ::roomSwitcherClosed,
                            onSelectRoom = controller::switchToRoom,
                            onCreateRoom = { preset, mode, work ->
                                controller.createAndEnterRoom(preset, mode, customWorkProfile = work)
                            },
                        )
                    }
                },
            )
            }
        },
    ) {
        val headerHeight = LocalPageHeaderHeight.current
        val footerHeight = LocalPageFooterHeight.current
        TeamDotTimelineHost(
            controller = controller,
            activeThreadId = state.activeThreadId,
            inGroup = inGroup,
            selfSenderLabel = selfSenderLabel,
            coordinatorDisplayName = state.coordinatorDisplayName,
            coordinatorAgent = state.coordinatorAgent,
            bubbleStyle = state.dotBubbleStyle,
            hiddenMessage = liftedContextMessage,
            members = members,
            membersById = membersById,
            animatedIds = animatedIds,
            listState = listState,
            replyFromSwipe = replyFromSwipe,
            headerHeight = headerHeight,
            footerHeight = footerHeight,
            runtimeHomePath = runtimeHomePath,
            onMentionMember = { item ->
                if (ownsRoom() && activeRoomVisible && inGroup && dictation?.owner !== dictationDestination) {
                    val thread = controller.convStore.threads.value.firstOrNull { it.id == state.activeThreadId }
                    val member = thread?.takeIf { it.mode == TeamDotMode.GROUP_CHAT }?.let {
                        controller.prefs.config.value.forRoomProjection(it).groupMembers.firstOrNull { m ->
                            m.memberId == item.groupMemberId
                        }
                    }
                    resolveDotBubbleMention(item, member)?.let { draft = applyMentionSelection(draft, it) }
                }
            },
            onOpenGroupInfo = { activePage = TeamDotScreenPage.GROUP_INFO },
            onSelectReply = { target, fromSwipe -> if (activeRoomVisible) selectReply(target, fromSwipe = fromSwipe) },
            onOpenContext = { contextTarget = it },
            onOpenReceiptSheet = { receiptSheetMessageId = it },
            onOpenAttachment = openUserAttachment,
            onOpenOutputFile = openOutputFile,
            onSaveOutputFile = saveOutputFile,
            onShareOutputFile = shareOutputFile,
            activeVideoProject = activeVideoProject,
            videoLive = videoPreview.value,
            browserPreviewVisible = isBrowserSurfaceVisible && activePage == TeamDotScreenPage.CHAT,
            browserOwnerMatches = browser.owns,
            onTakeOverVideoStudio = onOpenVideoStudio?.let { openStudio ->
                { project, wasRunning ->
                    if (wasRunning) {
                        state.activeNodes.forEach(controller::cancelNode)
                    }
                    com.agclio.core.video.VideoStudioProjectHandoff.open(project.planId, project.profile)
                    openStudio()
                }
            },
            reactionCoordinator = reactionCoordinator,
            onToggleReaction = { messageId, emoji ->
                if (ownsRoom() && activeRoomVisible) controller.toggleMessageReaction(state.activeThreadId, messageId, emoji)
            },
        )
    }

        TeamDotPullDownHudHost(
            pull = dotHudPull,
            chromeState = state,
            controller = controller,
            members = members,
            onSwitchMode = controller::setMode,
            onSelectRoom = controller::switchToRoom,
            onOpenSettings = {
                if (inGroup) {
                    activePage = TeamDotScreenPage.GROUP_INFO
                } else {
                    hubReturnPage = TeamDotScreenPage.CHAT
                    hubInitialPage = DotHubPage.PROFILE
                    activePage = TeamDotScreenPage.HUB
                }
            },
            onNudgeMember = if (inGroup) controller::nudgeGroupMember else null,
        )
    }

    TeamDotScreenPage.GROUP_INFO -> TeamDotGroupInfoSheet(
        state = state,
        isActive = page == activePage,
        onDismiss = { activePage = TeamDotScreenPage.CHAT },
        onSetMode = { nextMode ->
            controller.setMode(nextMode)
            if (nextMode != TeamDotMode.GROUP_CHAT) activePage = TeamDotScreenPage.CHAT
        },
        onApplyGroupPreset = controller::applyGroupPreset,
        onUpdateGroupProfile = controller::updateGroupProfile,
        onUpdateAnnouncement = controller::updateGroupAnnouncement,
        onAddMember = { option, name, role ->
            controller.addGroupMember(option = option, displayName = name, roleTitle = role)
        },
        onUpdateMember = controller::updateGroupMember,
        onRemoveMember = controller::removeGroupMember,
        onUnpinMessage = controller::unpinMessage,
        onAddGroupFile = controller::addGroupFile,
        onRemoveGroupFile = controller::removeGroupFile,
        onSummarizeGroup = controller::summarizeGroupDiscussion,
        onSetRoutingPolicy = controller::setGroupRoutingPolicy,
        onSetWorkAdministrator = controller::setWorkAdministrator,
        onSetMaxRelayRounds = controller::setMaxRelayRounds,
        onOpenDotSettings = {
            hubReturnPage = TeamDotScreenPage.GROUP_INFO
            hubInitialPage = DotHubPage.SETTINGS
            activePage = TeamDotScreenPage.HUB
        },
        onClearHistory = controller::clearCurrentHistory,
        onDeleteGroup = controller::deleteCustomGroup,
    )

    TeamDotScreenPage.HUB -> TeamDotHubSheet(
        state = state,
        pageState = hubPageState,
        isActive = page == activePage,
        initialPage = hubInitialPage,
        onTogglePinnedModel = controller::togglePinnedModel,
        onSetMode = controller::setMode,
        onToggleGroupMember = controller::toggleGroupMember,
        onSetRoutingPolicy = controller::setGroupRoutingPolicy,
        onSetWorkAdministrator = controller::setWorkAdministrator,
        onSetMaxRelayRounds = controller::setMaxRelayRounds,
        onSelectModel = { option ->
            controller.selectModel(option)
        },
        onSelectReasoningTier = controller::selectReasoningTier,
        onSelectAutoReasoning = controller::selectAutoReasoningTier,
        onSetWorkProfile = controller::setDotWorkProfile,
        onSetBuiltInEnabled = controller::setDotBuiltInEnabled,
        onOpenBuiltInPrompt = {
            showDotBuiltInPromptSheet = true
        },
        onSelectChatStyle = controller::setDotChatStyle,
        onSelectBubbleStyle = controller::setDotBubbleStyle,
        onSelectEmojiAnimationMode = controller::setDotEmojiAnimationMode,
        onUpdateCustomInstructions = controller::setDotCustomInstructions,
        onUpdateDotProfile = controller::updateDotProfile,
        onStartNewTopic = controller::startNewTopic,
        onCancelNode = controller::cancelNode,
        onDismissNode = controller::dismissNode,
        onResolveApproval = controller::resolveApproval,
        onHoldMailbox = controller::holdRootMailbox,
        onResumeMailbox = controller::resumeRootMailbox,
        onFlushWakeups = controller::flushPendingWakeups,
        onResetRoot = controller::resetRootState,
        onOpenBrowser = browser.open.takeIf { isWorkMode },
        hasActiveBrowser = browser.hasBrowser,
        onDismiss = { activePage = hubReturnPage },
    )
    }
    }

    TeamDotFocusedReplyOverlay(
        target = focusedReplyTarget,
        headerTitle = if (inGroup) {
            focusedReplyTarget?.replyRef?.senderName?.takeIf { it.isNotBlank() } ?: state.coordinatorDisplayName
        } else {
            state.coordinatorDisplayName
        },
        avatarText = if (inGroup) state.groupAvatarEmoji else state.dotAvatarEmoji,
        agentKind = if (inGroup) focusedReplyTarget?.replyRef?.senderAgent else state.coordinatorAgent,
        bubbleStyle = state.dotBubbleStyle,
        draft = draft,
        onDraftChange = { draft = it },
        sendEnabled = sendEnabled,
        pendingAttachments = state.pendingAttachments,
        onRemovePendingAttachment = { id ->
            if (ownsRoom() && activeRoomVisible && focusedReplyTarget != null) controller.removePendingAttachment(id)
        },
        attachmentMenuTrigger = focusedAttachmentMenuTrigger,
        isAttachmentMenuOpen = showAttachPicker && focusedReplyTarget != null,
        onAttachmentAnchorChanged = { focusedAttachmentAnchorState.value = it },
        onPickAttachment = {
            if (ownsRoom() && activeRoomVisible && focusedReplyTarget != null && roomSwitcherSource == null) {
                showAttachPicker = !showAttachPicker
            }
        },
        onSend = ::sendDraft,
        onDismiss = ::clearReplyState,
    )
    TeamDotReactionFlightOverlay(coordinator = reactionCoordinator)
    }

    val contextSelectedReactionEmojis = remember(contextTarget?.messageId, state.activeThreadId) {
        val targetId = contextTarget?.messageId ?: return@remember emptySet()
        val existingItem = controller.timelineMessagesFlow.value
            .messagesFor(state.activeThreadId)
            ?.firstOrNull { it.id == targetId }
        val existingReactions = when (existingItem) {
            is TeamDotThreadItem.UserBubble -> existingItem.reactions
            is TeamDotThreadItem.DotBubble -> existingItem.reactions
            else -> emptyList()
        }
        existingReactions.asSequence().filter { it.mine }.map { it.emoji }.toSet()
    }
    TeamDotMessageContextOverlay(
        target = contextTarget,
        selectedReactionEmojis = contextSelectedReactionEmojis,
        bubbleStyle = state.dotBubbleStyle,
        onLiftedMessageChanged = { liftedContextMessage = it },
        onReply = { target ->
            if (ownsRoom() && activeRoomVisible) selectReply(target)
            contextTarget = null
        },
        onCopy = { target ->
            if (ownsRoom() && activeRoomVisible) copyPlainTextToClipboard(
                context = context,
                label = "Dot",
                text = target.text,
                toastMessage = context.getString(R.string.code_block_copied),
            )
            contextTarget = null
        },
        onSelectText = { target ->
            if (ownsRoom()) selectTextContent = target.text
            contextTarget = null
        },
        onDismiss = { contextTarget = null },
        isPinned = inGroup && contextTarget?.let { t -> state.pinnedMessages.any { it.sourceMessageId == t.messageId } } == true,
        onTogglePin = if (inGroup) {
            { target ->
                if (ownsRoom()) controller.togglePinMessage(target)
                contextTarget = null
            }
        } else null,
        onDelete = { target ->
            if (ownsRoom()) {
                if (focusedReplyTarget?.replyRef?.messageId == target.messageId) clearReplyState()
                controller.deleteMessage(state.activeThreadId, target.messageId)
            }
            contextTarget = null
        },
        onSelectReaction = { target, emoji, startWindowOffset, chargeLevel ->
            if (ownsRoom() && activeRoomVisible && contextTarget?.messageId == target.messageId) {
                val existingItem = controller.timelineMessagesFlow.value
                    .messagesFor(state.activeThreadId)
                    ?.firstOrNull { it.id == target.messageId }
                val existingReactions = when (existingItem) {
                    is TeamDotThreadItem.UserBubble -> existingItem.reactions
                    is TeamDotThreadItem.DotBubble -> existingItem.reactions
                    else -> emptyList()
                }
                val isRemoving = existingReactions.any { it.emoji == emoji && it.mine }
                // Persist the user's choice at selection, not when an
                // animation eventually lands or the room is still visible.
                if (controller.toggleMessageReaction(state.activeThreadId, target.messageId, emoji) && !isRemoving) {
                    reactionCoordinator.launchFlight(
                        messageId = target.messageId,
                        emoji = emoji,
                        startWindowOffset = startWindowOffset,
                        fallbackEndWindowOffset = target.anchor ?: startWindowOffset,
                        chargeLevel = chargeLevel,
                        density = density,
                        reducedMotion = reducedMotion,
                        isNewBadge = existingReactions.isEmpty(),
                    )
                }
            }
            contextTarget = null
        },
    )

    receiptSheetMessageId?.let { targetMsgId ->
        TeamDotReadReceiptSheetHost(
            controller = controller,
            messageId = targetMsgId,
            members = members,
            onNudgeMember = controller::nudgeGroupMember,
            onDismiss = { receiptSheetMessageId = null },
        )
    }


    if (showQuickAnnouncementEditor) {
        TeamDotGroupAnnouncementSheet(
            initialText = state.groupAnnouncement,
            onDismiss = { showQuickAnnouncementEditor = false },
            onSave = controller::updateGroupAnnouncement,
        )
    }

    selectTextContent?.let { content ->
        SelectTextSheet(
            content = content,
            onDismiss = { selectTextContent = null },
        )
    }

    if (showAttachPicker) {
        AttachmentSelectorBottomSheet(
            onPickImage = {
                runCatching {
                    photoPickerLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                    )
                }
            },
            onTakePhoto = onTakePhotoClick,
            onPickFile = {
                runCatching { filePickerLauncher.launch(arrayOf("*/*")) }
            },
            onPickFromFiles = {},
            customActions = if (focusedReplyTarget != null) emptyList() else buildList {
                if (isWorkMode) {
                    add(
                        Triple(
                            stringResource(R.string.team_dot_view_browser),
                            com.agclio.ui.designsystem.DsRoundedIcons.Globe,
                            browser.open,
                        ),
                    )
                }
                add(
                    Triple(
                        stringResource(R.string.team_dot_quick_switch_model),
                        com.agclio.ui.designsystem.DsRoundedIcons.Model,
                        {
                            hubReturnPage = TeamDotScreenPage.CHAT
                            hubInitialPage = DotHubPage.MODEL_PROVIDERS
                            activePage = TeamDotScreenPage.HUB
                        },
                    ),
                )
                add(
                    Triple(
                        stringResource(R.string.team_dot_memory_title),
                        com.agclio.ui.designsystem.DsRoundedIcons.Memory,
                        {
                            hubReturnPage = TeamDotScreenPage.CHAT
                            hubInitialPage = DotHubPage.MEMORY
                            activePage = TeamDotScreenPage.HUB
                        },
                    ),
                )
                add(
                    Triple(
                        stringResource(R.string.team_dot_quick_switch_room),
                        com.agclio.ui.designsystem.DsRoundedIcons.Hub,
                        { openRoomSwitcher(TeamDotRoomSwitcherSource.COMPOSER) },
                    ),
                )
            },
            onDismiss = { showAttachPicker = false },
            showCamera = true,
            showWorkspace = false,
            anchor = if (focusedReplyTarget != null) focusedAttachmentAnchorState.value else attachmentAnchorState.value,
            trigger = if (focusedReplyTarget != null) focusedAttachmentMenuTrigger else attachmentMenuTrigger,
        )
    }

    previewImage?.let { (imageUrl, title) ->
        FullScreenImageDialog(
            imageUrl = imageUrl,
            title = title,
            onDismiss = { previewImage = null },
        )
    }


    if (showDotBuiltInPromptSheet) {
        TeamDotBuiltInPromptSheet(
            state = state,
            onSave = controller::setDotBuiltInTemplate,
            onDismiss = { showDotBuiltInPromptSheet = false },
        )
    }

    if (showRoomSwitcher && roomSwitcherSource == TeamDotRoomSwitcherSource.SHEET) {
        TeamDotRoomSwitcherSheet(
            rooms = state.rooms,
            activeRoomId = state.activeThreadId,
            onDismiss = ::roomSwitcherClosed,
            onSelectRoom = controller::switchToRoom,
            onCreateRoom = { preset, mode, work ->
                controller.createAndEnterRoom(preset, mode, customWorkProfile = work)
            },
        )
    }

    com.agclio.ui.components.OwnedAgentBrowserTakeoverHost(
        visible = isBrowserSurfaceVisible,
        ownerMatches = browser.owns,
        requestedOwner = browser.requestedOwner,
        onRequestShown = browser.consumeRequestedOwner,
    )
    }
}
