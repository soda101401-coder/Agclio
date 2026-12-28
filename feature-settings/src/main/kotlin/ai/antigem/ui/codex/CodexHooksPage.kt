package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.rememberSettingsOperation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun CodexHooksPage(backend: CodexSessionFacade) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var inventory by remember(backend) { mutableStateOf<CodexSessionFacade.NativeHooks?>(null) }
    val pageOperation = rememberSettingsOperation(backend)
    val busy by pageOperation.busy
    var error by remember(backend) { mutableStateOf<String?>(null) }
    var review by remember(backend) { mutableStateOf<CodexSessionFacade.NativeHook?>(null) }
    var inspecting by remember(backend) { mutableStateOf<CodexSessionFacade.NativeHook?>(null) }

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

    @Composable
    fun hookEventLabel(event: String): String = when (event) {
        "PreToolUse" -> stringResource(R.string.codex_hooks_before_tool)
        "PostToolUse" -> stringResource(R.string.codex_hooks_after_tool)
        "SessionStart" -> stringResource(R.string.codex_hooks_session_start)
        "Stop" -> stringResource(R.string.codex_hooks_turn_end)
        "PreInvocation" -> stringResource(R.string.codex_hooks_before_model)
        "PostInvocation" -> stringResource(R.string.codex_hooks_after_model)
        else -> event
    }

    @Composable
    fun hookTrustLabel(trustStatus: String): String = when (trustStatus) {
        "trusted" -> stringResource(R.string.codex_hooks_trusted)
        "managed" -> stringResource(R.string.codex_hooks_managed)
        "modified" -> stringResource(R.string.codex_hooks_modified)
        "untrusted" -> stringResource(R.string.codex_hooks_untrusted)
        else -> trustStatus
    }

    SettingsPageBody {
        val hooks = inventory?.hooks.orEmpty()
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
            if (hooks.isNotEmpty()) {
                DsSettingsGroup(count = hooks.size) { idx ->
                    val hook = hooks[idx]
                    val enabled = hook.enabled
                    val mutable = !hook.managed && !hook.currentHash.isNullOrBlank()
                    val canReview = mutable && hook.source != "plugin" && hook.handlerType == "command" &&
                        !hook.handler.isNullOrBlank() && hook.trustStatus in setOf("untrusted", "modified")
                    val metaLine = listOf(
                        hook.source,
                        hook.handlerType,
                        hookTrustLabel(hook.trustStatus)
                    ).filter { it.isNotBlank() }.joinToString(" · ")
                    val handlerPreview = hook.handler?.trim()?.takeIf { it.isNotEmpty() }
                    val subtitleText = listOfNotNull(
                        metaLine.takeIf { it.isNotBlank() },
                        handlerPreview ?: hook.sourcePath.takeIf { it.isNotBlank() }
                    ).joinToString("\n")
                    Column(modifier = Modifier.fillMaxWidth()) {
                        DsSettingsRow(
                            title = hookEventLabel(hook.event),
                            subtitle = subtitleText,
                            onClick = { inspecting = hook },
                            trailing = if (mutable && enabled != null) {
                                {
                                    DsSwitch(
                                        checked = enabled,
                                        enabled = !busy,
                                        onCheckedChange = { mutate { backend.setNativeHookEnabled(hook, it) } }
                                    )
                                }
                            } else null,
                            showChevron = !(mutable && enabled != null)
                        )
                        if (canReview) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                            ) {
                                DsButton(
                                    text = stringResource(R.string.codex_hooks_review),
                                    kind = DsButtonKind.SECONDARY,
                                    enabled = !busy,
                                    minHeight = 36.dp,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = { review = hook }
                                )
                            }
                        } else if (hook.trustStatus in setOf("untrusted", "modified") &&
                            (hook.source == "plugin" || hook.handlerType != "command")
                        ) {
                            Text(
                                text = stringResource(R.string.codex_hooks_review_in_tui),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    inspecting?.let { hook ->
        val enabled = hook.enabled
        val mutable = !hook.managed && !hook.currentHash.isNullOrBlank()
        val canReview = mutable && hook.source != "plugin" && hook.handlerType == "command" &&
            !hook.handler.isNullOrBlank() && hook.trustStatus in setOf("untrusted", "modified")
        DsConfirmDialog(
            title = hookEventLabel(hook.event),
            confirmLabel = when {
                canReview -> stringResource(R.string.codex_hooks_review)
                mutable && enabled != null -> stringResource(
                    if (enabled) R.string.agclio_codex_settings_disable
                    else R.string.agclio_codex_settings_enable
                )
                else -> stringResource(android.R.string.ok)
            },
            dismissLabel = stringResource(android.R.string.cancel),
            confirmEnabled = !busy,
            onConfirm = {
                inspecting = null
                when {
                    canReview -> review = hook
                    mutable && enabled != null -> mutate { backend.setNativeHookEnabled(hook, !enabled) }
                }
            },
            onDismiss = { inspecting = null }
        ) {
            SelectionContainer {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Text(
                        listOf(hook.source, hook.handlerType, hookTrustLabel(hook.trustStatus))
                            .filter { it.isNotBlank() }
                            .joinToString(" · "),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (hook.sourcePath.isNotBlank()) {
                        Text(hook.sourcePath, style = AgclioDesign.typography.codeInline)
                    }
                    if (hook.cwd.isNotBlank()) {
                        Text(hook.cwd, style = AgclioDesign.typography.rowSubtitle)
                    }
                    hook.matcher?.let {
                        Text(stringResource(R.string.codex_hooks_match, it), style = AgclioDesign.typography.rowSubtitle)
                    }
                    hook.timeoutSec?.let {
                        Text(stringResource(R.string.codex_hooks_timeout, it), style = AgclioDesign.typography.rowSubtitle)
                    }
                    hook.handler?.takeIf { it.isNotBlank() }?.let { source ->
                        DsHairlineDivider(Modifier.padding(vertical = 4.dp))
                        Text(source, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }

    review?.let { hook ->
        DsConfirmDialog(
            title = stringResource(R.string.codex_hooks_trust_title),
            confirmLabel = stringResource(R.string.codex_hooks_trust_confirm),
            dismissLabel = stringResource(android.R.string.cancel),
            message = stringResource(R.string.codex_hooks_trust_message),
            confirmEnabled = !busy,
            onConfirm = {
                review = null
                mutate { backend.trustNativeHook(hook) }
            },
            onDismiss = { review = null }
        ) {
            SelectionContainer {
                Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                    Text(hook.sourcePath, style = AgclioDesign.typography.rowSubtitle)
                    Text(hook.handler.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}
