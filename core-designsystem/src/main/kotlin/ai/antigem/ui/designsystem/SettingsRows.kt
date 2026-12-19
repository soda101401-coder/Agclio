package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.LocalSettingsGlyphPalette
import ai.antigem.theme.SettingsGlyphTone
import ai.antigem.theme.ThemeManager
import ai.antigem.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Shared settings menu data. Feature modules can supply a brand mark through the leading slot. */
class SettingsRowItem(
    val icon: ImageVector,
    val tint: Color,
    val title: String,
    val value: String? = null,
    val valueColor: Color? = null,
    val subtitle: String? = null,
    val destructive: Boolean = false,
    val useBrandTint: Boolean = false,
    val neutralizeUnbranded: Boolean = true,
    val leading: (@Composable () -> Unit)? = null,
    val trailing: (@Composable () -> Unit)? = null,
    val glyphTone: SettingsGlyphTone = SettingsGlyphTone.NEUTRAL,
    val showChevron: Boolean = true,
    val onClick: () -> Unit
)

/** One scrollable page of rounded groups. Empty groups are skipped. */
@Composable
fun SettingsRowList(
    groups: List<List<SettingsRowItem>>,
    cardBg: Color,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    horizontalPadding: Dp = AgclioDesign.spacing.screenHorizontal,
    verticalPadding: Dp = AgclioDesign.spacing.md,
    groupSpacing: Dp = AgclioDesign.spacing.xl,
    edgeToEdgeBottom: Boolean = true,
    groupLabels: List<String?> = emptyList(),
    collapsibleLabel: String? = null,
    collapsibleItems: List<SettingsRowItem> = emptyList(),
    header: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null
) {
    Column(
        modifier.fillMaxSize()
            .bouncyVerticalScroll(scrollState)
            .then(if (edgeToEdgeBottom) Modifier.navigationBarsPadding() else Modifier)
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        verticalArrangement = Arrangement.spacedBy(groupSpacing)
    ) {
        header?.invoke()
        groups.forEachIndexed { index, items ->
            if (items.isNotEmpty()) SettingsRowGroup(items, cardBg, groupLabels.getOrNull(index))
        }
        if (collapsibleItems.isNotEmpty()) {
            SettingsRowGroup(collapsibleItems, cardBg, collapsibleLabel ?: "高级")
        }
        footer?.invoke()
    }
}

@Composable
fun SettingsRowGroup(items: List<SettingsRowItem>, cardBg: Color, label: String? = null) {
    if (items.isEmpty()) return
    val usesFilledTiles = ThemeManager.filledPrefixIcons && items.any { it.leading == null && !it.useBrandTint }
    val dividerIndent = if (usesFilledTiles) 60.dp else 54.dp
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        if (!label.isNullOrBlank()) DsSectionHeader(label)
        DsSettingsGroup(
            count = items.size,
            containerColor = cardBg,
            dividerStartIndent = dividerIndent
        ) { index ->
            SettingsRow(items[index])
        }
    }
}

@Composable
private fun SettingsRow(item: SettingsRowItem) {
    val colors = MaterialTheme.colorScheme
    val roundedIcon = DsRoundedIcons.contains(item.icon)
    val iconTint = when {
        item.destructive -> AppColors.current.danger
        item.useBrandTint -> item.tint
        roundedIcon || item.neutralizeUnbranded -> colors.onSurface
        else -> item.tint
    }
    val useFilledTile = ThemeManager.filledPrefixIcons && item.leading == null && !item.useBrandTint
    val leadingSlot: @Composable () -> Unit = item.leading ?: if (useFilledTile) {
        {
            val glyphFill = LocalSettingsGlyphPalette.current.of(item.glyphTone)
            val containerColor = if (item.destructive) colors.errorContainer else glyphFill.container
            val glyphColor = if (item.destructive) colors.error else glyphFill.content
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(containerColor),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = item.icon,
                    contentDescription = null,
                    tint = glyphColor,
                    modifier = Modifier.size(17.dp)
                )
            }
        }
    } else {
        {
            Icon(
                imageVector = item.icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(if (roundedIcon) DsRoundedIcons.settingsSize else 22.dp)
            )
        }
    }
    DsSettingsRow(
        title = item.title,
        subtitle = item.subtitle,
        leading = leadingSlot,
        trailing = item.trailing ?: if (!item.value.isNullOrBlank()) {
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (item.valueColor != null) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(item.valueColor))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = item.value,
                        style = AgclioDesign.typography.rowSubtitle,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 150.dp)
                    )
                }
            }
        } else null,
        showChevron = item.showChevron && item.trailing == null,
        destructive = item.destructive,
        onClick = item.onClick
    )
}
