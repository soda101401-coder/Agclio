package ai.antigem.ui.settings

import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarkSpec
import ai.antigem.ui.designsystem.SettingsRowItem as DsMenuItem
import ai.antigem.ui.designsystem.SettingsRowList as DsMenuList
import ai.antigem.ui.designsystem.SettingsRowGroup as DsMenuGroup
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

/** Settings-specific metadata; visual layout belongs to the shared design system. */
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

private fun SettingsRowItem.toMenuItem(): DsMenuItem {
    val mark = brandMark
    val leading: (@Composable () -> Unit)? = if (mark != null) {
        { BrandLogo(spec = mark, size = 22.dp, tone = BrandLogoTone.BrandColor) }
    } else null
    return DsMenuItem(
        icon = icon,
        tint = tint,
        title = title,
        value = value,
        valueColor = valueColor,
        subtitle = subtitle,
        destructive = destructive,
        useBrandTint = useBrandTint,
        neutralizeUnbranded = true,
        leading = leading,
        onClick = onClick
    )
}

@Composable
fun SettingsRowList(
    groups: List<List<SettingsRowItem>>,
    cardBg: Color,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState()
) {
    DsMenuList(
        groups = groups.map { group -> group.map { it.toMenuItem() } },
        cardBg = cardBg,
        modifier = modifier,
        scrollState = scrollState
    )
}

@Composable
fun SettingsRowGroup(items: List<SettingsRowItem>, cardBg: Color) {
    DsMenuGroup(items = items.map { it.toMenuItem() }, cardBg = cardBg)
}
