package com.agclio.ui.chat

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import com.agclio.ui.designsystem.DsChoiceRow
import com.agclio.ui.designsystem.DsFloatingPopover
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.dsFluidPopupTrigger
import com.agclio.ui.designsystem.dsHighContrastFill
import com.agclio.ui.designsystem.dsMaterialCardColor
import com.agclio.ui.designsystem.dsMaterialHasBackdrop
import com.agclio.ui.designsystem.dsOnHighContrastFill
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
    val baseControlFill = if (isDark) scheme.surfaceContainerHighest else scheme.surfaceVariant
    val closedFill = if (dsMaterialHasBackdrop()) dsMaterialCardColor(baseControlFill) else baseControlFill
    val bg = when {
        expanded -> dsHighContrastFill()
        selectedIds.isNotEmpty() -> scheme.primary.copy(alpha = if (isDark) 0.18f else 0.11f)
        else -> closedFill
    }
    val fg = when {
        expanded -> dsOnHighContrastFill()
        selectedIds.isNotEmpty() -> scheme.primary
        else -> scheme.onSurface
    }
    val border = if (!expanded) {
        BorderStroke(
            AgclioDesign.borders.hairline,
            scheme.outlineVariant.copy(alpha = 0.4f),
        )
    } else null

    Box {
        Row(
            modifier = Modifier
                .dsReportButtonAnchor { anchor = it }
                .dsFluidPopupTrigger(fluidTrigger, fluid)
                .height(AgclioDesign.sizes.composerActionButton)
                .clip(pillShape)
                .then(if (border != null) Modifier.border(border, pillShape) else Modifier)
                .background(bg)
                .clickable { onExpandedChange(!expanded) }
                .padding(horizontal = 10.dp),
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
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                fontWeight = FontWeight.SemiBold,
                color = fg,
                maxLines = 1,
            )
            if (selectedIds.isNotEmpty()) {
                Text(
                    text = "${selectedIds.size}",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (expanded) fg.copy(alpha = 0.85f) else scheme.primary,
                    maxLines = 1,
                )
            }
        }

        val currentAnchor = anchor
        if (currentAnchor != null && (expanded || transition.currentState || !transition.isIdle || fluidTrigger.retainsPopup)) {
            DsButtonAnchoredPopup(
                anchor = currentAnchor,
                onDismissRequest = { onExpandedChange(false) },
                horizontalAlignment = Alignment.Start,
                focusable = false,
                dismissOnOutsideTap = true,
                waitForFirstPlacement = true,
                fluidTrigger = fluidTrigger,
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
                    title = "@${profile.displayName.ifBlank { profile.id }}",
                    subtitle = profile.roleDescription.takeIf { it.isNotBlank() },
                    badge = profile.engineModelBadge().takeIf { it.isNotBlank() },
                    selected = profile.id in selectedIds,
                    onClick = { onSelectProfile(profile) },
                    subtitleMaxLines = 1,
                )
            }
        }
        if (adhoc.isNotEmpty()) {
            MentionSectionHeader(stringResource(R.string.chat_local_team_mention_engine_section))
            adhoc.forEach { profile ->
                DsChoiceRow(
                    title = "@${profile.displayName.ifBlank { profile.id }}",
                    subtitle = profile.roleDescription.takeIf { it.isNotBlank() },
                    badge = profile.engineModelBadge().takeIf { it.isNotBlank() },
                    selected = profile.id in selectedIds,
                    onClick = { onSelectProfile(profile) },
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
