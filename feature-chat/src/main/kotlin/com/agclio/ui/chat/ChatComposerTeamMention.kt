package com.agclio.ui.chat

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agclio.core.resources.R
import com.agclio.data.agent.team.TeamMemberProfile
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.MessageRole
import com.agclio.theme.AgclioDesign
import com.agclio.theme.isAppInDarkTheme
import com.agclio.ui.designsystem.DsAnchoredPopupMotion
import com.agclio.ui.designsystem.DsButtonAnchoredPopup
import com.agclio.ui.designsystem.DsChoiceRow
import com.agclio.ui.designsystem.DsFloatingPopover
import com.agclio.ui.designsystem.DsRoundedIcons

internal fun buildMentionTaskTitle(prompt: String): String {
    val firstLine = prompt.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotBlank() }
        .orEmpty()
    return if (firstLine.length <= 72) firstLine else firstLine.take(71).trimEnd() + "…"
}

private val MentionWhitespaceRegex = Regex("\\s+")

internal fun buildMentionHandoffContext(messages: List<ChatMessage>): String? {
    val recent = messages
        .filter { (it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT) && it.content.isNotBlank() }
        .takeLast(4)
    if (recent.isEmpty()) return null
    val builder = StringBuilder("Recent conversation context:\n")
    for (msg in recent) {
        val speaker = if (msg.role == MessageRole.USER) "User" else "Assistant"
        val cleaned = msg.content.trim().replace(MentionWhitespaceRegex, " ")
        val snippet = if (cleaned.length <= 360) cleaned else cleaned.take(359).trimEnd() + "…"
        val line = "- $speaker: $snippet\n"
        if (builder.length + line.length > 1600) break
        builder.append(line)
    }
    return builder.toString().trim().takeIf { it.contains("\n- ") }
}

internal fun buildMentionDelegationMessage(
    targets: List<TeamMemberProfile>,
    prompt: String,
): String {
    val cleanPrompt = prompt.trim()
    val tags = targets.joinToString(" ") { "@${it.mentionDisplayName("Model name not synced")}" }
    val profileList = targets.joinToString(", ") { target ->
        val label = target.mentionDisplayName("Model name not synced")
        "`${target.id}` ($label)"
    }
    val userVisible = listOf(tags, cleanPrompt).filter { it.isNotBlank() }.joinToString(" ")
    return "$userVisible\n\n[Cross-Model Dispatch: delegate this request via create_child_agent to $profileList with concise handoff_context from this chat, then summarize their results.]"
}

@Composable
internal fun ChatComposerMentionChipsRow(
    selectedTargets: List<TeamMemberProfile>,
    onRemoveTarget: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (selectedTargets.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val chipShape = RoundedCornerShape(AgclioDesign.radii.pill)
    val chipBg = scheme.primary.copy(alpha = if (isDark) 0.18f else 0.11f)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        selectedTargets.forEach { target ->
            Row(
                modifier = Modifier
                    .clip(chipShape)
                    .background(chipBg)
                    .clickable { onRemoveTarget(target.id) }
                    .padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = "@${target.mentionDisplayName(stringResource(R.string.chat_local_team_mention_model_unsynced))}",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = target.engineModelBadge(),
                    fontSize = 11.sp,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Icon(
                    imageVector = DsRoundedIcons.Close,
                    contentDescription = null,
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
    }
}

/** Same local dispatch availability before and after moving the action into the plus menu. */
internal fun canUseChatTeamMention(conversation: com.agclio.domain.model.Conversation?, readOnly: Boolean, remote: Boolean): Boolean =
    !readOnly && conversation != null && !conversation.isCloud && !remote

@Composable
internal fun ChatComposerMentionPopup(
    anchorState: androidx.compose.runtime.State<IntRect?>?,
    trigger: com.agclio.theme.DsPopupTriggerState?,
    expanded: Boolean,
    profiles: List<TeamMemberProfile>,
    selectedIds: Set<String>,
    onExpandedChange: (Boolean) -> Unit,
    onSelectProfile: (TeamMemberProfile) -> Unit,
) {
    val transition = remember { MutableTransitionState(false) }
    LaunchedEffect(expanded) { transition.targetState = expanded }
    if (expanded || transition.currentState || !transition.isIdle) {
        val anchor = anchorState?.value ?: return
        DsButtonAnchoredPopup(
            anchor = anchor,
            onDismissRequest = { onExpandedChange(false) },
            horizontalAlignment = Alignment.Start,
            focusable = false,
            dismissOnOutsideTap = true,
            waitForFirstPlacement = true,
            popupTrigger = trigger,
            fluidExpanded = expanded,
            fluidRadius = AgclioDesign.radii.popover,
        ) {
            DsAnchoredPopupMotion(visibleState = transition) {
                DsFloatingPopover(
                    modifier = Modifier
                        .widthIn(min = 264.dp, max = 336.dp)
                        .heightIn(max = 320.dp),
                    contentPadding = PaddingValues(6.dp),
                    cornerRadius = AgclioDesign.radii.popover,
                    backdrop = true,
                    opaque = false,
                ) {
                    ChatComposerMentionPopupBody(
                        profiles = profiles,
                        selectedIds = selectedIds,
                        onSelectProfile = onSelectProfile,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatComposerMentionPopupBody(
    profiles: List<TeamMemberProfile>,
    selectedIds: Set<String>,
    onSelectProfile: (TeamMemberProfile) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val unknownLabel = stringResource(R.string.chat_local_team_mention_model_unsynced)
    val available = remember(profiles) { profiles.filter { it.available } }
    val managed = remember(available) { available.filter { it.isManagedRole() } }
    val adhoc = remember(available) { available.filterNot { it.isManagedRole() } }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (available.isEmpty()) {
            Text(
                text = stringResource(R.string.chat_local_team_mention_empty),
                style = AgclioDesign.typography.rowSubtitle,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            )
            return
        }
        if (managed.isNotEmpty()) {
            MentionSectionHeader(stringResource(R.string.chat_local_team_mention_persistent_section))
            managed.forEach { profile ->
                DsChoiceRow(
                    title = "@${profile.mentionDisplayName(unknownLabel)}",
                    subtitle = listOfNotNull(
                        profile.mentionBoundModelName(adhoc, unknownLabel),
                        profile.roleDescription.takeIf { it.isNotBlank() },
                    ).joinToString(" · ").ifBlank { null },
                    badge = profile.engineModelBadge(),
                    selected = profile.id in selectedIds,
                    onClick = { onSelectProfile(profile.copy(displayName = profile.mentionDisplayName(unknownLabel))) },
                    titleMaxLines = 2,
                    subtitleMaxLines = 2,
                )
            }
        }
        if (adhoc.isNotEmpty()) {
            MentionSectionHeader(stringResource(R.string.chat_local_team_mention_engine_section))
            adhoc.forEach { profile ->
                DsChoiceRow(
                    title = "@${profile.mentionDisplayName(unknownLabel)}",
                    subtitle = profile.roleDescription.takeIf { it.isNotBlank() },
                    badge = profile.engineModelBadge(),
                    selected = profile.id in selectedIds,
                    onClick = { onSelectProfile(profile.copy(displayName = profile.mentionDisplayName(unknownLabel))) },
                    titleMaxLines = 2,
                    subtitleMaxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun MentionSectionHeader(title: String) {
    Text(
        text = title,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
    )
}
