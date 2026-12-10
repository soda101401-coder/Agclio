package ai.antigem.ui.designsystem

import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
    val onClick: () -> Unit
)

/** One scrollable page of rounded groups. Empty groups are skipped. */
@Composable
fun SettingsRowList(
    groups: List<List<SettingsRowItem>>,
    cardBg: Color,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    horizontalPadding: Dp = AntiGemDesign.spacing.lg,
    verticalPadding: Dp = AntiGemDesign.spacing.lg,
    groupSpacing: Dp = AntiGemDesign.spacing.xxl,
    edgeToEdgeBottom: Boolean = true,
    groupLabels: List<String?> = emptyList(),
    collapsibleLabel: String? = null,
    collapsibleItems: List<SettingsRowItem> = emptyList(),
    header: (@Composable () -> Unit)? = null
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
            var expanded by remember { mutableStateOf(false) }
            DsSettingsGroup(count = 1, containerColor = cardBg) {
                Column {
                    DsSettingsRow(
                        title = collapsibleLabel ?: "高级选项",
                        trailingText = "${collapsibleItems.size} 项",
                        expanded = expanded,
                        onClick = { expanded = !expanded }
                    )
                    DsExpandableContent(expanded = expanded) {
                        Column {
                            collapsibleItems.forEach { item ->
                                DsHairlineDivider(Modifier.padding(horizontal = AntiGemDesign.spacing.lg))
                                SettingsRow(item)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsRowGroup(items: List<SettingsRowItem>, cardBg: Color, label: String? = null) {
    if (items.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
        if (!label.isNullOrBlank()) DsSectionHeader(label)
        DsSettingsGroup(count = items.size, containerColor = cardBg) { index ->
            SettingsRow(items[index])
        }
    }
}

@Composable
private fun SettingsRow(item: SettingsRowItem) {
    val colors = MaterialTheme.colorScheme
    val roundedIcon = DsRoundedIcons.contains(item.icon)
    val iconTint = when {
        item.destructive -> AppColors.danger
        item.useBrandTint -> item.tint
        roundedIcon || item.neutralizeUnbranded -> colors.onSurfaceVariant
        else -> item.tint
    }
    DsSettingsRow(
        title = item.title,
        subtitle = item.subtitle,
        leading = item.leading ?: {
            Icon(
                imageVector = item.icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(if (roundedIcon) DsRoundedIcons.settingsSize else 22.dp)
            )
        },
        trailing = item.trailing ?: if (!item.value.isNullOrBlank()) {
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (item.valueColor != null) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(item.valueColor))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = item.value,
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 150.dp)
                    )
                }
            }
        } else null,
        showChevron = false,
        destructive = item.destructive,
        onClick = item.onClick
    )
}
