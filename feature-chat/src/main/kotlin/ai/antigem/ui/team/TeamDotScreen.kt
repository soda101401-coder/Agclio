package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.theme.pressScaleFeedback
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.components.SelectTextSheet
import ai.antigem.data.files.FileOpener
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.ui.components.FullScreenImageDialog
import ai.antigem.theme.rememberDsPopupTriggerState
import ai.antigem.ui.chat.HudPull
import ai.antigem.ui.components.AttachmentSelectorBottomSheet
import ai.antigem.ui.designsystem.dsReportButtonAnchor
import androidx.compose.ui.unit.IntRect
import ai.antigem.ui.components.buildAgclioImageRequest
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.dsGroupedCardColor
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ai.antigem.ui.components.copyPlainTextToClipboard
import android.os.Build
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsTypingDotsIndicator
import ai.antigem.ui.designsystem.dsSheetHeightCap
import ai.antigem.ui.settings.AgentMemoryScreen
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsPageFrame
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRollingText
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSolidFloatingSurface
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsWorkspaceTopBar
import ai.antigem.ui.designsystem.LocalPageFooterHeight
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import ai.antigem.ui.designsystem.dsAgentStatusEnter
import ai.antigem.ui.designsystem.dsElevatedFloatingSurfaceColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsMessageSendEnter
import ai.antigem.ui.designsystem.dsObjectItemMotion
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import ai.antigem.domain.model.AgentKind
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle


internal fun isMentionedInDraft(draft: String, handle: String): Boolean {
    if (draft.isBlank() || handle.isBlank()) return false
    val pattern = Regex("""(?:^|\s)@${Regex.escape(handle)}(?:\s|$)""", RegexOption.IGNORE_CASE)
    return pattern.containsMatchIn(draft)
}


/**
 * Pure Dots-style dual-sided IM screen.
 * Clean 3-point floating header (Back | Center Avatar + Name pill | Call) +
 * pure right/left chat bubbles + clean floating pill composer.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun TeamDotConversation(
    controller: TeamDotController,
    onBackToChat: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val state by controller.chromeStateFlow.collectAsStateWithLifecycle()
    TeamDotScheduleConfirmation(controller, state.activeThreadId)
    var draft by rememberSaveable(state.activeThreadId) { mutableStateOf("") }
    var replyTarget by remember(state.activeThreadId) { mutableStateOf<TeamDotReplyRef?>(null) }
    var replyFromSwipe by remember(state.activeThreadId) { mutableStateOf(false) }
    fun selectReply(target: TeamDotMessageMenuTarget, fromSwipe: Boolean = false) {
        replyFromSwipe = fromSwipe
        replyTarget = TeamDotReplyRef(
            messageId = target.messageId,
            senderName = target.senderName,
            snippet = buildReplySnippet(target.text),
            groupMemberId = target.groupMemberId,
            senderAgent = target.senderAgent,
        )
    }
    var contextTarget by remember { mutableStateOf<TeamDotMessageMenuTarget?>(null) }
    var selectTextContent by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val inGroup = state.mode == TeamDotMode.GROUP_CHAT
    val selfSenderLabel = if (inGroup) {
        state.ownerNickname.ifBlank { stringResource(R.string.team_dot_you) }
    } else {
        stringResource(R.string.team_dot_you)
    }
    val memberOptions = remember(state.groupModelOptions) {
        state.groupModelOptions.mapTo(hashSetOf()) { it.groupMemberId }
    }
    val members = remember(state.groupMembers, memberOptions) {
        state.groupMembers.filter { it.baseModelKey in memberOptions }
    }
    val membersById = remember(members) { members.associateBy { it.memberId } }
    val sendEnabled = if (inGroup) members.size >= 2 else !state.isSending
    val startVoiceCall = onStartVoiceCall.takeUnless { inGroup }
    var showHubSheet by rememberSaveable { mutableStateOf(false) }
    var showGroupInfoSheet by rememberSaveable { mutableStateOf(false) }
    var receiptSheetMessageId by remember { mutableStateOf<String?>(null) }
    var showQuickAnnouncementEditor by rememberSaveable { mutableStateOf(false) }
    var hubInitialPage by remember { mutableStateOf(DotHubPage.PROFILE) }
    var showDotMemorySheet by rememberSaveable { mutableStateOf(false) }
    var showDotBuiltInPromptSheet by rememberSaveable { mutableStateOf(false) }
    var showAttachPicker by remember { mutableStateOf(false) }
    var attachmentAnchor by remember { mutableStateOf<IntRect?>(null) }
    val attachmentMenuTrigger = rememberDsPopupTriggerState()
    val dotHudPull = remember { HudPull() }
    var previewImage by remember { mutableStateOf<Pair<String, String>?>(null) }
    var pendingSaveFile by remember { mutableStateOf<TeamDotOutputFile?>(null) }
    var tempCameraUri by remember { mutableStateOf<Uri?>(null) }
    val listState = rememberLazyListState()
    val uiScope = rememberCoroutineScope()
    val runtimeHomePath = remember(context) {
        runCatching { RuntimeEnvironments.current(context).homePath }.getOrNull()
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 5),
    ) { uris ->
        if (uris.isNotEmpty()) controller.addAttachmentsFromUris(uris)
    }

    val cameraPhotoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { success ->
        val uri = tempCameraUri
        tempCameraUri = null
        if (success && uri != null) {
            controller.addAttachmentsFromUris(listOf(uri))
        }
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
        if (uris.isNotEmpty()) controller.addAttachmentsFromUris(uris)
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
        controller.timelineMessagesFlow.value.mapTo(hashSetOf()) { item ->
            (item as? TeamDotThreadItem.DotBubble)?.stableKey ?: item.id
        }
    }

    val blurModifier = if (contextTarget != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Modifier.blur(12.dp)
    } else {
        Modifier
    }

    Box(modifier = modifier.fillMaxSize()) {
    DsPageFrame(
        modifier = Modifier.fillMaxSize().then(blurModifier),
        overlayHeader = true,
        header = {
            Column(modifier = Modifier.fillMaxWidth()) {
                TeamDotTopHeader(
                    state = state,
                    members = members,
                    onBackToChat = onBackToChat,
                    onOpenHub = {
                        if (inGroup) {
                            showGroupInfoSheet = true
                        } else {
                            hubInitialPage = DotHubPage.PROFILE
                            showHubSheet = true
                        }
                    },
                    onStopReply = if (inGroup) controller::pauseGroupChat else controller::stopCoordinatorReply,
                    onStartVoiceCall = startVoiceCall,
                    onSwitchMode = controller::setMode,
                    onLongPressCapsule = {
                        if (inGroup) {
                            showGroupInfoSheet = true
                        } else {
                            hubInitialPage = DotHubPage.MODEL_PROVIDERS
                            showHubSheet = true
                        }
                    },
                    hudPull = dotHudPull,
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
                if (inGroup) {
                    TeamDotGroupReadingStripHost(
                        controller = controller,
                        members = members,
                    )
                    TeamDotGroupNativeRequests(controller, state.activeThreadId)
                }
                TeamDotComposerFooter(
                draft = draft,
                onDraftChange = { draft = it },
                replyTo = replyTarget,
                replyFromSwipe = replyFromSwipe,
                onClearReply = {
                    replyTarget = null
                    replyFromSwipe = false
                },
                sendEnabled = sendEnabled,
                inGroup = inGroup,
                members = members,
                pendingAttachments = state.pendingAttachments,
                onOpenHub = {
                    hubInitialPage = DotHubPage.SETTINGS
                    showHubSheet = true
                },
                isAttachmentMenuOpen = showAttachPicker,
                attachmentMenuTrigger = attachmentMenuTrigger,
                onAttachmentAnchorChanged = { attachmentAnchor = it },
                onPickAttachment = { showAttachPicker = !showAttachPicker },
                onRemovePendingAttachment = controller::removePendingAttachment,
                onSend = {
                    val toSend = draft.trim()
                    val hasReadyAtt = state.pendingAttachments.any { !it.isUploading }
                    val anyUploading = state.pendingAttachments.any { it.isUploading }
                    if (sendEnabled && !anyUploading && (toSend.isNotEmpty() || hasReadyAtt)) {
                        val activeReply = replyTarget
                        draft = ""
                        replyTarget = null
                        replyFromSwipe = false
                        controller.sendMessage(toSend, replyTo = activeReply)
                    }
                },
                onStartVoiceCall = startVoiceCall,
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
            members = members,
            membersById = membersById,
            animatedIds = animatedIds,
            listState = listState,
            replyFromSwipe = replyFromSwipe,
            headerHeight = headerHeight,
            footerHeight = footerHeight,
            runtimeHomePath = runtimeHomePath,
            onOpenGroupInfo = { showGroupInfoSheet = true },
            onSelectReply = { target, fromSwipe -> selectReply(target, fromSwipe = fromSwipe) },
            onOpenContext = { contextTarget = it },
            onOpenReceiptSheet = { receiptSheetMessageId = it },
            onOpenAttachment = openUserAttachment,
            onOpenOutputFile = openOutputFile,
            onSaveOutputFile = saveOutputFile,
            onShareOutputFile = shareOutputFile,
        )
    }

        TeamDotPullDownHudHost(
            pull = dotHudPull,
            chromeState = state,
            controller = controller,
            members = members,
            onSwitchMode = controller::setMode,
            onOpenSettings = {
                if (inGroup) {
                    showGroupInfoSheet = true
                } else {
                    hubInitialPage = DotHubPage.PROFILE
                    showHubSheet = true
                }
            },
            onNudgeMember = if (inGroup) controller::nudgeGroupMember else null,
        )
    }

    contextTarget?.let { target ->
        TeamDotMessageContextOverlay(
            target = target,
            onReply = {
                selectReply(target)
                contextTarget = null
            },
            onCopy = {
                copyPlainTextToClipboard(context, target.text, label = "Dot")
                AppToastHelper.showToast(context.getString(R.string.code_block_copied), ChatToastType.SUCCESS)
                contextTarget = null
            },
            onSelectText = {
                selectTextContent = target.text
                contextTarget = null
            },
            onDismiss = { contextTarget = null },
            isPinned = inGroup && state.pinnedMessages.any { it.sourceMessageId == target.messageId },
            onTogglePin = if (inGroup) {
                {
                    controller.togglePinMessage(target)
                    contextTarget = null
                }
            } else null,
        )
    }

    receiptSheetMessageId?.let { targetMsgId ->
        TeamDotReadReceiptSheetHost(
            controller = controller,
            messageId = targetMsgId,
            members = members,
            onNudgeMember = controller::nudgeGroupMember,
            onDismiss = { receiptSheetMessageId = null },
        )
    }

    if (showGroupInfoSheet) {
        TeamDotGroupInfoSheet(
            state = state,
            onDismiss = { showGroupInfoSheet = false },
            onSetMode = { nextMode ->
                controller.setMode(nextMode)
                if (nextMode != TeamDotMode.GROUP_CHAT) showGroupInfoSheet = false
            },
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
            onSetMaxRelayRounds = controller::setMaxRelayRounds,
            onOpenDotSettings = {
                showGroupInfoSheet = false
                hubInitialPage = DotHubPage.SETTINGS
                showHubSheet = true
            },
            onClearHistory = controller::clearCurrentHistory,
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
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }
            },
            onTakePhoto = onTakePhotoClick,
            onPickFile = {
                runCatching { filePickerLauncher.launch(arrayOf("*/*")) }
            },
            onPickFromFiles = {},
            onDismiss = { showAttachPicker = false },
            showCamera = true,
            showWorkspace = false,
            anchor = attachmentAnchor,
            trigger = attachmentMenuTrigger,
        )
    }

    previewImage?.let { (imageUrl, title) ->
        FullScreenImageDialog(
            imageUrl = imageUrl,
            title = title,
            onDismiss = { previewImage = null },
        )
    }

    if (showHubSheet) {
        TeamDotHubSheet(
            state = state,
            initialPage = hubInitialPage,
            onTogglePinnedModel = controller::togglePinnedModel,
            onSetMode = controller::setMode,
            onToggleGroupMember = controller::toggleGroupMember,
            onSetRoutingPolicy = controller::setGroupRoutingPolicy,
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
            onUpdateCustomInstructions = controller::setDotCustomInstructions,
            onOpenDotMemory = {
                showDotMemorySheet = true
            },
            onStartNewTopic = controller::startNewTopic,
            onCancelNode = controller::cancelNode,
            onDismissNode = controller::dismissNode,
            onResolveApproval = controller::resolveApproval,
            onHoldMailbox = controller::holdRootMailbox,
            onResumeMailbox = controller::resumeRootMailbox,
            onFlushWakeups = controller::flushPendingWakeups,
            onResetRoot = controller::resetRootState,
            onDismiss = { showHubSheet = false },
        )
    }

    if (showDotMemorySheet) {
        DsBottomSheet(
            onDismiss = { showDotMemorySheet = false },
            skipPartiallyExpanded = true,
        ) {
            DsSheetHeader(
                title = stringResource(R.string.team_dot_memory_title),
                subtitle = stringResource(R.string.team_dot_memory_sheet_subtitle),
                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .dsSheetHeightCap(0.84f),
            ) {
                AgentMemoryScreen(namespace = MemoryBridgeClient.DOT_NAMESPACE)
            }
        }
    }

    if (showDotBuiltInPromptSheet) {
        TeamDotBuiltInPromptSheet(
            state = state,
            onSave = controller::setDotBuiltInTemplate,
            onDismiss = { showDotBuiltInPromptSheet = false },
        )
    }
}

private fun isSameBubbleSender(prev: TeamDotThreadItem?, curr: TeamDotThreadItem): Boolean = when {
    prev is TeamDotThreadItem.UserBubble && curr is TeamDotThreadItem.UserBubble -> true
    prev is TeamDotThreadItem.DotBubble && curr is TeamDotThreadItem.DotBubble ->
        !prev.isCallSummary && !curr.isCallSummary &&
            prev.groupMemberId == curr.groupMemberId &&
            prev.senderName == curr.senderName
    else -> false
}

@Composable
private fun TeamDotImeBottomFollower(
    listState: LazyListState,
    shouldFollow: () -> Boolean,
) {
    val density = LocalDensity.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    LaunchedEffect(imeBottomPx) {
        val total = listState.layoutInfo.totalItemsCount
        if (imeBottomPx > 0 && total > 0 && shouldFollow()) {
            listState.scrollToItem(total - 1, scrollOffset = Int.MAX_VALUE / 2)
        }
    }
}

@Composable
private fun TeamDotGroupReadingStripHost(
    controller: TeamDotController,
    members: List<GroupMemberConfig>,
) {
    val presence by controller.groupPresenceFlow.collectAsStateWithLifecycle()
    if (presence.readingMemberIds.isNotEmpty()) {
        val readingMembers = remember(members, presence.readingMemberIds) {
            members.filter { it.memberId in presence.readingMemberIds }
        }
        TeamDotGroupReadingStrip(readingMembers = readingMembers)
    }
}

@Composable
private fun TeamDotReadReceiptPillHost(
    controller: TeamDotController,
    messageId: String,
    members: List<GroupMemberConfig>,
    onClick: () -> Unit,
) {
    val presence by controller.groupPresenceFlow.collectAsStateWithLifecycle()
    val msgReceipts = presence.receipts[messageId].orEmpty()
    if (msgReceipts.isNotEmpty()) {
        TeamDotUserReadReceiptPill(
            members = members,
            receipts = msgReceipts,
            onClick = onClick,
        )
    }
}

@Composable
private fun TeamDotReadReceiptSheetHost(
    controller: TeamDotController,
    messageId: String,
    members: List<GroupMemberConfig>,
    onNudgeMember: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val presence by controller.groupPresenceFlow.collectAsStateWithLifecycle()
    val msgReceipts = presence.receipts[messageId].orEmpty()
    TeamDotReadReceiptSheet(
        members = members,
        receipts = msgReceipts,
        onNudgeMember = onNudgeMember,
        onDismiss = onDismiss,
    )
}

@Composable
private fun TeamDotPullDownHudHost(
    pull: HudPull,
    chromeState: TeamDotUiState,
    controller: TeamDotController,
    members: List<GroupMemberConfig>,
    onSwitchMode: (TeamDotMode) -> Unit,
    onOpenSettings: () -> Unit,
    onNudgeMember: ((String) -> Unit)? = null,
) {
    if (!pull.mounted) {
        TeamDotPullDownHudOverlay(
            pull = pull,
            state = chromeState,
            members = members,
            onSwitchMode = onSwitchMode,
            onOpenSettings = onOpenSettings,
            onNudgeMember = onNudgeMember,
        )
        return
    }
    val presence by controller.groupPresenceFlow.collectAsStateWithLifecycle()
    val hudState = remember(chromeState, presence) {
        chromeState.copy(
            groupReadingMemberIds = presence.readingMemberIds,
            groupReceipts = presence.receipts,
        )
    }
    TeamDotPullDownHudOverlay(
        pull = pull,
        state = hudState,
        members = members,
        onSwitchMode = onSwitchMode,
        onOpenSettings = onOpenSettings,
        onNudgeMember = onNudgeMember,
    )
}

@Composable
private fun TeamDotTimelineHost(
    controller: TeamDotController,
    activeThreadId: String,
    inGroup: Boolean,
    selfSenderLabel: String,
    coordinatorDisplayName: String,
    coordinatorAgent: AgentKind,
    bubbleStyle: DotBubbleStyle,
    members: List<GroupMemberConfig>,
    membersById: Map<String, GroupMemberConfig>,
    animatedIds: MutableSet<String>,
    listState: LazyListState,
    replyFromSwipe: Boolean,
    headerHeight: Dp,
    footerHeight: Dp,
    runtimeHomePath: String?,
    onOpenGroupInfo: () -> Unit,
    onSelectReply: (TeamDotMessageMenuTarget, Boolean) -> Unit,
    onOpenContext: (TeamDotMessageMenuTarget) -> Unit,
    onOpenReceiptSheet: (String) -> Unit,
    onOpenAttachment: (TeamDotAttachment) -> Unit,
    onOpenOutputFile: (TeamDotOutputFile) -> Unit,
    onSaveOutputFile: (TeamDotOutputFile) -> Unit,
    onShareOutputFile: (TeamDotOutputFile) -> Unit,
) {
    val timeline by controller.timelineMessagesFlow.collectAsStateWithLifecycle()
    val visibleItemCount = timeline.size
    var isUserDragging by remember { mutableStateOf(false) }
    var shouldAutoScroll by remember(activeThreadId) { mutableStateOf(true) }
    val isAtBottom by remember {
        derivedStateOf { !listState.canScrollForward }
    }

    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    isUserDragging = true
                    shouldAutoScroll = false
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    isUserDragging = false
                    shouldAutoScroll = !listState.canScrollForward
                }
            }
        }
    }

    LaunchedEffect(isAtBottom, isUserDragging) {
        if (!isUserDragging && isAtBottom) {
            shouldAutoScroll = true
        }
    }

    // Always jump to bottom when switching threads.
    LaunchedEffect(activeThreadId) {
        shouldAutoScroll = true
        if (visibleItemCount > 0) {
            listState.scrollToItem(visibleItemCount - 1)
        }
    }

    // Follow newly arriving bubbles or typing indicator only when anchored and user is not scrolling.
    LaunchedEffect(visibleItemCount) {
        if (visibleItemCount > 0 && shouldAutoScroll && !isUserDragging && !listState.isScrollInProgress) {
            listState.animateScrollToItem(visibleItemCount - 1)
        }
    }

    // Follow IME opening when anchored and user is not dragging.
    TeamDotImeBottomFollower(
        listState = listState,
        shouldFollow = { shouldAutoScroll && !isUserDragging },
    )

    // Follow growing streaming replies while anchored and user is not scrolling.
    val lastStreamingLength = (timeline.lastOrNull() as? TeamDotThreadItem.DotBubble)
        ?.takeIf { it.groupStatus == GroupBubbleStatus.STREAMING }
        ?.text
        ?.length
        ?: 0
    LaunchedEffect(activeThreadId, visibleItemCount, lastStreamingLength) {
        if (lastStreamingLength > 0 && timeline.isNotEmpty() && shouldAutoScroll && !isUserDragging && !listState.isScrollInProgress) {
            listState.scrollToItem(timeline.lastIndex, scrollOffset = Int.MAX_VALUE / 2)
        }
    }

    if (timeline.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = headerHeight + AgclioDesign.spacing.lg,
                    bottom = footerHeight + AgclioDesign.spacing.lg,
                    start = AgclioDesign.spacing.screenHorizontal,
                    end = AgclioDesign.spacing.screenHorizontal,
                ),
            contentAlignment = Alignment.Center,
        ) {
            DsEmptyState(
                icon = DsRoundedIcons.Chat,
                title = stringResource(R.string.team_dot_empty_title),
                subtitle = stringResource(if (inGroup) R.string.team_dot_group_members_hint else R.string.team_dot_empty_subtitle),
                actionLabel = if (inGroup && members.size < 2) {
                    stringResource(R.string.team_dot_group_members_section)
                } else null,
                onAction = if (inGroup && members.size < 2) {
                    onOpenGroupInfo
                } else null,
            )
        }
    } else {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize()
                .teamDotReplyBackdrop(active = replyFromSwipe),
            contentPadding = PaddingValues(
                top = headerHeight + AgclioDesign.spacing.md,
                bottom = footerHeight + AgclioDesign.spacing.md,
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
            ),
        ) {
            itemsIndexed(
                items = timeline,
                key = { _, it -> (it as? TeamDotThreadItem.DotBubble)?.stableKey ?: it.id },
            ) { index, item ->
                val prev = timeline.getOrNull(index - 1)
                val sameSenderAsPrev = isSameBubbleSender(prev, item)
                val topGap = when {
                    index == 0 -> 0.dp
                    sameSenderAsPrev -> 3.dp
                    else -> 10.dp
                }
                val stableKey = (item as? TeamDotThreadItem.DotBubble)?.stableKey ?: item.id
                val shouldAnimate = remember(stableKey) { stableKey !in animatedIds }
                val itemModifier = dsObjectItemMotion().padding(top = topGap)
                when (item) {
                    is TeamDotThreadItem.UserBubble -> {
                        fun target(text: String) = TeamDotMessageMenuTarget(
                            messageId = item.id,
                            senderName = selfSenderLabel,
                            text = text,
                            isUser = true,
                        )
                        TeamDotSwipeReply(
                            text = item.text,
                            enabled = true,
                            onReply = { onSelectReply(target(it), true) },
                        ) {
                            Column(modifier = itemModifier) {
                                TeamDotUserBubble(
                                    item = item,
                                    bubbleStyle = bubbleStyle,
                                    animateEnter = shouldAnimate,
                                    onEnterFinished = { animatedIds.add(stableKey) },
                                    onLongPress = { onOpenContext(target(it)) },
                                    onOpenAttachment = onOpenAttachment,
                                )
                                if (inGroup) {
                                    TeamDotReadReceiptPillHost(
                                        controller = controller,
                                        messageId = item.id,
                                        members = members,
                                        onClick = { onOpenReceiptSheet(item.id) },
                                    )
                                }
                            }
                        }
                    }
                    is TeamDotThreadItem.DotBubble -> {
                        fun target(text: String) = TeamDotMessageMenuTarget(
                            messageId = item.id,
                            senderName = item.senderName?.takeIf { it.isNotBlank() } ?: coordinatorDisplayName,
                            text = text,
                            isUser = false,
                            groupMemberId = item.groupMemberId,
                            senderAgent = item.senderAgent ?: coordinatorAgent,
                        )
                        TeamDotSwipeReply(
                            text = item.text,
                            enabled = !item.failed && item.groupStatus != GroupBubbleStatus.FAILED &&
                                item.groupStatus != GroupBubbleStatus.STREAMING &&
                                item.groupStatus != GroupBubbleStatus.QUEUED &&
                                !remember(item.text) { hasTeamDotHorizontalContent(item.text) },
                            onReply = { onSelectReply(target(it), true) },
                        ) {
                            Column {
                                if (inGroup) TeamDotGroupExecutionSteps(controller, item)
                                TeamDotLeftBubble(
                                    item = item,
                                    bubbleStyle = bubbleStyle,
                                    memberConfig = item.groupMemberId?.let { membersById[it] },
                                    showSenderHeader = inGroup && !sameSenderAsPrev,
                                    animateEnter = shouldAnimate,
                                    onEnterFinished = { animatedIds.add(stableKey) },
                                    onNudgeMember = if (inGroup) controller::nudgeGroupMember else null,
                                    onLongPress = { onOpenContext(target(it)) },
                                    runtimeHomePath = runtimeHomePath,
                                    onOpenOutputFile = onOpenOutputFile,
                                    onSaveOutputFile = onSaveOutputFile,
                                    onShareOutputFile = onShareOutputFile,
                                    modifier = itemModifier,
                                )
                            }
                        }
                    }
                    is TeamDotThreadItem.TopicDivider -> TeamDotTopicDividerRow(
                        modifier = itemModifier,
                    )
                    is TeamDotThreadItem.SystemNotice -> TeamDotSystemNoticeRow(
                        item = item,
                        modifier = itemModifier,
                    )
                }
            }
        }
    }
}
