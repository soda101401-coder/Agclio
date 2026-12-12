package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * The single public shape for one settable object (provider, plugin, server).
 *
 * The row carries identity, real state and at most one switch; every other action belongs to the
 * overflow menu, so a page never ends up with three equal buttons inside a card.
 *
 * @param meta secondary line(s): id, counts, state text. Two lines maximum.
 * @param menu supply menu items; the ⋯ button only appears when this is non-null.
 */
@Composable
fun DsObjectCard(
    title: String,
    modifier: Modifier = Modifier,
    meta: String? = null,
    leading: (@Composable () -> Unit)? = null,
    checked: Boolean? = null,
    onCheckedChange: ((Boolean) -> Unit)? = null,
    menuLabel: String = "更多操作",
    menu: (@Composable ColumnScope.() -> Unit)? = null,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    var menuOpen by remember { mutableStateOf(false) }
    DsCard(
        modifier = modifier,
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(
            horizontal = AgclioDesign.spacing.md,
            vertical = AgclioDesign.spacing.md,
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            if (leading != null) {
                Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) { leading() }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                meta?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (checked != null) {
                DsSwitch(
                    checked = checked,
                    onCheckedChange = { on -> onCheckedChange?.invoke(on) },
                    enabled = onCheckedChange != null,
                )
            }
            if (menu != null) {
                Box {
                    DsIconButton(
                        icon = DsRoundedIcons.More,
                        label = menuLabel,
                        onClick = { menuOpen = true },
                    )
                    DsAnchoredPopup(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        CompositionLocalProvider(LocalActionSurfaceInteractive provides true) {
                            menu()
                        }
                    }
                }
            }
        }
        footer?.let { it() }
    }
}

/** Destruction lives on its own row at the end of a page, never next to a routine action. */
@Composable
fun DsDangerRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val secondary = if (enabled) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled)
    val error = if (enabled) colors.error else secondary
    DsCard(modifier = modifier, containerColor = dsGroupedCardColor()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, onClick = onClick),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            Icon(
                imageVector = DsRoundedIcons.Warning,
                contentDescription = null,
                tint = error,
                modifier = Modifier.size(AgclioDesign.iconSizes.md),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = error,
                modifier = Modifier.weight(1f),
            )
            detail?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelSmall,
                    color = secondary,
                )
            }
            Icon(
                imageVector = DsRoundedIcons.Right,
                contentDescription = null,
                tint = secondary,
                modifier = Modifier.size(AgclioDesign.iconSizes.md),
            )
        }
    }
}
