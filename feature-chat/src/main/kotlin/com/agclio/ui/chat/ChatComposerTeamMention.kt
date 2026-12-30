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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.agclio.theme.AgclioDesign
import com.agclio.theme.isAppInDarkTheme
import com.agclio.theme.isJellyPopupMotionEnabled
import com.agclio.ui.designsystem.DsAnchoredPopupMotion
import com.agclio.ui.designsystem.DsButtonAnchoredPopup
import com.agclio.ui.designsystem.DsFloatingPopover
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsFluidPopupTrigger
import com.agclio.ui.designsystem.dsReportButtonAnchor
import com.agclio.ui.designsystem.rememberDsFluidPopupTrigger

internal fun TeamMemberProfile.isManagedRole(): Boolean =
    !id.equals(agentKind.name, ignoreCase = true) && roleInstructions.isNotBlank()

internal fun TeamMemberProfile.engineModelBadge(): String =
    listOf(agentKind.name, modelId.trim()).filter { it.isNotBlank() }.joinToString(" · ")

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
            .padding(horizontal = AgclioDesign.spacing.md, vertical = 4.dp),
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
                    text = "@${target.displayName.ifBlank { target.id }}",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = target.agentKind.name,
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

@Composable
internal fun ChatComposerMentionTrigger(
    expanded: Boolean,
    profiles: List<TeamMemberProfile>,
    selectedIds: Set<String>,
    onExpandedChange: (Boolean) -> Unit,
    onSelectProfile: (TeamMemberProfile) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    var anchor by remember { mutableStateOf<IntRect?>(null) }
    val transition = remember { MutableTransitionState(false) }
    val fluidTrigger = rememberDsFluidPopupTrigger()
    val fluid = isJellyPopupMotionEnabled()
    LaunchedEffect(expanded) { transition.targetState = expanded }

    val pillShape = RoundedCornerShape(AgclioDesign.radii.pill)
    val active = expanded || selectedIds.isNotEmpty()
    val bg = if (active) {
        scheme.primary.copy(alpha = if (isDark) 0.18f else 0.11f)
    } else {
        scheme.onSurface.copy(alpha = if (isDark) 0.08f else 0.05f)
    }
    val fg = if (active) scheme.primary else scheme.onSurfaceVariant

    Box {
        Row(
            modifier = Modifier
                .dsReportButtonAnchor { anchor = it }
                .dsFluidPopupTrigger(fluidTrigger, fluid)
                .clip(pillShape)
                .background(bg)
                .clickable { onExpandedChange(!expanded) }
                .padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = "@",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = fg,
                maxLines = 1,
            )
            Text(
                text = stringResource(R.string.chat_local_team_mention_button),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = fg,
                maxLines = 1,
            )
        }

        val currentAnchor = anchor
        if (currentAnchor != null && (expanded || transition.currentState || !transition.isIdle || fluidTrigger.retainsPopup)) {
            DsButtonAnchoredPopup(
                anchor = currentAnchor,
                onDismissRequest = { onExpandedChange(false) },
                horizontalAlignment = Alignment.Start,
                fluidTrigger = fluidTrigger,
                fluidExpanded = expanded,
                fluidRadius = AgclioDesign.radii.popover,
            ) {
                DsAnchoredPopupMotion(visibleState = transition) {
                    DsFloatingPopover(
                        modifier = Modifier
                            .widthIn(min = 260.dp, max = 332.dp)
                            .heightIn(max = 320.dp),
                        contentPadding = PaddingValues(10.dp),
                        cornerRadius = AgclioDesign.radii.popover,
                        backdrop = false,
                        opaque = true,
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
}

@Composable
private fun ChatComposerMentionPopupBody(
    profiles: List<TeamMemberProfile>,
    selectedIds: Set<String>,
    onSelectProfile: (TeamMemberProfile) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val available = remember(profiles) { profiles.filter { it.available } }
    val managed = remember(available) { available.filter { it.isManagedRole() } }
    val adhoc = remember(available) { available.filterNot { it.isManagedRole() } }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (available.isEmpty()) {
            Text(
                text = stringResource(R.string.chat_local_team_mention_empty),
                fontSize = 12.5.sp,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
            )
            return
        }
        if (managed.isNotEmpty()) {
            Text(
                text = stringResource(R.string.chat_local_team_mention_persistent_section),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
            managed.forEach { profile ->
                MentionProfileRow(
                    profile = profile,
                    selected = profile.id in selectedIds,
                    onClick = { onSelectProfile(profile) },
                )
            }
        }
        if (adhoc.isNotEmpty()) {
            Text(
                text = stringResource(R.string.chat_local_team_mention_engine_section),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            )
            adhoc.forEach { profile ->
                MentionProfileRow(
                    profile = profile,
                    selected = profile.id in selectedIds,
                    onClick = { onSelectProfile(profile) },
                )
            }
        }
    }
}

@Composable
private fun MentionProfileRow(
    profile: TeamMemberProfile,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val rowBg = if (selected) {
        scheme.primary.copy(alpha = if (isDark) 0.16f else 0.10f)
    } else {
        scheme.onSurface.copy(alpha = if (isDark) 0.05f else 0.03f)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(rowBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = "@${profile.displayName.ifBlank { profile.id }}",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (selected) scheme.primary else scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (profile.roleDescription.isNotBlank()) {
                Text(
                    text = profile.roleDescription,
                    fontSize = 11.5.sp,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = profile.engineModelBadge(),
            fontSize = 11.sp,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}
