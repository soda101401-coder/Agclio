package ai.antigem.ui.designsystem

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.theme.AntiGemDesign

/**
 * One row of a settings list: an icon in a soft colored square, the title, an optional short value on the right
 * (with a status dot when [valueColor] is set) and a chevron. No description: the title says what it is.
 */
class SettingsRowItem(
    val icon: ImageVector,
    val tint: Color,
    val title: String,
    val value: String? = null,
    val valueColor: Color? = null,
    val onClick: () -> Unit
)

/** A page of settings rows: rounded groups (no titles) like a phone's settings app; empty groups are skipped. */
@Composable
fun SettingsRowList(
    groups: List<List<SettingsRowItem>>,
    cardBg: Color,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState()
) {
    // iOS-style bounce, also when the page is short and cannot scroll
    Column(
        modifier.fillMaxSize()
            .bouncyVerticalScroll(scrollState)
            .padding(horizontal = AntiGemDesign.spacing.screenHorizontal, vertical = AntiGemDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
    ) {
        groups.filter { it.isNotEmpty() }.forEach { SettingsRowGroup(it, cardBg) }
    }
}

/** Rows in one rounded group delegating to V1 [DsSettingsGroup] + [DsSettingsRow]. */
@Composable
fun SettingsRowGroup(items: List<SettingsRowItem>, cardBg: Color) {
    DsSettingsGroup(count = items.size, containerColor = cardBg) { index ->
        SettingsRow(items[index])
    }
}

@Composable
private fun SettingsRow(item: SettingsRowItem) {
    val colors = MaterialTheme.colorScheme
    DsSettingsRow(
        title = item.title,
        leading = {
            Icon(item.icon, contentDescription = null,
                tint = if (DsRoundedIcons.contains(item.icon)) DsRoundedIcons.foreground() else item.tint,
                modifier = Modifier.size(if (DsRoundedIcons.contains(item.icon)) DsRoundedIcons.settingsSize else 22.dp))
        },
        trailing = if (!item.value.isNullOrBlank()) {
            {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (item.valueColor != null) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(item.valueColor))
                        Spacer(Modifier.width(5.dp))
                    }
                    Text(
                        item.value,
                        style = AntiGemDesign.typography.rowSubtitle,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 150.dp)
                    )
                }
            }
        } else null,
        showChevron = true,
        onClick = item.onClick
    )
}
