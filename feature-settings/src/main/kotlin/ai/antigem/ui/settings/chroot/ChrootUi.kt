package ai.antigem.ui.settings.chroot

import androidx.compose.ui.semantics.Role

import androidx.compose.foundation.selection.selectable

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.material3.MaterialTheme

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsRadioButton
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.dsGroupedCardColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

/** A section card of the chroot pages. */
@Composable
internal fun ChrootSection(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    @Suppress("UNUSED_PARAMETER") tint: Color = AppColors.primary,
    cardBg: Color = dsGroupedCardColor(),
    @Suppress("UNUSED_PARAMETER") border: BorderStroke = BorderStroke(1.dp, AppColors.border.copy(alpha = 0.6f)),
    content: @Composable ColumnScope.() -> Unit
) {
    DsGroupedCard(containerColor = cardBg) {
        Column(Modifier.padding(AntiGemDesign.spacing.lg)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    Icon(icon, null, tint = DsRoundedIcons.foreground(), modifier = Modifier.size(DsRoundedIcons.settingsSize))
                    Spacer(Modifier.width(AntiGemDesign.spacing.sm))
                }
                Column(Modifier.weight(1f)) {
                    Text(title, style = AntiGemDesign.typography.rowTitle, color = MaterialTheme.colorScheme.onSurface)
                    if (subtitle != null) Text(subtitle, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.padding(top = AntiGemDesign.spacing.md))
            content()
        }
    }
}

@Composable
internal fun ChrootRadioRow(
    title: String,
    description: String? = null,
    selected: Boolean,
    enabled: Boolean = true,
    tag: String? = null,
    tagColor: Color = AppColors.success,
    onClick: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(AntiGemDesign.radii.sm)).selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top
    ) {
        DsRadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.weight(1f).padding(top = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = AntiGemDesign.typography.rowTitle,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                if (tag != null) {
                    Spacer(Modifier.width(6.dp))
                    ChrootTag(tag, tagColor)
                }
            }
            if (description != null) Text(description, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun ChrootTag(text: String, color: Color) {
    DsStatusPill(label = text, dotColor = color)
}

@Composable
internal fun ChrootSwitchRow(
    title: String,
    description: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(AntiGemDesign.radii.sm)).clickable(enabled = enabled) { onChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = AntiGemDesign.typography.rowTitle,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            if (description != null) Text(description, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(10.dp))
        DsSwitch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
internal fun ChrootKeyValue(label: String, value: String, valueColor: Color = MaterialTheme.colorScheme.onSurface, mono: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
        Text(label, style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(0.42f).padding(end = AntiGemDesign.spacing.sm))
        Text(value, style = if (mono) AntiGemDesign.typography.codeInline else AntiGemDesign.typography.rowSubtitle,
            color = valueColor, modifier = Modifier.weight(1f))
    }
}

@Composable
internal fun ChrootNote(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    val tone = when (color) {
        AppColors.warning -> DsStatusTone.WARNING
        AppColors.danger -> DsStatusTone.DANGER
        AppColors.success -> DsStatusTone.SUCCESS
        else -> DsStatusTone.NEUTRAL
    }
    if (color == MaterialTheme.colorScheme.onSurfaceVariant) {
        Text(text, style = AntiGemDesign.typography.rowSubtitle, color = color, modifier = Modifier.padding(top = 4.dp))
    } else {
        DsHintBanner(text = text, tone = tone, modifier = Modifier.padding(top = 4.dp))
    }
}

/** A scrolling log (monospace), following its end. */
@Composable
internal fun ChrootLog(lines: List<String>, maxHeight: Int = 260) {
    val scroll = rememberScrollState()
    LaunchedEffect(lines.size) { scroll.scrollTo(scroll.maxValue) }
    Surface(shape = RoundedCornerShape(AntiGemDesign.radii.sm), color = AppColors.terminalBg, modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.heightIn(max = maxHeight.dp).verticalScroll(scroll).horizontalScroll(rememberScrollState()).padding(10.dp)) {
            Text(
                lines.takeLast(400).joinToString("\n").ifEmpty { "…" },
                style = AntiGemDesign.typography.codeBlock, color = AppColors.terminalFg
            )
        }
    }
}

internal fun formatKb(kb: Long): String = when {
    kb >= 1024L * 1024L -> "%.2f GB".format(kb / 1024.0 / 1024.0)
    kb >= 1024L -> "%.1f MB".format(kb / 1024.0)
    else -> "$kb KB"
}

internal fun formatBytes(bytes: Long): String = formatKb(bytes / 1024)

internal val chrootColumnSpacing = Arrangement.spacedBy(14.dp)
