package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.theme.QuotaGreen
import com.agclio.ui.designsystem.DsFullScreenDialog
import androidx.compose.runtime.rememberUpdatedState
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsIconKind
import com.agclio.ui.designsystem.DsInsetBlock
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.ui.designsystem.DsLogPanel
import com.agclio.ui.designsystem.DsPageFrame
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSettingsSubPage
import com.agclio.ui.designsystem.DsSpacedColumn
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsTopBar
import com.agclio.ui.designsystem.dsGroupedCanvasColor
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** Shared muted helper caption used across settings screens and engine panels. */
@Composable
internal fun Hint(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = AgclioDesign.typography.rowSubtitle,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}

/** Shared inline progress indicator for plugin and marketplace lifecycle actions. */
@Composable
internal fun PluginActionProgress(action: String) {
    DsLoadingRow(
        when (action) {
            "install" -> stringResource(R.string.claude_settings_screen_installing)
            "uninstall", "remove", "marketplace-remove" -> stringResource(R.string.claude_settings_screen_removing)
            "enable" -> stringResource(R.string.claude_settings_screen_enabling)
            "disable" -> stringResource(R.string.claude_settings_screen_disabling)
            "update", "marketplace-update" -> stringResource(R.string.claude_settings_screen_updating)
            else -> stringResource(R.string.claude_settings_screen_working)
        }
    )
}

@Composable
internal fun StepCard(
    title: String?,
    badge: String?,
    cardBg: Color,
    badgeColor: Color = QuotaGreen,
    content: @Composable ColumnScope.() -> Unit,
) {
    DsGroupedCard(containerColor = cardBg) {
        DsSpacedColumn(
            Modifier.fillMaxWidth().padding(SettingsDesign.PageGutter),
            verticalSpacing = AgclioDesign.spacing.md,
        ) {
            if (title != null || badge != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (title != null) Text(title, style = AgclioDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                    badge?.let { DsStatusPill(label = it, dotColor = badgeColor) }
                }
            }
            content()
        }
    }
}

@Composable
internal fun CheckRow(label: String, on: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (on) DsRoundedIcons.Success else DsRoundedIcons.CircleMinus,
            null,
            tint = if (on) QuotaGreen else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f),
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(AgclioDesign.spacing.sm))
        Text(label, style = AgclioDesign.typography.rowTitle, modifier = Modifier.weight(1f))
        Text(
            if (on) stringResource(R.string.adb_connect_screen_wireless_on) else stringResource(R.string.adb_connect_screen_off),
            style = AgclioDesign.typography.rowSubtitle,
            color = if (on) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun Pill(text: String, color: Color) {
    DsStatusPill(label = text, dotColor = color)
}

@Composable
internal fun Mono(text: String) = DsInsetBlock(Modifier.fillMaxWidth()) {
    Text(
        text,
        style = AgclioDesign.typography.codeInline,
        modifier = Modifier.fillMaxWidth().padding(AgclioDesign.spacing.sm),
    )
}

@Composable
internal fun LogBox(lines: List<String>) {
    DsLogPanel(lines = lines, maxHeight = 180.dp)
}

/** Shared entry row for complex feature guides (per V1 copy & feature guide governance). */
@Composable
internal fun FeatureGuideRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    DsGroupedCard {
        DsSettingsRow(
            title = title,
            subtitle = subtitle,
            icon = DsRoundedIcons.Skills,
            onClick = onClick,
        )
    }
}

/** A guide section uses the same surface and typography as other settings pages. */
@Composable
internal fun FeatureGuideSection(title: String, vararg paragraphs: String) {
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(title)
        DsGroupedCard {
            Column(
                Modifier.padding(AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                paragraphs.forEach { Hint(it) }
            }
        }
    }
}

/** Full-screen V1 guide dialog reusing DsPageFrame + DsTopBar + DsGroupedCard. */
@Composable
internal fun FeatureGuideDialog(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val background = dsGroupedCanvasColor()
    val focusMotion = rememberDsFocusOverlayState(title)
    val latestDismiss by rememberUpdatedState(onDismiss)
    val dismissWithMotion = { focusMotion.dismiss { latestDismiss() } }
    DsFullScreenDialog(
        onDismissRequest = { latestDismiss() },
        systemBarSurfaceColor = background,
        focusOverlayMotion = focusMotion,
    ) {
        val scrollState = rememberScrollState()
        val scrolled by remember(scrollState) { derivedStateOf { scrollState.value > 0 } }
        DsPageFrame(
            focusOverlayMotion = focusMotion,
            overlayHeader = true,
            containerColor = background,
            insets = WindowInsets.safeDrawing,
            header = {
                DsTopBar(
                    title = title,
                    navigationIcon = DsIconKind.Close.vector,
                    navigationDescription = stringResource(R.string.browser_screen_dismiss),
                    onNavigateBack = dismissWithMotion,
                    scrolled = scrolled,
                )
            },
        ) {
            DsSettingsSubPage(
                scrollState = scrollState,
                content = content,
            )
        }
    }
}
