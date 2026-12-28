package com.agclio.ui.settings

import com.agclio.core.resources.R
import com.agclio.data.context.GlobalContext
import com.agclio.data.render.RenderBundle
import com.agclio.data.render.RenderComponent
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSettingsSubPage
import com.agclio.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp

/**
 * Settings → Chat → Content rendering:
 * Agent format hints and the built-in chemistry renderer.
 */
@Composable
fun StemRenderingScreen() {
    val context = LocalContext.current
    remember { RenderBundle.init(context) }
    val active by RenderBundle.active.collectAsStateWithLifecycle()
    val tellAgents by RenderBundle.tellAgents.collectAsStateWithLifecycle()
    var showPrompt by remember { mutableStateOf(false) }

    val components = remember {
        listOf(
            RenderComponent.A2UI,
            RenderComponent.MERMAID,
            RenderComponent.INTERACTIVE_UI,
            RenderComponent.CHEM
        )
    }

    DsSettingsSubPage {
        // Master toggle + live injected prompt preview
        DsSettingsGroup(2) { index ->
            if (index == 0) {
                DsSettingsRow(
                    title = stringResource(R.string.agclio_chat_render_prompt),
                    trailing = { DsSwitch(tellAgents, { RenderBundle.setTellAgents(it) }) },
                    onClick = { RenderBundle.setTellAgents(!tellAgents) }
                )
            } else {
                Column {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_chat_view_prompt),
                        expanded = showPrompt,
                        onClick = { showPrompt = !showPrompt }
                    )
                    DsExpandableContent(expanded = showPrompt) {
                        val text = remember(active, tellAgents) {
                            if (!tellAgents) ""
                            else RenderBundle.promptSection(canReadFiles = GlobalContext.canReadAppFiles).orEmpty()
                        }
                        SelectionContainer {
                            Text(
                                text.ifBlank { stringResource(R.string.agclio_chat_no_prompt) },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                modifier = Modifier.fillMaxWidth().padding(AgclioDesign.spacing.md)
                            )
                        }
                    }
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.render_section_general))
            DsSettingsGroup(components.size) { index ->
                val c = components[index]
                val enabled = tellAgents || c == RenderComponent.CHEM
                DsSettingsRow(
                    title = stringResource(c.zhTitleRes),
                    enabled = enabled,
                    trailing = {
                        DsSwitch(
                            checked = c in active,
                            onCheckedChange = { RenderBundle.setEnabled(c, it) },
                            enabled = enabled
                        )
                    },
                    onClick = { if (enabled) RenderBundle.setEnabled(c, c !in active) }
                )
            }
            DsSectionFooter(text = stringResource(R.string.agclio_chat_render_scope))
        }
    }
}

private val RenderComponent.zhTitleRes: Int
    get() = when (this) {
        RenderComponent.A2UI -> R.string.review_ui_stem_a2ui_title
        RenderComponent.MERMAID -> R.string.review_ui_stem_mermaid_title
        RenderComponent.INTERACTIVE_UI -> R.string.review_ui_stem_interactive_ui_title
        RenderComponent.CHEM -> R.string.review_ui_stem_chem_title
    }
