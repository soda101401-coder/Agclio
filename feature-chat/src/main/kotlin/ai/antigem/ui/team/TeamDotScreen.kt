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
import ai.antigem.theme.dsJellyPopupRebound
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private enum class HeaderActionSlot { STOP, CALL, NONE }
private enum class ComposerActionSlot { SEND, VOICE, NONE }

private val MARKDOWN_SIGNAL_REGEX = Regex("""(?m)(^#{1,6}\s|^[-*+]\s|^\d+\.\s|```|`|(\*\*|__)[^\s])""")

private fun hasMarkdownFormatting(text: String): Boolean =
    text.length >= 4 && MARKDOWN_SIGNAL_REGEX.containsMatchIn(text)

internal fun isMentionedInDraft(draft: String, handle: String): Boolean {
    if (draft.isBlank() || handle.isBlank()) return false
    val pattern = Regex("""(?:^|\s)@${Regex.escape(handle)}(?:\s|$)""", RegexOption.IGNORE_CASE)
    return pattern.containsMatchIn(draft)
}

private fun toggleMentionInDraft(draft: String, handle: String): String {
    val token = "@$handle"
    if (isMentionedInDraft(draft, handle)) {
        val pattern = Regex("""(?:^|\s)@${Regex.escape(handle)}(?=\s|$)""", RegexOption.IGNORE_CASE)
        return pattern.replace(draft, " ").replace(Regex("""\s{2,}"""), " ").trimStart()
    }
    val prefix = draft.trimEnd().let { if (it.isEmpty()) "" else "$it " }
    return "$prefix$token "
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
    val state by controller.uiState.collectAsStateWithLifecycle()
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
    val memberOptions = state.groupModelOptions.mapTo(hashSetOf()) { it.groupMemberId }
    val members = state.groupMembers.filter { it.baseModelKey in memberOptions }
    val membersById = remember(members) { members.associateBy { it.memberId } }
    val sendEnabled = if (inGroup) members.size >= 2 else !state.isSending
    val startVoiceCall = onStartVoiceCall.takeUnless { inGroup }
    var showHubSheet by rememberSaveable { mutableStateOf(false) }
    var showGroupInfoSheet by rememberSaveable { mutableStateOf(false) }
    var showQuickAnnouncementEditor by rememberSaveable { mutableStateOf(false) }
    var hubInitialPage by remember { mutableStateOf(DotHubPage.PROFILE) }
    var showDotMemorySheet by rememberSaveable { mutableStateOf(false) }
    var showDotBuiltInPromptSheet by rememberSaveable { mutableStateOf(false) }
    var showAttachPicker by remember { mutableStateOf(false) }
    var attachmentAnchor by remember { mutableStateOf<IntRect?>(null) }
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
        if (granted) launchCameraCapture()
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
        state.timeline.mapTo(hashSetOf()) { item ->
            (item as? TeamDotThreadItem.DotBubble)?.stableKey ?: item.id
        }
    }

    val visibleItemCount = state.timeline.size
    val density = LocalDensity.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val isNearBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            if (total == 0) true
            else {
                val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                lastVisible >= (total - 2).coerceAtLeast(0)
            }
        }
    }

    // Always jump to bottom when switching threads.
    LaunchedEffect(state.activeThreadId) {
        if (visibleItemCount > 0) {
            listState.scrollToItem(visibleItemCount - 1)
        }
    }

    // Follow newly arriving bubbles or typing indicator only when user is already near bottom.
    LaunchedEffect(visibleItemCount) {
        if (visibleItemCount > 0 && isNearBottom) {
            listState.animateScrollToItem(visibleItemCount - 1)
        }
    }

    // Follow IME opening when user is already near bottom.
    LaunchedEffect(imeBottomPx) {
        if (imeBottomPx > 0 && visibleItemCount > 0 && isNearBottom) {
            listState.scrollToItem(visibleItemCount - 1, scrollOffset = Int.MAX_VALUE / 2)
        }
    }

    // Follow growing streaming replies while the user is already near the bottom.
    val lastStreamingLength = (state.timeline.lastOrNull() as? TeamDotThreadItem.DotBubble)
        ?.takeIf { it.groupStatus == GroupBubbleStatus.STREAMING }
        ?.text
        ?.length
        ?: 0
    LaunchedEffect(state.activeThreadId, state.timeline.size, lastStreamingLength) {
        if (lastStreamingLength > 0 && state.timeline.isNotEmpty() && isNearBottom) {
            listState.scrollToItem(state.timeline.lastIndex, scrollOffset = Int.MAX_VALUE / 2)
        }
    }

    val blurModifier = if (contextTarget != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Modifier.blur(12.dp)
    } else {
        Modifier
    }

    DsPageFrame(
        modifier = modifier.fillMaxSize().then(blurModifier),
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
        },
    ) {
        val headerHeight = LocalPageHeaderHeight.current
        val footerHeight = LocalPageFooterHeight.current
        if (state.timeline.isEmpty()) {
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
                        { showGroupInfoSheet = true }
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
                    items = state.timeline,
                    key = { _, it -> (it as? TeamDotThreadItem.DotBubble)?.stableKey ?: it.id },
                ) { index, item ->
                    val prev = state.timeline.getOrNull(index - 1)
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
                                onReply = { selectReply(target(it), fromSwipe = true) },
                            ) {
                                TeamDotUserBubble(
                                    item = item,
                                    animateEnter = shouldAnimate,
                                    onEnterFinished = { animatedIds.add(stableKey) },
                                    onLongPress = { contextTarget = target(it) },
                                    onOpenAttachment = openUserAttachment,
                                    modifier = itemModifier,
                                )
                            }
                        }
                        is TeamDotThreadItem.DotBubble -> {
                            fun target(text: String) = TeamDotMessageMenuTarget(
                                messageId = item.id,
                                senderName = item.senderName?.takeIf { it.isNotBlank() } ?: state.coordinatorDisplayName,
                                text = text,
                                isUser = false,
                                groupMemberId = item.groupMemberId,
                                senderAgent = item.senderAgent ?: state.coordinatorAgent,
                            )
                            TeamDotSwipeReply(
                                text = item.text,
                                enabled = !item.failed && item.groupStatus != GroupBubbleStatus.FAILED &&
                                    item.groupStatus != GroupBubbleStatus.STREAMING &&
                                    item.groupStatus != GroupBubbleStatus.QUEUED &&
                                    !remember(item.text) { hasTeamDotHorizontalContent(item.text) },
                                onReply = { selectReply(target(it), fromSwipe = true) },
                            ) {
                                TeamDotLeftBubble(
                                    item = item,
                                    memberConfig = item.groupMemberId?.let { membersById[it] },
                                    showSenderHeader = inGroup && !sameSenderAsPrev,
                                    animateEnter = shouldAnimate,
                                    onEnterFinished = { animatedIds.add(stableKey) },
                                    onNudgeMember = if (inGroup) controller::nudgeGroupMember else null,
                                    onLongPress = { contextTarget = target(it) },
                                    runtimeHomePath = runtimeHomePath,
                                    onOpenOutputFile = openOutputFile,
                                    onSaveOutputFile = saveOutputFile,
                                    onShareOutputFile = shareOutputFile,
                                    modifier = itemModifier,
                                )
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
                showHubSheet = false
                showDotBuiltInPromptSheet = true
            },
            onSelectChatStyle = controller::setDotChatStyle,
            onUpdateCustomInstructions = controller::setDotCustomInstructions,
            onOpenDotMemory = {
                showHubSheet = false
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
private fun TeamDotTopHeader(
    state: TeamDotUiState,
    members: List<GroupMemberConfig>,
    onBackToChat: () -> Unit,
    onOpenHub: () -> Unit,
    onStopReply: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
) {
    val isDark = isAppInDarkTheme()
    val controlBg = dsElevatedFloatingSurfaceColor()
    val controlBorder = BorderStroke(
        AgclioDesign.borders.hairline,
        MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.09f else 0.055f),
    )
    val pillInteraction = remember { MutableInteractionSource() }
    val actionSlot = when {
        state.mode == TeamDotMode.GROUP_CHAT && state.groupRunning -> HeaderActionSlot.STOP
        state.mode == TeamDotMode.COORDINATOR && (state.coordinatorTyping || state.coordinatorRunning) -> HeaderActionSlot.STOP
        onStartVoiceCall != null -> HeaderActionSlot.CALL
        else -> HeaderActionSlot.NONE
    }

    DsWorkspaceTopBar(
        title = {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .pressScaleFeedback(pillInteraction)
                        .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                        .background(controlBg)
                        .border(controlBorder, RoundedCornerShape(AgclioDesign.radii.pill))
                        .clickable(
                            interactionSource = pillInteraction,
                            indication = null,
                            onClick = onOpenHub,
                        )
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.mode == TeamDotMode.COORDINATOR) {
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            AgentBrandLogo(
                                agent = state.coordinatorAgent,
                                size = 18.dp,
                            )
                        }
                    } else if (state.groupAvatarEmoji.isNotBlank()) {
                        TeamDotAvatarBadge(
                            avatarText = state.groupAvatarEmoji,
                            agentKind = null,
                            size = 22.dp,
                        )
                    } else if (members.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy((-6).dp),
                        ) {
                            members.take(3).forEach { member ->
                                TeamDotAvatarBadge(
                                    avatarText = member.avatarEmoji,
                                    agentKind = member.agentKind,
                                    size = 20.dp,
                                )
                            }
                        }
                    }
                    val groupHeaderLabel = if (state.groupName.isNotBlank()) {
                        "${state.groupName} · ${members.size + 1}"
                    } else {
                        stringResource(R.string.team_dot_group_title_count, members.size + 1)
                    }
                    DsRollingText(
                        text = if (state.mode == TeamDotMode.GROUP_CHAT) {
                            groupHeaderLabel
                        } else "Dot",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        navigationIcon = {
            DsCircleIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.team_dot_back_cd),
                onClick = onBackToChat,
                containerColor = controlBg,
                border = controlBorder,
                separatedSurface = true,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(start = AgclioDesign.spacing.sm),
            )
        },
        expandedHeight = 62.dp,
        containerColor = Color.Transparent, // ui-native: transparent floating IM header
        actions = {
            DsMorphingContent(
                targetState = actionSlot,
                contentAlignment = Alignment.Center,
                modifier = Modifier.padding(end = AgclioDesign.spacing.md),
                label = "team_dot_header_action",
            ) { slot ->
                when (slot) {
                    HeaderActionSlot.STOP -> DsCircleIconButton(
                        icon = DsRoundedIcons.Stop,
                        contentDescription = stringResource(
                            if (state.mode == TeamDotMode.GROUP_CHAT) R.string.team_dot_group_pause_cd
                            else R.string.team_dot_stop_reply_cd,
                        ),
                        onClick = onStopReply,
                        containerColor = controlBg,
                        border = controlBorder,
                        separatedSurface = true,
                    )
                    HeaderActionSlot.CALL -> if (onStartVoiceCall != null) {
                        DsCircleIconButton(
                            icon = DsRoundedIcons.Headset,
                            contentDescription = stringResource(R.string.team_dot_call_cd),
                            onClick = onStartVoiceCall,
                            containerColor = controlBg,
                            border = controlBorder,
                            separatedSurface = true,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    HeaderActionSlot.NONE -> Spacer(Modifier.size(1.dp))
                }
            }
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamDotUserBubble(
    item: TeamDotThreadItem.UserBubble,
    animateEnter: Boolean,
    onEnterFinished: () -> Unit,
    onLongPress: (String) -> Unit,
    onOpenAttachment: (TeamDotAttachment) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = isAppInDarkTheme()
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp)
    val borderMod = if (isDark) {
        Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f), shape)
    } else {
        Modifier
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .dsMessageSendEnter(
                animate = animateEnter,
                onFinished = onEnterFinished,
            ),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        if (item.attachments.isNotEmpty()) {
            TeamDotUserAttachmentStrip(
                attachments = item.attachments,
                onOpenAttachment = onOpenAttachment,
            )
        }
        if (item.text.isNotBlank() || item.fromVoice) {
            Box(
                modifier = Modifier
                    .widthIn(max = 310.dp)
                    .clip(shape)
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .then(borderMod)
                    .combinedClickable(
                        interactionSource = remember(item.id) { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                        onLongClick = {
                            if (item.text.isNotBlank()) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onLongPress(item.text)
                            }
                        },
                    )
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (item.fromVoice) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Headset,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            Text(
                                text = stringResource(R.string.team_dot_voice_tag),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                    Text(
                        text = item.text,
                        style = teamDotMessageTextStyle(),
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }
        item.replyTo?.let { reply ->
            TeamDotReplyLine(reply, Modifier.padding(end = AgclioDesign.spacing.sm))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamDotLeftBubble(
    item: TeamDotThreadItem.DotBubble,
    memberConfig: GroupMemberConfig?,
    showSenderHeader: Boolean,
    animateEnter: Boolean,
    onEnterFinished: () -> Unit,
    onNudgeMember: ((String) -> Unit)?,
    onLongPress: (String) -> Unit,
    runtimeHomePath: String?,
    onOpenOutputFile: (TeamDotOutputFile) -> Unit,
    onSaveOutputFile: (TeamDotOutputFile) -> Unit,
    onShareOutputFile: (TeamDotOutputFile) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = AgclioDesign.reducedMotion
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(20.dp)
    val isLiveStreaming = item.groupStatus == GroupBubbleStatus.STREAMING || item.groupStatus == GroupBubbleStatus.QUEUED
    val isTypingOnly = isLiveStreaming && item.text.isBlank()
    val isFailed = item.failed || item.groupStatus == GroupBubbleStatus.FAILED
    val isPlaceholder = (isLiveStreaming || item.groupStatus == GroupBubbleStatus.ABORTED) && item.text.isBlank()

    val displayText = when {
        isTypingOnly -> ""
        isLiveStreaming -> item.text
        isFailed -> item.errorReason?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.team_dot_group_member_unavailable)
        item.groupStatus == GroupBubbleStatus.ABORTED ->
            item.text.ifBlank { stringResource(R.string.team_dot_group_member_aborted) }
        else -> item.text.ifBlank { stringResource(R.string.team_dot_call_summary_empty) }
    }
    val textColor = when {
        isFailed -> MaterialTheme.colorScheme.error
        isPlaceholder -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onSurface
    }
    val renderMarkdown = !isFailed && !isPlaceholder && hasMarkdownFormatting(displayText)
    val bodyTextStyle = teamDotMessageTextStyle()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .dsAgentStatusEnter(
                animate = animateEnter,
                enterKey = item.stableKey,
                onFinished = onEnterFinished,
            ),
        horizontalAlignment = Alignment.Start,
    ) {
        if (showSenderHeader) {
            TeamDotSenderLine(
                item = item,
                member = memberConfig,
                onNudgeMember = onNudgeMember,
                modifier = Modifier.padding(start = AgclioDesign.spacing.sm, bottom = AgclioDesign.spacing.xxs),
            )
        }
        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = 72.dp, minHeight = 41.dp)
                .widthIn(max = 310.dp)
                .clip(shape)
                .background(dsGroupedCardColor())
                .combinedClickable(
                    interactionSource = remember(item.stableKey) { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                    onLongClick = {
                        if (!isTypingOnly && displayText.isNotBlank()) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onLongPress(displayText)
                        }
                    },
                )
                .animateContentSize(animationSpec = AppMotion.Springs.gentle(reducedMotion))
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            contentAlignment = if (isTypingOnly) {
                Alignment.Center
            } else {
                Alignment.CenterStart
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (item.isCallSummary) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Headset,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = stringResource(R.string.team_dot_call_summary_title) +
                                " · " + stringResource(R.string.team_dot_call_summary_duration, item.callDurationSec),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                DsMorphingContent(
                    targetState = isTypingOnly,
                    contentAlignment = Alignment.CenterStart,
                    label = "team_dot_bubble_body",
                ) { typing ->
                    if (typing) {
                        Box(
                            modifier = Modifier.defaultMinSize(minWidth = 40.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            DsTypingDotsIndicator(
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    } else if (renderMarkdown) {
                        MarkdownContent(content = displayText)
                    } else {
                        Text(
                            text = displayText,
                            style = bodyTextStyle,
                            color = textColor,
                        )
                    }
                }
            }
        }
        item.replyTo?.let { reply ->
            TeamDotReplyLine(reply, Modifier.padding(start = AgclioDesign.spacing.sm, top = AgclioDesign.spacing.xxs))
        }
        val canScanOutputs = !isLiveStreaming && !isFailed && !isTypingOnly && !item.isCallSummary && displayText.isNotBlank()
        var outputFiles by remember(item.stableKey, displayText, canScanOutputs) {
            mutableStateOf<List<TeamDotOutputFile>>(emptyList())
        }
        LaunchedEffect(item.stableKey, displayText, canScanOutputs, runtimeHomePath) {
            outputFiles = if (canScanOutputs) {
                resolveDotOutputFiles(displayText, runtimeHomePath)
            } else {
                emptyList()
            }
        }
        if (outputFiles.isNotEmpty()) {
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
            TeamDotOutputFileStrip(
                files = outputFiles,
                onOpen = onOpenOutputFile,
                onSave = onSaveOutputFile,
                onShare = onShareOutputFile,
            )
        }
    }
}

@Composable
private fun TeamDotTopicDividerRow(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = AgclioDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(AgclioDesign.borders.hairline)
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        )
        Text(
            text = stringResource(R.string.team_dot_topic_divider_label),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(AgclioDesign.borders.hairline)
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        )
    }
}

@Composable
private fun TeamDotComposerFooter(
    draft: String,
    onDraftChange: (String) -> Unit,
    replyTo: TeamDotReplyRef?,
    replyFromSwipe: Boolean,
    onClearReply: () -> Unit,
    sendEnabled: Boolean,
    inGroup: Boolean,
    members: List<GroupMemberConfig>,
    pendingAttachments: List<TeamDotAttachment>,
    onOpenHub: () -> Unit,
    isAttachmentMenuOpen: Boolean,
    onAttachmentAnchorChanged: (IntRect) -> Unit,
    onPickAttachment: () -> Unit,
    onRemovePendingAttachment: (String) -> Unit,
    onSend: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
) {
    val replyFocusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(replyTo, replyFromSwipe) {
        if (replyTo != null && replyFromSwipe) {
            replyFocusRequester.requestFocus()
            keyboard?.show()
        }
    }
    val hasReadyAttachments = pendingAttachments.any { !it.isUploading }
    val anyUploading = pendingAttachments.any { it.isUploading }
    val canSend = (draft.isNotBlank() || hasReadyAttachments) && !anyUploading && sendEnabled
    val actionSlot = when {
        canSend -> ComposerActionSlot.SEND
        onStartVoiceCall != null -> ComposerActionSlot.VOICE
        else -> ComposerActionSlot.NONE
    }
    val mentionQuery = remember(draft, inGroup) {
        if (inGroup) activeMentionQuery(draft) else null
    }
    val showMentionCard = inGroup && members.isNotEmpty() && mentionQuery != null && (
        filterMentionMembers(members, mentionQuery).isNotEmpty() ||
            (members.size >= 2 && (mentionQuery.isEmpty() || "all".contains(mentionQuery.lowercase()) || "所有人".contains(mentionQuery)))
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = AgclioDesign.spacing.screenHorizontal,
                vertical = AgclioDesign.spacing.sm,
            ),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        DsExpandableContent(expanded = inGroup && members.size < 2) {
            DsHintBanner(
                text = stringResource(R.string.team_dot_group_members_hint),
                icon = DsRoundedIcons.Model,
                tone = DsStatusTone.WARNING,
                actionLabel = stringResource(R.string.team_dot_group_members_section),
                onAction = onOpenHub,
            )
        }
        DsExpandableContent(expanded = showMentionCard) {
            TeamDotMentionCard(
                draft = draft,
                query = mentionQuery.orEmpty(),
                members = members,
                onSelectHandle = { handle ->
                    onDraftChange(applyMentionSelection(draft, handle))
                },
            )
        }
        if (replyTo != null && replyFromSwipe) {
            TeamDotReplyPreviewBar(
                replyTo = replyTo,
                onClear = onClearReply,
                modifier = Modifier.dsAgentStatusEnter(animate = true, enterKey = replyTo.messageId),
            )
        } else {
            DsExpandableContent(expanded = replyTo != null) {
                replyTo?.let { TeamDotReplyPreviewBar(replyTo = it, onClear = onClearReply) }
            }
        }
        DsExpandableContent(expanded = pendingAttachments.isNotEmpty()) {
            TeamDotPendingAttachmentStrip(
                attachments = pendingAttachments,
                onRemove = onRemovePendingAttachment,
            )
        }
        DsSolidFloatingSurface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(AgclioDesign.radii.composer),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 50.dp)
                    .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Add,
                    contentDescription = stringResource(R.string.team_dot_attach_cd),
                    onClick = onPickAttachment,
                    modifier = Modifier
                        .dsReportButtonAnchor(onAttachmentAnchorChanged)
                        .dsJellyPopupRebound(expanded = isAttachmentMenuOpen, closeAlreadyLanded = true),
                    size = AgclioDesign.sizes.composerActionButton,
                    iconSize = 18.dp,
                    containerColor = Color.Transparent, // ui-native: clean inline composer icon
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(replyFocusRequester)
                        .padding(vertical = AgclioDesign.spacing.xs),
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() }),
                    decorationBox = { innerTextField ->
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (draft.isEmpty()) {
                                Text(
                                    text = stringResource(
                                        if (inGroup) R.string.team_dot_group_composer_placeholder
                                        else R.string.team_dot_composer_placeholder
                                    ),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                )
                if (inGroup && members.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable { onDraftChange(appendAtTrigger(draft)) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "@",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (showMentionCard) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                DsMorphingContent(
                        targetState = actionSlot,
                        contentAlignment = Alignment.Center,
                        label = "team_dot_composer_action",
                    ) { slot ->
                        when (slot) {
                            ComposerActionSlot.SEND -> DsCircleIconButton(
                                icon = DsRoundedIcons.ArrowUp,
                                contentDescription = stringResource(R.string.team_dot_send_cd),
                                onClick = onSend,
                                size = AgclioDesign.sizes.composerActionButton,
                                iconSize = 18.dp,
                                containerColor = dsHighContrastFill(),
                                contentColor = dsOnHighContrastFill(),
                            )
                            ComposerActionSlot.VOICE -> if (onStartVoiceCall != null) {
                                DsCircleIconButton(
                                    icon = DsRoundedIcons.Mic,
                                    contentDescription = stringResource(R.string.team_dot_call_cd),
                                    onClick = onStartVoiceCall,
                                    size = AgclioDesign.sizes.composerActionButton,
                                    iconSize = 18.dp,
                                    containerColor = Color.Transparent, // ui-native: clean inline composer icon
                                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        ComposerActionSlot.NONE -> Spacer(Modifier.size(1.dp))
                    }
                }
            }
        }
    }
}


@Composable
private fun TeamDotPendingAttachmentStrip(
    attachments: List<TeamDotAttachment>,
    onRemove: (String) -> Unit,
) {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        attachments.forEach { att ->
            val shape = RoundedCornerShape(AgclioDesign.radii.md)
            Row(
                modifier = Modifier
                    .clip(shape)
                    .background(dsGroupedCardColor())
                    .border(
                        AgclioDesign.borders.hairline,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                        shape,
                    )
                    .padding(horizontal = AgclioDesign.spacing.sm, vertical = AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                val imgSource = att.localUri?.takeIf { it.isNotBlank() } ?: att.path
                if (att.isImage && imgSource.isNotBlank()) {
                    AsyncImage(
                        model = buildAgclioImageRequest(context, imgSource),
                        contentDescription = att.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm)),
                    )
                } else {
                    Icon(
                        imageVector = DsRoundedIcons.File,
                        contentDescription = null,
                        modifier = Modifier.size(AgclioDesign.iconSizes.sm),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(modifier = Modifier.widthIn(max = 140.dp)) {
                    Text(
                        text = att.name,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (att.isUploading) {
                        Text(
                            text = stringResource(R.string.team_dot_attach_uploading),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .clickable { onRemove(att.id) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Close,
                        contentDescription = stringResource(R.string.team_dot_attach_remove_cd),
                        modifier = Modifier.size(12.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun TeamDotUserAttachmentStrip(
    attachments: List<TeamDotAttachment>,
    onOpenAttachment: (TeamDotAttachment) -> Unit,
) {
    val context = LocalContext.current
    val images = attachments.filter { it.isImage }
    val files = attachments.filterNot { it.isImage }
    Column(
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        if (images.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .widthIn(max = 310.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                images.forEach { img ->
                    val src = img.localUri?.takeIf { it.isNotBlank() } ?: img.path
                    val imgShape = RoundedCornerShape(AgclioDesign.radii.lg)
                    AsyncImage(
                        model = buildAgclioImageRequest(context, src),
                        contentDescription = img.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .width(if (images.size == 1) 180.dp else 116.dp)
                            .height(120.dp)
                            .clip(imgShape)
                            .border(
                                AgclioDesign.borders.hairline,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                                imgShape,
                            )
                            .clickable { onOpenAttachment(img) },
                    )
                }
            }
        }
        files.forEach { file ->
            val shape = RoundedCornerShape(AgclioDesign.radii.md)
            val sizeLabel = formatDotFileSize(file.size)
            Row(
                modifier = Modifier
                    .widthIn(max = 280.dp)
                    .clip(shape)
                    .background(dsGroupedCardColor())
                    .border(
                        AgclioDesign.borders.hairline,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                        shape,
                    )
                    .clickable { onOpenAttachment(file) }
                    .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.File,
                        contentDescription = null,
                        modifier = Modifier.size(AgclioDesign.iconSizes.sm),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(modifier = Modifier.weight(1f, fill = false)) {
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (sizeLabel.isNotBlank()) {
                        Text(
                            text = sizeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TeamDotOutputFileStrip(
    files: List<TeamDotOutputFile>,
    onOpen: (TeamDotOutputFile) -> Unit,
    onSave: (TeamDotOutputFile) -> Unit,
    onShare: (TeamDotOutputFile) -> Unit,
) {
    val context = LocalContext.current
    val images = files.filter { it.isImage }
    val docs = files.filterNot { it.isImage }

    Column(
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        if (images.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                maxItemsInEachRow = 3,
            ) {
                images.forEach { file ->
                    val imgShape = RoundedCornerShape(AgclioDesign.radii.md)
                    TeamDotOutputFileMenu(file, onOpen, onSave, onShare) { onLongPress ->
                        AsyncImage(
                            model = buildAgclioImageRequest(context, file.path),
                            contentDescription = file.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .width(if (images.size == 1) 180.dp else 108.dp)
                                .height(if (images.size == 1) 124.dp else 96.dp)
                                .clip(imgShape)
                                .border(
                                    AgclioDesign.borders.hairline,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
                                    imgShape,
                                )
                                .combinedClickable(
                                    onClick = { onOpen(file) },
                                    onLongClick = onLongPress,
                                ),
                        )
                    }
                }
            }
        }
        docs.forEach { file ->
            val shape = RoundedCornerShape(AgclioDesign.radii.md)
            val meta = buildList {
                if (file.extension.isNotBlank()) add(file.extension.uppercase())
                formatDotFileSize(file.sizeBytes).takeIf { it.isNotBlank() }?.let(::add)
            }.joinToString(" · ")
            TeamDotOutputFileMenu(file, onOpen, onSave, onShare) { onLongPress ->
                Row(
                    modifier = Modifier
                        .widthIn(max = 264.dp)
                        .clip(shape)
                        .background(dsGroupedCardColor())
                        .border(
                            AgclioDesign.borders.hairline,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                            shape,
                        )
                        .combinedClickable(
                            onClick = { onOpen(file) },
                            onLongClick = onLongPress,
                        )
                        .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.File,
                            contentDescription = null,
                            modifier = Modifier.size(AgclioDesign.iconSizes.sm),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = file.name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (meta.isNotBlank()) {
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
