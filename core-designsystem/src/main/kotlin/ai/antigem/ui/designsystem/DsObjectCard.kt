package ai.antigem.ui.designsystem

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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
    menuLabel: String = stringResource(R.string.agclio_shared_tool_ui_more_actions, title),
    menu: (@Composable ColumnScope.() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    var menuOpen by remember { mutableStateOf(false) }
    DsGroupedCard(
        modifier = modifier,
        containerColor = dsGroupedCardColor(),
        tactile = onClick != null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(PaddingValues(AgclioDesign.spacing.cardPadding)),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                if (leading != null) {
                    Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) { leading() }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = AgclioDesign.typography.rowTitle,
                        color = scheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    meta?.takeIf { it.isNotBlank() }?.let {
                        Text(
                            text = it,
                            style = AgclioDesign.typography.rowSubtitle,
                            color = scheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (checked != null) {
                    DsSwitch(
                        checked = checked,
                        modifier = Modifier.semantics { contentDescription = title },
                        onCheckedChange = { on -> onCheckedChange?.invoke(on) },
                        enabled = onCheckedChange != null,
                    )
                }
                if (menu != null) {
                    Box {
                        val trigger = ai.antigem.theme.rememberDsPopupTriggerState()
                        DsIconButton(
                            modifier = Modifier.dsPopupMenuTrigger(expanded = menuOpen, trigger = trigger,
                                onOpen = { menuOpen = true }),
                            icon = DsRoundedIcons.More,
                            label = menuLabel,
                            onClick = { menuOpen = true },
                        )
                        DsAnchoredPopup(expanded = menuOpen, onDismissRequest = { menuOpen = false }, trigger = trigger) {
                            CompositionLocalProvider(LocalActionSurfaceDismiss provides { menuOpen = false }) {
                                menu()
                            }
                        }
                    }
                }
            }
            footer?.let { it() }
        }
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
    icon: ImageVector = DsRoundedIcons.Warning,
    standalone: Boolean = true,
) {
    val row: @Composable (Modifier) -> Unit = { rowModifier ->
        DsSettingsRow(
            title = label,
            subtitle = detail,
            modifier = rowModifier,
            icon = icon,
            showChevron = true,
            destructive = true,
            enabled = enabled,
            onClick = onClick,
        )
    }
    if (standalone) {
        DsGroupedCard(modifier = modifier, containerColor = dsGroupedCardColor()) {
            row(Modifier)
        }
    } else {
        row(modifier)
    }
}
