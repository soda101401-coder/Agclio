package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.canRenderSwitch
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AgentControlText
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsNestedPopupContent
import ai.antigem.ui.designsystem.DsPopupBackHeader
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Only synthetic booleans and fully localized, collision-free option sets use application labels.
 * Avoid half-translated mixed-language rows (e.g. "高 | On (default)" or "Always Ask | 计划 | Auto"). */
internal fun acpControlText(context: Context, control: AgentControl): AgentControl {
    val quick = control.placement == AgentControlPlacement.QUICK
    if (control.type == AgentControlType.TOGGLE) {
        val title = if (quick) AgentControlText.localize(context, control).label else control.label
        return control.copy(label = title, choices = control.choices.map { choice ->
            choice.copy(label = context.getString(if (choice.id == "true") R.string.agclio_composer_on else R.string.agclio_ui_off))
        })
    }
    val display = AgentControlText.localize(context, control)
    val allChoicesLocalized = control.choices.isNotEmpty() &&
        control.choices.all { choice ->
            AgentControlText.choiceRes(control, choice) != null || choice.label.any { it.code > 127 }
        } &&
        display.choices.map { it.displayLabel }.distinct().size == control.choices.size
    return when (control.semantic) {
        AgentControlCategory.MODE, AgentControlCategory.PERMISSION -> control.copy(
            label = if (quick || control.id == "session/set_mode") display.label else control.label,
            choices = if (allChoicesLocalized) display.choices else control.choices,
        )
        AgentControlCategory.REASONING, AgentControlCategory.SPEED -> control.copy(
            label = if (quick) display.label else control.label,
            choices = if (allChoicesLocalized) display.choices else control.choices,
        )
        else -> control
    }
}

/** One anchored popup, the same native catalog and write path on both levels. */
@Composable
internal fun ComposerOptionPages(
    groups: List<ComposerOptionGroup>,
    modelId: String,
    scroll: ScrollState,
    interactive: Boolean,
    modifier: Modifier,
    main: @Composable ColumnScope.(@Composable () -> Unit) -> Unit,
) {
    val more = groups.filter { it.acp && it.advanced && it.options.isNotEmpty() }
    if (more.isEmpty()) {
        Column(modifier = modifier) { main {} }
        return
    }
    var opened by remember(modelId, more.first().sessionKey) { mutableStateOf(false) }
    BackHandler(enabled = interactive && opened) { opened = false }
    LaunchedEffect(opened, modelId, more.first().sessionKey) { scroll.scrollTo(0) }
    val title = stringResource(R.string.acp_composer_more)
    Column(modifier = modifier) {
        DsNestedPopupContent(targetState = opened, isForward = { from, to -> !from && to }) { secondary ->
            if (!secondary) {
                main {
                    DsActionItem(
                        text = { Text(title) },
                        trailingIcon = { Icon(DsRoundedIcons.Right, contentDescription = null) },
                        enabled = interactive,
                        onClick = { opened = true },
                    )
                    DsHairlineDivider()
                }
            } else {
                DsPopupBackHeader(title = title, onBack = { opened = false })
                more.forEachIndexed { index, group ->
                    key(modelId, group.id) {
                        if (index > 0) DsHairlineDivider()
                        AcpSessionOption(group)
                    }
                }
                DsSectionFooter(text = stringResource(R.string.acp_composer_scope))
            }
        }
    }
}

@Composable
private fun AcpSessionOption(group: ComposerOptionGroup) {
    val selected = group.options.firstOrNull { it.selected }
    val toggle = group.type.canRenderSwitch(selected?.id, group.options.map { it.id })
    val useVerticalList = !toggle && (group.options.size > 4 || group.options.any { it.label.length > 14 })
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(group.title, Modifier.weight(1f), style = AgclioDesign.typography.rowTitle)
            if (toggle) ControlSelector(group.options, Modifier, booleanToggle = true)
        }
        when {
            toggle -> Unit
            useVerticalList -> Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                group.options.forEach { option ->
                    DsActionItem(
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = option.label,
                                    style = AgclioDesign.typography.rowTitle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (option.description.isNotBlank()) {
                                    Text(
                                        text = option.description,
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        },
                        trailingIcon = if (option.selected) {
                            {
                                Icon(
                                    imageVector = DsRoundedIcons.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        } else null,
                        selected = option.selected,
                        onClick = { if (!option.selected) option.onSelect() }
                    )
                }
            }
            else -> ControlSelector(group.options, Modifier.fillMaxWidth())
        }
        if (selected == null) DsSectionFooter(text = stringResource(R.string.acp_composer_unconfirmed))
        if (!useVerticalList) {
            selected?.description?.takeIf { it.isNotBlank() }?.let { DsSectionFooter(text = it) }
        }
    }
}
