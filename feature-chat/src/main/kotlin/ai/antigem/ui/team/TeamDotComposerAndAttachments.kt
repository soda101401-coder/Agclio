package ai.antigem.ui.team

import ai.antigem.theme.DsPopupTriggerState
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


private enum class ComposerActionSlot { SEND, VOICE, NONE }

@Composable
internal fun TeamDotComposerFooter(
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
    attachmentMenuTrigger: DsPopupTriggerState,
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
                        .dsJellyPopupRebound(expanded = isAttachmentMenuOpen, trigger = attachmentMenuTrigger),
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
internal fun TeamDotPendingAttachmentStrip(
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
internal fun TeamDotUserAttachmentStrip(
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
internal fun TeamDotOutputFileStrip(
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
