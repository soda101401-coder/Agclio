package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarkSpec
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.unit.dp

/**
 * One row of a settings list: either an authentic brand logo ([brandMark]) or a clean neutral
 * vector icon, followed by title, optional subtitle, optional status value, and navigation chevron.
 */
class SettingsRowItem(
    val icon: ImageVector,
    val tint: Color,
    val title: String,
    val value: String? = null,
    val valueColor: Color? = null,
    val brandMark: BrandMarkSpec? = null,
    val subtitle: String? = null,
    val destructive: Boolean = false,
    val useBrandTint: Boolean = false,
    val onClick: () -> Unit
)

@Composable
fun SettingsRowList(
    groups: List<List<SettingsRowItem>>,
    cardBg: Color,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState()
) {
    Column(
        modifier.fillMaxSize()
            .bouncyVerticalScroll(scrollState)
            .padding(horizontal = SettingsDesign.PageGutter, vertical = SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)
    ) {
        groups.filter { it.isNotEmpty() }.forEach { SettingsRowGroup(it, cardBg) }
    }
}

@Composable
fun SettingsRowGroup(items: List<SettingsRowItem>, cardBg: Color) {
    DsSettingsGroup(count = items.size, containerColor = cardBg) { index ->
        SettingsRow(items[index])
    }
}

@Composable
private fun SettingsRow(item: SettingsRowItem) {
    val colors = MaterialTheme.colorScheme
    val roundedIcon = DsRoundedIcons.contains(item.icon)
    val iconTint = when {
        item.destructive -> AppColors.danger
        item.useBrandTint -> item.tint
        roundedIcon -> DsRoundedIcons.foreground()
        else -> colors.onSurface.copy(alpha = 0.86f)
    }
    DsSettingsRow(
        title = item.title,
        subtitle = item.subtitle,
        leading = {
            if (item.brandMark != null) {
                BrandLogo(
                    spec = item.brandMark,
                    size = 22.dp,
                    tone = BrandLogoTone.BrandColor
                )
            } else {
                Icon(
                    imageVector = item.icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(if (roundedIcon) DsRoundedIcons.settingsSize else 22.dp)
                )
            }
        },
        trailing = if (!item.value.isNullOrBlank()) {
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
        showChevron = !item.destructive,
        destructive = item.destructive,
        onClick = item.onClick
    )
}
