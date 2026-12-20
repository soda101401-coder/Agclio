package ai.antigem.ui.team

import ai.antigem.core.resources.R
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSolidFloatingSurface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal data class TeamDotMessageMenuTarget(
    val messageId: String,
    val senderName: String,
    val text: String,
    val isUser: Boolean,
    val groupMemberId: String? = null,
    val senderAgent: AgentKind? = null,
)

private val ACTIVE_MENTION_TAIL_REGEX = Regex("""(?:^|\s)@([^\s@]*)$""")

internal fun activeMentionQuery(draft: String): String? =
    ACTIVE_MENTION_TAIL_REGEX.find(draft)?.groupValues?.getOrNull(1)

internal fun applyMentionSelection(draft: String, handle: String): String {
    val clean = handle.trim()
    if (clean.isEmpty()) return draft
    val match = ACTIVE_MENTION_TAIL_REGEX.find(draft)
    if (match != null) {
        val atPos = draft.lastIndexOf('@')
        if (atPos >= 0) {
            return draft.substring(0, atPos) + "@$clean "
        }
    }
    val sep = if (draft.isNotEmpty() && !draft.last().isWhitespace()) " " else ""
    return "$draft$sep@$clean "
}

internal fun appendAtTrigger(draft: String): String {
    if (activeMentionQuery(draft) != null) return draft
    val sep = if (draft.isNotEmpty() && !draft.last().isWhitespace()) " " else ""
    return "$draft$sep@"
}

internal fun filterMentionMembers(
    members: List<GroupMemberConfig>,
    query: String,
): List<GroupMemberConfig> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return members
    return members.filter { m ->
        m.displayName.lowercase().contains(q) ||
            m.mentionHandle.lowercase().contains(q) ||
            m.agentKind.name.lowercase().contains(q)
    }
}

internal fun buildReplySnippet(raw: String, maxChars: Int = 80): String {
    val normalized = raw.trim().replace(Regex("\\s+"), " ")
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

    val dark = isAppInDarkTheme()
    val borderColor = if (dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.06f)

    DsSolidFloatingSurface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(0.75.dp, borderColor),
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
                )
                Text(
                    text = stringResource(R.string.team_dot_mention_count, totalCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                )
            }
            HorizontalDivider(thickness = 0.5.dp, color = borderColor)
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
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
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
    val dark = isAppInDarkTheme()
    val borderColor = if (dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.06f)

    DsSolidFloatingSurface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(0.75.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(28.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.team_dot_replying_to, replyTo.senderName),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = replyTo.snippet,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            DsCircleIconButton(
                icon = DsRoundedIcons.Close,
                contentDescription = stringResource(R.string.team_dot_clear_history_cancel),
                onClick = onClear,
                size = 30.dp,
                iconSize = 15.dp,
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun TeamDotQuotedReplyChip(
    replyTo: TeamDotReplyRef,
    modifier: Modifier = Modifier,
) {
    val dark = isAppInDarkTheme()
    val bg = if (dark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.055f)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .width(2.5.dp)
                .height(24.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.8f)),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = replyTo.senderName,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = replyTo.snippet,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun TeamDotMessageContextOverlay(
    target: TeamDotMessageMenuTarget,
    onReply: () -> Unit,
    onCopy: () -> Unit,
    onSelectText: () -> Unit,
    onDismiss: () -> Unit,
    isPinned: Boolean = false,
    onTogglePin: (() -> Unit)? = null,
) {
    val dark = isAppInDarkTheme()
    val scrimColor = if (dark) Color.Black.copy(alpha = 0.56f) else Color.Black.copy(alpha = 0.34f)
    val cardColor = if (dark) MaterialTheme.colorScheme.surfaceContainerHigh else Color.White
    val borderColor = if (dark) Color.White.copy(alpha = 0.09f) else Color.Black.copy(alpha = 0.05f)
    val bubbleAlign = if (target.isUser) Alignment.End else Alignment.Start

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(scrimColor)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = bubbleAlign,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Lifted crisp message preview bubble
                Surface(
                    modifier = Modifier
                        .widthIn(min = 120.dp, max = 316.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                    shape = RoundedCornerShape(22.dp),
                    color = cardColor,
                    border = BorderStroke(0.5.dp, borderColor),
                    shadowElevation = 14.dp,
                ) {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (!target.isUser && target.groupMemberId != null && target.senderName.isNotBlank()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                target.senderAgent?.let { agent ->
                                    AgentBrandLogo(agent = agent, size = 14.dp)
                                }
                                Text(
                                    text = target.senderName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Text(
                            text = target.text,
                            style = MaterialTheme.typography.bodyLarge.copy(
                                fontSize = 15.5.sp,
                                lineHeight = 23.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                // Floating rounded action menu card (回复 / 复制 / 选择文本)
                Surface(
                    modifier = Modifier.width(216.dp),
                    shape = RoundedCornerShape(22.dp),
                    color = cardColor,
                    border = BorderStroke(0.5.dp, borderColor),
                    shadowElevation = 16.dp,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                    ) {
                        TeamDotContextMenuRow(
                            icon = DsRoundedIcons.Reply,
                            label = stringResource(R.string.team_dot_action_reply),
                            onClick = onReply,
                        )
                        TeamDotContextMenuRow(
                            icon = DsRoundedIcons.Copy,
                            label = stringResource(R.string.team_dot_action_copy),
                            onClick = onCopy,
                        )
                        TeamDotContextMenuRow(
                            icon = DsRoundedIcons.SelectAll,
                            label = stringResource(R.string.team_dot_action_select_text),
                            onClick = onSelectText,
                        )
                        if (onTogglePin != null) {
                            TeamDotContextMenuRow(
                                icon = DsRoundedIcons.Pin,
                                label = stringResource(
                                    if (isPinned) R.string.team_dot_action_unpin else R.string.team_dot_action_pin,
                                ),
                                onClick = onTogglePin,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TeamDotContextMenuRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontSize = 16.sp,
                fontWeight = FontWeight.Normal,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}


@Composable
internal fun TeamDotOutputFileContextOverlay(
    file: TeamDotOutputFile,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onDismiss: () -> Unit,
) {
    val dark = isAppInDarkTheme()
    val scrimColor = if (dark) Color.Black.copy(alpha = 0.56f) else Color.Black.copy(alpha = 0.34f)
    val borderColor = if (dark) Color.White.copy(alpha = 0.09f) else Color.Black.copy(alpha = 0.05f)
    val meta = buildList {
        if (file.extension.isNotBlank()) add(file.extension.uppercase())
        formatDotFileSize(file.sizeBytes).takeIf { it.isNotBlank() }?.let(::add)
    }.joinToString(" · ")

    Dialog( // ui-native: full-screen context overlay matching TeamDotMessageContextOverlay
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(scrimColor)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DsSolidFloatingSurface(
                    modifier = Modifier
                        .widthIn(min = 160.dp, max = 300.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(0.5.dp, borderColor),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (file.isImage) DsRoundedIcons.Image else DsRoundedIcons.File,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Column(modifier = Modifier.weight(1f, fill = false)) {
                            Text(
                                text = file.name,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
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
                                )
                            }
                        }
                    }
                }

                DsSolidFloatingSurface(
                    modifier = Modifier.width(216.dp),
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(0.5.dp, borderColor),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                    ) {
                        TeamDotContextMenuRow(
                            icon = DsRoundedIcons.File,
                            label = stringResource(R.string.team_dot_file_open_label),
                            onClick = onOpen,
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .height(0.5.dp)
                                .background(borderColor),
                        )
                        TeamDotContextMenuRow(
                            icon = DsRoundedIcons.Download,
                            label = stringResource(R.string.team_dot_file_save_cd),
                            onClick = onSave,
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .height(0.5.dp)
                                .background(borderColor),
                        )
                        TeamDotContextMenuRow(
                            icon = DsRoundedIcons.Share,
                            label = stringResource(R.string.team_dot_file_share_cd),
                            onClick = onShare,
                        )
                    }
                }
            }
        }
    }
}
