package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AgentBrandLogo
import com.agclio.ui.designsystem.DsFloatingAction
import com.agclio.ui.designsystem.DsFloatingActionPopup
import com.agclio.ui.designsystem.dsFluidPopupTrigger
import com.agclio.ui.designsystem.rememberDsFluidPopupTrigger
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSolidFloatingSurface
import com.agclio.ui.designsystem.DsSquircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal data class TeamDotMessageMenuTarget(
    val messageId: String,
    val senderName: String,
    val text: String,
    val isUser: Boolean,
    val groupMemberId: String? = null,
    val senderAgent: AgentKind? = null,
    val anchor: Offset? = null,
    val timestampMs: Long = 0L,
    val outputFile: TeamDotOutputFile? = null,
    val reactionEligible: Boolean = false,
    val isFirstInCluster: Boolean = true,
    val isLastInCluster: Boolean = true,
    val sourceBubbleBounds: Rect? = null,
)

private val ReplySnippetWhitespaceRegex = Regex("\\s+")

internal fun buildReplySnippet(raw: String, maxChars: Int = 80): String {
    val normalized = raw.trim().replace(ReplySnippetWhitespaceRegex, " ")
    return if (normalized.length <= maxChars) normalized else normalized.take(maxChars - 1) + "…"
}

@Composable
internal fun TeamDotMentionCard(
    draft: String,
    query: String,
    members: List<GroupMemberConfig>,
    onSelectHandle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val filtered = remember(members, query) { filterMentionMembers(members, query) }
    val showAllRow = remember(query, members.size) {
        if (members.size < 2) false
        else {
            val q = query.trim().lowercase()
            q.isEmpty() || "all".contains(q) || "所有人".contains(q) || "全体".contains(q)
        }
    }
    val totalCount = filtered.size + if (showAllRow) 1 else 0
    if (totalCount == 0) return

    DsSolidFloatingSurface(
        modifier = modifier.fillMaxWidth(),
        shape = DsSquircleShape(AgclioDesign.radii.popover),
        frosted = false,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.team_dot_mention_header),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.team_dot_mention_count, totalCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                    maxLines = 1,
                )
            }
            DsHairlineDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp),
            ) {
                if (showAllRow) {
                    val allHandle = stringResource(R.string.team_dot_mention_all_handle)
                    TeamDotMentionRow(
                        title = stringResource(R.string.team_dot_mention_all),
                        subtitle = stringResource(R.string.team_dot_mention_all_subtitle, members.size),
                        selected = isMentionedInDraft(draft, allHandle) || isMentionedInDraft(draft, "all"),
                        leading = {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = DsRoundedIcons.Model,
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                        },
                        onClick = { onSelectHandle(allHandle) },
                    )
                }
                filtered.forEach { member ->
                    val roleTag = member.roleTitle.trim()
                    val sub = if (roleTag.isNotEmpty()) "@${member.mentionHandle} · $roleTag" else "@${member.mentionHandle}"
                    TeamDotMentionRow(
                        title = member.displayName,
                        subtitle = sub,
                        selected = isMentionedInDraft(draft, member.mentionHandle),
                        leading = {
                            TeamDotAvatarBadge(
                                avatarText = member.avatarEmoji,
                                agentKind = member.agentKind,
                                size = 32.dp,
                            )
                        },
                        onClick = { onSelectHandle(member.mentionHandle) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TeamDotMentionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    leading: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        leading()
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            ) {
                Text(
                    text = stringResource(R.string.team_dot_mentioned_badge),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
    }
}

@Composable
internal fun TeamDotReplyPreviewBar(
    replyTo: TeamDotReplyRef,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    com.agclio.ui.components.ChatReplyPreviewBar(replyTo.snippet.ifBlank { replyTo.senderName }, onClear, modifier)
}

@Composable
internal fun TeamDotSenderLine(
    item: TeamDotThreadItem.DotBubble,
    member: GroupMemberConfig?,
    onNudgeMember: ((String) -> Unit)?,
    onMentionMember: ((TeamDotThreadItem.DotBubble) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val name = item.senderName?.takeIf { it.isNotBlank() } ?: return
    val memberId = item.groupMemberId
    val haptic = LocalHapticFeedback.current
    val currentMention by androidx.compose.runtime.rememberUpdatedState(onMentionMember)
    val currentNudge by androidx.compose.runtime.rememberUpdatedState(onNudgeMember)
    val eligible = resolveDotBubbleMention(item, member) != null
    val nudge = if (memberId != null && eligible && (onNudgeMember != null || onMentionMember != null)) {
        val label = stringResource(R.string.team_dot_action_nudge_member, name)
        val mentionLabel = "@$name"
        val performNudge = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            currentNudge?.invoke(memberId)
        }
        val performMention = { currentMention?.invoke(item) }
        Modifier
            .semantics(mergeDescendants = true) {
                customActions = buildList {
                    if (onMentionMember != null) add(CustomAccessibilityAction(mentionLabel) { performMention(); true })
                    if (onNudgeMember != null) add(CustomAccessibilityAction(label) { performNudge(); true })
                }
            }
            .pointerInput(memberId, item.id, member?.membershipId) {
                detectTapGestures(
                    onTap = { performMention() },
                    onDoubleTap = { performNudge() },
                )
            }
    } else Modifier
    Row(
        modifier = modifier.widthIn(max = 310.dp).then(nudge),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        val symbol = member?.avatarEmoji.orEmpty()
        if (symbol.isNotBlank()) {
            TeamDotAvatarBadge(symbol, item.senderAgent, size = 14.dp)
        } else {
            item.senderAgent?.let { AgentBrandLogo(it, size = 14.dp) }
        }
        val role = member?.roleTitle.orEmpty()
        Text(
            text = if (role.isBlank()) name else "$name · $role",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun TeamDotOutputFileMenu(
    file: TeamDotOutputFile,
    onOpen: (TeamDotOutputFile) -> Unit,
    onSave: (TeamDotOutputFile) -> Unit,
    onShare: (TeamDotOutputFile) -> Unit,
    onReply: ((TeamDotOutputFile) -> Unit)? = null,
    content: @Composable (onLongPress: () -> Unit) -> Unit,
) {
    var expanded by remember(file) { mutableStateOf(false) }
    var afterClose by remember(file) { mutableStateOf<(() -> Unit)?>(null) }
    val haptic = LocalHapticFeedback.current
    val trigger = rememberDsFluidPopupTrigger()
    val openLabel = stringResource(R.string.team_dot_file_open_label)
    val saveLabel = stringResource(R.string.team_dot_file_save_cd)
    val shareLabel = stringResource(R.string.team_dot_file_share_cd)
    val replyLabel = stringResource(R.string.team_dot_action_reply)

    Box(Modifier.dsFluidPopupTrigger(trigger)) {
        content {
            if (!expanded && !trigger.retainsPopup) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                expanded = true
            }
        }
        DsFloatingActionPopup(
            expanded = expanded,
            actions = buildList {
                add(
                    DsFloatingAction(
                        label = openLabel,
                        icon = DsRoundedIcons.File,
                        onClick = { afterClose = { onOpen(file) } },
                    ),
                )
                if (onReply != null) {
                    add(
                        DsFloatingAction(
                            label = replyLabel,
                            icon = DsRoundedIcons.Reply,
                            onClick = { afterClose = { onReply(file) } },
                        ),
                    )
                }
                add(
                    DsFloatingAction(
                        label = saveLabel,
                        icon = DsRoundedIcons.Download,
                        onClick = { afterClose = { onSave(file) } },
                    ),
                )
                add(
                    DsFloatingAction(
                        label = shareLabel,
                        icon = DsRoundedIcons.Share,
                        onClick = { afterClose = { onShare(file) } },
                    ),
                )
            },
            onDismissRequest = { expanded = false },
            alignment = Alignment.Start,
            maxPillActions = 0,
            fluidTrigger = trigger,
            onClosed = {
                val action = afterClose
                afterClose = null
                action?.invoke()
            },
        )
    }
}
