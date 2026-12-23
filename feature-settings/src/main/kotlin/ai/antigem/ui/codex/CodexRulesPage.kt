package ai.antigem.ui.codex
import ai.antigem.ui.settings.SettingsPageBody

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.rememberSettingsOperation
import ai.antigem.ui.settings.SettingsDesign
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch

@Composable
internal fun CodexRulesPage(backend: CodexSessionFacade) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var inventory by remember(backend) { mutableStateOf<CodexSessionFacade.NativeRuleInventory?>(null) }
    var selected by remember(backend) { mutableStateOf<CodexSessionFacade.NativeRuleFile?>(null) }
    var content by remember(backend) { mutableStateOf<String?>(null) }
    var arguments by remember(backend) { mutableStateOf("") }
    var result by remember(backend) { mutableStateOf<CodexSessionFacade.NativeRuleEvaluation?>(null) }
    val pageOperation = rememberSettingsOperation(backend)
    val busy by pageOperation.busy
    var error by remember(backend) { mutableStateOf<String?>(null) }

    fun operation(action: suspend () -> Unit) {
        scope.launch { pageOperation.run { error = null; action() } }
    }
    suspend fun refresh() {
        selected = null
        content = null
        result = null
        backend.nativeRuleFiles().onSuccess { inventory = it }
            .onFailure { inventory = null; error = it.message ?: resources.getString(R.string.codex_rules_load_failed) }
    }
    LaunchedEffect(backend) { pageOperation.run { error = null; refresh() } }
    SettingsPageBody {
        val ruleFiles = inventory?.files.orEmpty()
        val snapshot = inventory
        val hasStatusCard = error != null ||
            snapshot?.truncated == true ||
            snapshot?.diagnostics?.isNotEmpty() == true ||
            (!busy && snapshot?.files?.isEmpty() == true)
        SettingsSection(
            footer = stringResource(R.string.codex_rules_footer)
        ) {
            if (hasStatusCard) {
                SettingsContentCard {
                    error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    snapshot?.let { current ->
                        if (current.truncated) Text(stringResource(R.string.codex_rules_truncated), style = AgclioDesign.typography.rowSubtitle)
                        if (!busy && current.files.isEmpty()) DsEmptyState(icon = DsRoundedIcons.File, title = stringResource(R.string.codex_rules_empty), kind = DsEmptyStateKind.INLINE)
                        current.diagnostics.forEach { Text(it, style = AgclioDesign.typography.rowSubtitle) }
                    }
                }
            }
            if (ruleFiles.isNotEmpty()) {
                ai.antigem.ui.designsystem.DsSettingsGroup(ruleFiles.size) { idx ->
                    val file = ruleFiles[idx]
                    ai.antigem.ui.designsystem.DsSettingsRow(
                        title = file.path.substringAfterLast('/'),
                        subtitle = when (file.layer.lowercase()) {
                            "user" -> stringResource(R.string.codex_rules_user)
                            "project" -> stringResource(R.string.codex_rules_project)
                            "managed" -> stringResource(R.string.codex_rules_managed)
                            else -> file.layer
                        } + " · " + file.path,
                        showChevron = true,
                        enabled = !busy,
                        onClick = {
                            operation {
                                selected = file; content = null; result = null
                                backend.nativeRuleText(file).onSuccess { content = it }
                                    .onFailure { error = it.message ?: resources.getString(R.string.codex_rules_read_failed) }
                            }
                        }
                    )
                }
            }
        }
        selected?.let { file ->
            SettingsContentCard {
                Text(file.path, style = AgclioDesign.typography.rowTitle)
                content?.let { value -> SelectionContainer { Text(value) } }
                DsTextField(value = arguments, onValueChange = { arguments = it; result = null },
                    label = stringResource(R.string.codex_rules_arguments), placeholder = "git\nstatus",
                    singleLine = false, minLines = 3, enabled = !busy)
                DsButton(text = stringResource(R.string.codex_rules_evaluate), kind = DsButtonKind.PRIMARY, modifier = Modifier.fillMaxWidth(),
                    enabled = !busy && content != null &&
                    arguments.lineSequence().any { it.isNotBlank() }, onClick = { operation {
                        result = null
                        val snapshot = content ?: return@operation
                        backend.evaluateNativeRule(file, snapshot, arguments.lines().filter { it.isNotEmpty() })
                            .onSuccess { result = it }.onFailure { error = it.message ?: resources.getString(R.string.codex_rules_check_failed) }
                    } })
                result?.let {
                    Text(when (it.decision) {
                        "allow" -> stringResource(R.string.codex_rules_allow)
                        "prompt" -> stringResource(R.string.codex_rules_prompt)
                        "forbidden" -> stringResource(R.string.codex_rules_forbidden)
                        null -> stringResource(R.string.codex_rules_no_match)
                        else -> it.decision.orEmpty()
                    }, style = AgclioDesign.typography.rowTitle)
                    SelectionContainer { Text(it.matches, style = AgclioDesign.typography.rowSubtitle) }
                }
            }
        }
    }
}
