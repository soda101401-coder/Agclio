package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyNativeTool
import ai.antigem.data.agent.agy.AgyNativeToolsManager
import ai.antigem.data.agent.agy.AgyNativeToolStatus
import ai.antigem.data.agent.agy.AgyToolProfile
import ai.antigem.ui.designsystem.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AgyNativeToolsPage(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val manager = remember(context) { AgyNativeToolsManager(context) }
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf<AgyNativeToolStatus?>(null) }
    var draft by remember { mutableStateOf(AgyToolProfile()) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var showAgents by remember { mutableStateOf(false) }

    fun perform(save: Boolean) {
        if (busy) return
        busy = true
        failed = false
        scope.launch {
            try {
                val next = if (save) manager.save(checkNotNull(current), draft) else manager.inspect()
                current = next
                draft = next.profile ?: AgyToolProfile()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
                // No stale controls after failed read/write or a runtime change.
                current = null
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(manager) { perform(false) }

    SettingsSubPage(title = stringResource(R.string.agy_native_tools_title), onBack = onDismiss,
        onSave = { perform(true) }, canSave = !busy && current != null && current?.profile != draft) {
        val state = current
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.agy_native_tools_profile),
                subtitle = stringResource(when {
                    state == null -> R.string.agy_native_tools_unknown
                    state.profile == null -> R.string.agy_native_tools_not_saved
                    state.discovered -> R.string.agy_native_tools_discovered
                    else -> R.string.agy_native_tools_not_discovered
                }),
                icon = DsRoundedIcons.Settings, trailing = {
                    DsIconButton(icon = DsRoundedIcons.Refresh, label = stringResource(R.string.shared_mcp_refresh),
                        onClick = { perform(false) })
                })
        }
        if (busy) DsLoadingRow(label = stringResource(R.string.shared_mcp_loading))
        if (failed) DsHintBanner(text = stringResource(R.string.agy_native_tools_failure), tone = DsStatusTone.DANGER)
        if (state != null) {
            DsSectionHeader(stringResource(R.string.agy_native_tools_allowlist))
            DsSettingsGroup(AgyNativeTool.entries.size + 1) { index ->
                val tool = AgyNativeTool.entries.getOrNull(index)
                if (tool == null) {
                    DsSettingsRow(title = "send_message", subtitle = stringResource(R.string.agy_native_tools_retained),
                        trailing = { DsSwitch(checked = true, enabled = false, onCheckedChange = {}) })
                } else {
                    val title = stringResource(when (tool) {
                        AgyNativeTool.READ -> R.string.agy_native_tools_read
                        AgyNativeTool.SEARCH -> R.string.agy_native_tools_search
                        AgyNativeTool.FIND -> R.string.agy_native_tools_find
                        AgyNativeTool.EDIT -> R.string.agy_native_tools_edit
                        AgyNativeTool.SHELL -> R.string.agy_native_tools_shell
                    })
                    DsSettingsRow(title = title, subtitle = tool.nativeName, trailing = {
                        DsSwitch(checked = tool in draft.tools, enabled = !busy, onCheckedChange = { next ->
                            draft = draft.copy(tools = if (next) draft.tools + tool else draft.tools - tool)
                        })
                    })
                }
            }
            DsSectionHeader(stringResource(R.string.settings_section_extensions_title))
            DsSettingsGroup(2) { index ->
                if (index == 0) DsSettingsRow(title = stringResource(R.string.agy_native_tools_mcp), trailing = {
                    DsSwitch(checked = draft.inheritMcp, enabled = !busy, onCheckedChange = { draft = draft.copy(inheritMcp = it) })
                })
                else DsSettingsRow(title = stringResource(R.string.agy_native_tools_customizations), trailing = {
                    DsSwitch(checked = draft.inheritCustomizations, enabled = !busy,
                        onCheckedChange = { draft = draft.copy(inheritCustomizations = it) })
                })
            }
            if (state.discovered) DsSettingsGroup(1) {
                DsSettingsRow(title = stringResource(R.string.agy_native_tools_copy_command),
                    subtitle = "agy --agent " + AgyToolProfile.NAME, icon = DsRoundedIcons.Terminal,
                    onClick = {
                        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("AGY", "agy --agent " + AgyToolProfile.NAME))
                    })
            }
            DsSettingsGroup(1) {
                DsSettingsRow(title = stringResource(R.string.agy_native_tools_agents), icon = DsRoundedIcons.About,
                    expanded = showAgents, onClick = { showAgents = !showAgents })
            }
            DsExpandableContent(expanded = showAgents) {
                Text(state.nativeAgents)
            }
            Hint(stringResource(R.string.agy_native_tools_scope))
        }
    }
}
