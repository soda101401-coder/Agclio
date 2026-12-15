package ai.antigem.ui.codex
import ai.antigem.ui.settings.SettingsPageBody

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexChatBackend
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun CodexHooksPage(backend: CodexChatBackend) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var inventory by remember(backend) { mutableStateOf<CodexChatBackend.NativeHooks?>(null) }
    val pageOperation = rememberSettingsOperation(backend)
    val busy by pageOperation.busy
    var error by remember(backend) { mutableStateOf<String?>(null) }
    var review by remember(backend) { mutableStateOf<CodexChatBackend.NativeHook?>(null) }

    suspend fun reload() {
        error = null
        backend.nativeHooks().onSuccess { inventory = it }.onFailure {
            inventory = null
            error = it.message ?: resources.getString(R.string.codex_hooks_load_failed)
        }
    }
    fun mutate(action: suspend () -> Result<Unit>) {
        scope.launch {
            pageOperation.run {
                action().onSuccess { reload() }.onFailure { error = it.message ?: resources.getString(R.string.codex_hooks_update_failed) }
            }
        }
    }
    LaunchedEffect(backend) { pageOperation.run { reload() } }
    SettingsPageBody {
        val hasStatusCard = error != null ||
            inventory?.diagnostics?.isNotEmpty() == true ||
            (!busy && inventory?.hooks?.isEmpty() == true)
        SettingsSection(
            footer = stringResource(R.string.codex_hooks_footer)
        ) {
            if (hasStatusCard) {
                SettingsContentCard {
                    error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    inventory?.diagnostics?.forEach { Text(it, style = AgclioDesign.typography.rowSubtitle) }
                    if (!busy && inventory?.hooks?.isEmpty() == true) {
                        DsEmptyState(icon = DsRoundedIcons.Code, title = stringResource(R.string.codex_hooks_empty), kind = DsEmptyStateKind.INLINE)
                    }
                }
            }
            inventory?.hooks?.forEach { hook ->
            SettingsContentCard {
                Text(when (hook.event) {
                    "PreToolUse" -> stringResource(R.string.codex_hooks_before_tool)
                    "PostToolUse" -> stringResource(R.string.codex_hooks_after_tool)
                    "SessionStart" -> stringResource(R.string.codex_hooks_session_start)
                    "Stop" -> stringResource(R.string.codex_hooks_turn_end)
                    "PreInvocation" -> stringResource(R.string.codex_hooks_before_model)
                    "PostInvocation" -> stringResource(R.string.codex_hooks_after_model)
                    else -> hook.event
                }, style = AgclioDesign.typography.rowTitle)
                Text(listOf(hook.source, hook.handlerType, when (hook.trustStatus) {
                    "trusted" -> stringResource(R.string.codex_hooks_trusted)
                    "managed" -> stringResource(R.string.codex_hooks_managed)
                    "modified" -> stringResource(R.string.codex_hooks_modified)
                    "untrusted" -> stringResource(R.string.codex_hooks_untrusted)
                    else -> hook.trustStatus
                }).filter { it.isNotBlank() }.joinToString(" · "), style = AgclioDesign.typography.rowSubtitle)
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(hook.sourcePath, style = AgclioDesign.typography.rowSubtitle)
                        if (hook.cwd.isNotBlank()) Text(hook.cwd, style = AgclioDesign.typography.rowSubtitle)
                        hook.matcher?.let { Text(stringResource(R.string.codex_hooks_match, it), style = AgclioDesign.typography.rowSubtitle) }
                        hook.timeoutSec?.let { Text(stringResource(R.string.codex_hooks_timeout, it), style = AgclioDesign.typography.rowSubtitle) }
                        hook.handler?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                val enabled = hook.enabled
                val mutable = !hook.managed && !hook.currentHash.isNullOrBlank()
                val canReview = mutable && hook.source != "plugin" && hook.handlerType == "command" &&
                    !hook.handler.isNullOrBlank() && hook.trustStatus in setOf("untrusted", "modified")
                val toggleLabel = when (enabled) { true -> stringResource(R.string.agclio_codex_settings_disable); false -> stringResource(R.string.agclio_codex_settings_enable); null -> stringResource(R.string.codex_hooks_unknown) }
                if (canReview) {
                    DsJoinedActionPair(
                        first = DsAction(
                            label = toggleLabel,
                            enabled = !busy && mutable && enabled != null,
                            onClick = { if (enabled != null) mutate { backend.setNativeHookEnabled(hook, !enabled) } }
                        ),
                        second = DsAction(
                            label = stringResource(R.string.codex_hooks_review),
                            enabled = !busy,
                            onClick = { review = hook }
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    DsButton(
                        text = toggleLabel,
                        kind = DsButtonKind.SECONDARY,
                        enabled = !busy && mutable && enabled != null,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { if (enabled != null) mutate { backend.setNativeHookEnabled(hook, !enabled) } }
                    )
                }
                if (hook.trustStatus in setOf("untrusted", "modified") &&
                    (hook.source == "plugin" || hook.handlerType != "command")) {
                    Text(stringResource(R.string.codex_hooks_review_in_tui), style = AgclioDesign.typography.rowSubtitle)
                }
            }
            }
        }
    }
    review?.let { hook ->
        DsConfirmDialog(title = stringResource(R.string.codex_hooks_trust_title), confirmLabel = stringResource(R.string.codex_hooks_trust_confirm), dismissLabel = stringResource(android.R.string.cancel),
            message = stringResource(R.string.codex_hooks_trust_message),
            confirmEnabled = !busy, onConfirm = {
                review = null
                mutate { backend.trustNativeHook(hook) }
            }, onDismiss = { review = null }) {
            SelectionContainer {
                Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                    Text(hook.sourcePath, style = AgclioDesign.typography.rowSubtitle)
                    Text(hook.handler.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
