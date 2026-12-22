package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.data.agent.native.NativeInstructions
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource

private data class InstructionRowState(val exists: Boolean, val lineCount: Int)

/**
 * Native instruction files of one engine, listed only for engines that own them.
 *
 * The App never creates a second copy: engines without native instructions fall back to
 * the App global context instead, and [NativeInstructions.sources] decides which engine
 * is which.
 */
@Composable
fun NativeInstructionsSection(agent: AgentKind, workspace: String?) {
    if (!NativeInstructions.supports(agent)) {
        Text(
            text = stringResource(R.string.agclio_native_instruction_unsupported),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    if (AuthPreferences.isRemoteEndpoint()) {
        // 远端环境里引擎读的是远端文件，本机编辑不生效，直接不展示入口。
        Text(
            text = stringResource(R.string.agclio_native_instruction_remote),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val context = LocalContext.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    val project = remember(workspace) {
        workspace?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() }
    }
    val sources = remember(agent) { NativeInstructions.sources(agent) }
    var editing by remember { mutableStateOf<NativeInstructions.Source?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var states by remember { mutableStateOf<Map<String, InstructionRowState>>(emptyMap()) }

    val visible = sources.filter { it.scope == NativeInstructions.Scope.GLOBAL || project != null }

    LaunchedEffect(agent, project, refreshKey) {
        val scanned = buildMap {
            for (source in visible) {
                val target = AgyNativeConfigTarget(source.kind, workspace = project.takeIf { source.scope == NativeInstructions.Scope.PROJECT })
                val snap = runCatching { manager.inspect(target) }.getOrNull() ?: continue
                val trimmed = snap.text.trim()
                put(
                    source.label,
                    InstructionRowState(
                        exists = snap.exists && trimmed.isNotEmpty(),
                        lineCount = if (snap.exists && trimmed.isNotEmpty()) trimmed.lines().size else 0,
                    ),
                )
            }
        }
        states = scanned
    }

    val global = visible.filter { it.scope == NativeInstructions.Scope.GLOBAL }
    val projectSources = visible.filter { it.scope == NativeInstructions.Scope.PROJECT }
    if (global.isNotEmpty()) {
        SettingsSection(title = stringResource(R.string.agclio_native_instruction_global), footer = stringResource(R.string.agclio_native_instruction_global_footer)) {
            DsSettingsGroup(global.size) { index ->
                SourceRow(global[index], states) { editing = it }
            }
        }
    }
    if (projectSources.isNotEmpty()) {
        SettingsSection(title = stringResource(R.string.agclio_native_instruction_project), footer = project ?: stringResource(R.string.agclio_native_instruction_no_workspace)) {
            DsSettingsGroup(projectSources.size) { index ->
                SourceRow(projectSources[index], states) { editing = it }
            }
        }
    }

    editing?.let { source ->
        NativeContextFileEditor(
            label = source.displayTitle(),
            target = AgyNativeConfigTarget(
                source.kind,
                workspace = project.takeIf { source.scope == NativeInstructions.Scope.PROJECT },
            ),
            onDismiss = {
                editing = null
                refreshKey++
            },
        )
    }
}

@Composable
private fun SourceRow(
    source: NativeInstructions.Source,
    states: Map<String, InstructionRowState>,
    onOpen: (NativeInstructions.Source) -> Unit,
) {
    val state = states[source.label]
    DsSettingsRow(
        title = source.displayTitle(),
        subtitle = source.label,
        icon = DsRoundedIcons.File,
        trailing = state?.let { st ->
            {
                DsStatusPill(
                    label = if (st.exists) {
                        pluralStringResource(R.plurals.agclio_native_instruction_line_count, st.lineCount, st.lineCount)
                    } else {
                        stringResource(R.string.agclio_native_instruction_not_created)
                    },
                    tone = if (st.exists) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL,
                )
            }
        },
        showChevron = true,
        onClick = { onOpen(source) },
    )
}

@Composable
private fun NativeInstructions.Source.displayTitle(): String = when (kind) {
    AgyNativeConfigKind.AGENTS_MD -> stringResource(R.string.agclio_native_instruction_agy_global)
    AgyNativeConfigKind.GEMINI_MD -> stringResource(R.string.agclio_native_instruction_agy_rules)
    AgyNativeConfigKind.CLAUDE_USER_MD -> stringResource(R.string.agclio_native_instruction_claude_global)
    AgyNativeConfigKind.CLAUDE_USER_RULES -> stringResource(R.string.agclio_native_instruction_claude_rules)
    AgyNativeConfigKind.CODEX_USER_AGENTS -> stringResource(R.string.agclio_native_instruction_codex_global)
    AgyNativeConfigKind.CODEX_USER_OVERRIDE -> stringResource(R.string.agclio_native_instruction_codex_override)
    AgyNativeConfigKind.OPENCODE_USER_AGENTS -> stringResource(R.string.agclio_native_instruction_opencode_global)
    AgyNativeConfigKind.DSH_HOME_AGENTS -> stringResource(R.string.agclio_native_instruction_dsh_global)
    AgyNativeConfigKind.DSH_SHARED_AGENTS -> stringResource(R.string.agclio_native_instruction_shared_global)
    else -> pathHint
}
