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
import androidx.compose.material3.Icon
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
import androidx.compose.ui.unit.dp

/** Only synthetic booleans and confirmed semantics use application labels.
 * A mode called Ask, Code or Architect is not necessarily a permission preset. */
internal fun acpControlText(context: Context, control: AgentControl): AgentControl {
    val quick = control.placement == AgentControlPlacement.QUICK
    if (control.type == AgentControlType.TOGGLE) {
        val title = if (quick) AgentControlText.localize(context, control).label else control.label
        return control.copy(label = title, choices = control.choices.map { choice ->
            choice.copy(label = context.getString(if (choice.id == "true") R.string.agclio_composer_on else R.string.agclio_ui_off))
        })
    }
    if (!quick && control.id != "session/set_mode") return control
    val display = AgentControlText.localize(context, control)
    return when (control.semantic) {
        AgentControlCategory.MODE -> control.copy(
            label = display.label,
            choices = control.choices.mapIndexed { index, choice ->
                if (choice.label.lowercase() in setOf("plan", "build", "default")) display.choices[index] else choice
            },
        )
        AgentControlCategory.REASONING, AgentControlCategory.SPEED ->
            if (display.choices.map { it.displayLabel }.distinct().size == control.choices.size) display else control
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
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(group.title, Modifier.weight(1f), style = AgclioDesign.typography.rowTitle)
            if (toggle) ControlSelector(group.options, Modifier, booleanToggle = true)
        }
        if (!toggle) ControlSelector(group.options, Modifier.fillMaxWidth())
        if (selected == null) DsSectionFooter(text = stringResource(R.string.acp_composer_unconfirmed))
        selected?.description?.takeIf { it.isNotBlank() }?.let { DsSectionFooter(text = it) }
    }
}
