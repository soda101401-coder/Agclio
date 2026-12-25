package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsEmptyState

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import ai.antigem.data.context.GlobalContext
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigSnapshot
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.data.agent.agy.OpenCodeInstructionField
import ai.antigem.data.agent.agy.nativeOpenCodeInstructionFields
import ai.antigem.data.agent.agy.editNativeOpenCodeInstruction
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.data.memory.NativeGlobalContextPublisher
import ai.antigem.data.memory.NativeGlobalContextTarget
import ai.antigem.data.memory.NativeGlobalContextObservation
import ai.antigem.data.memory.NativeGlobalContextState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.bouncyVerticalScroll
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.DsAnimatedSelectionCheck
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Settings → Agents → Global context: the app's editable built-in context and the user's own
 * entries, each sent in the first message of a chat or with every message.
 */
@Composable
fun GlobalContextScreen(codex: ai.antigem.data.agent.codex.CodexSessionFacade? = null) {
    val builtInOn by GlobalContext.builtInEnabled.collectAsStateWithLifecycle()
    val entries by GlobalContext.entries.collectAsStateWithLifecycle()
    var showBuiltIn by remember { mutableStateOf(false) }
    var showDeliveryPreview by remember { mutableStateOf(false) }
    var nativeFile by remember { mutableStateOf<Pair<String, AgyNativeConfigTarget>?>(null) }
    var editing by remember { mutableStateOf<GlobalContext.Entry?>(null) }
    var nativePage by remember { mutableStateOf(false) }
    var codexConfig by remember { mutableStateOf(false) }
    if (codexConfig && codex != null) {
        CodexInstructionSettingsPage(codex, onDismiss = { codexConfig = false })
        return
    }
    if (nativePage) {
        NativeGlobalContextPage(onBack = { nativePage = false })
        return
    }
    DsSettingsSubPage {
        DsSettingsGroup(3) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.global_context_screen_built_in_context),
                    subtitle = GlobalContext.runtimeDisplayName.takeIf { it.isNotBlank() },
                    trailing = { DsSwitch(builtInOn, { GlobalContext.setBuiltInEnabled(it) }) }
                )
                2 -> DsSettingsRow(title = stringResource(R.string.agclio_context_ui_injection_title),
                    subtitle = stringResource(R.string.agclio_context_ui_injection_subtitle),
                    icon = DsRoundedIcons.Context, showChevron = true,
                    onClick = { showDeliveryPreview = true })
                1 -> Column {
                    DsSettingsRow(
                        title = stringResource(R.string.agclio_chat_view_prompt),
                        icon = DsRoundedIcons.File,
                        showChevron = true,
                        onClick = { showBuiltIn = true }
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(
                title = stringResource(R.string.agclio_chat_custom_context),
                subtitle = stringResource(R.string.agclio_context_ui_global_scope),
                trailingAction = {
                    DsIconButton(
                        icon = DsRoundedIcons.Add,
                        label = stringResource(R.string.browser_screen_add),
                        onClick = { editing = GlobalContext.Entry(title = "", text = "") },
                    )
                }
            )
            val globalEntries = remember(entries) { entries.filter { !it.isProjectScoped && !it.isTargetScoped } }
            if (globalEntries.isEmpty()) {
                DsEmptyState(icon = DsRoundedIcons.Context, title = stringResource(R.string.agclio_chat_no_context))
            } else {
                DsSettingsGroup(globalEntries.size) { index ->
                    val e = globalEntries[index]
                    val scopeLabel = when {
                        e.targetModels.isNotEmpty() -> stringResource(R.string.agclio_context_ui_model_target, e.targetModels.joinToString(", "))
                        e.targetAgents.isNotEmpty() -> e.targetAgents.joinToString(" / ") { code ->
                            when (code.uppercase()) {
                                "AGY" -> "Antigravity"
                                "CLAUDE" -> "Claude Code"
                                "CODEX" -> "Codex"
                                "OPENCODE" -> "OpenCode"
                                "DSH" -> "DeepSeek Harness"
                                else -> code
                            }
                        }
                        else -> stringResource(R.string.agclio_context_ui_all_agents)
                    }
                    val freqLabel = when (e.frequency) {
                        ai.antigem.data.session.ContextFrequency.EVERY_TURN -> stringResource(R.string.agclio_chat_every_message)
                        ai.antigem.data.session.ContextFrequency.MANUAL -> stringResource(R.string.agclio_chat_manual_message)
                        ai.antigem.data.session.ContextFrequency.FIRST_TURN -> stringResource(R.string.agclio_chat_first_message)
                    }
                    DsSettingsRow(
                        title = e.title.ifBlank { stringResource(R.string.agclio_chat_untitled) },
                        subtitle = "$scopeLabel · $freqLabel",
                        trailing = { DsSwitch(e.enabled, { GlobalContext.upsert(e.copy(enabled = it)) }) },
                        showChevron = true,
                        onClick = { editing = e }
                    )
                }
            }
        }
    }

    if (showBuiltIn) BuiltInContextEditor(onDismiss = { showBuiltIn = false })
    if (showDeliveryPreview) DeliveryContextPreview(onDismiss = { showDeliveryPreview = false })
    nativeFile?.let { (label, target) ->
        NativeContextFileEditor(label, target, onDismiss = { nativeFile = null })
    }

    editing?.let { e ->
        EntryEditor(
            entry = e,
            isNew = entries.none { it.id == e.id },
            onSave = { GlobalContext.upsert(it); editing = null },
            onDelete = { GlobalContext.delete(e.id); editing = null },
            onDismiss = { editing = null }
        )
    }
}


@Composable
private fun DeliveryContextPreview(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    // Subscribe to the actual composition inputs; this preview does not mark a chat as having received context.
    val enabled by GlobalContext.builtInEnabled.collectAsStateWithLifecycle()
    val template by GlobalContext.builtInTemplate.collectAsStateWithLifecycle()
    val entries by GlobalContext.entries.collectAsStateWithLifecycle()
    val active by ai.antigem.data.render.RenderBundle.active.collectAsStateWithLifecycle()
    val tellAgents by ai.antigem.data.render.RenderBundle.tellAgents.collectAsStateWithLifecycle()
    val preview = remember(runtime, enabled, template, entries, active, tellAgents) { GlobalContext.previewNewChat() }
    SettingsSubPage(title = stringResource(R.string.agclio_context_ui_injection_title), onBack = onDismiss) {
        if (preview.isBlank()) DsEmptyState(icon = DsRoundedIcons.File, title = stringResource(R.string.agclio_context_ui_injection_empty))
        else SettingsContentCard { SelectionContainer { Text(preview, style = AgclioDesign.typography.rowSubtitle) } }
    }
}

@Composable
private fun BuiltInContextEditor(onDismiss: () -> Unit) {
    val custom by GlobalContext.builtInTemplate.collectAsStateWithLifecycle()
    val original = custom ?: GlobalContext.defaultBuiltInTemplate()
    var draft by remember { mutableStateOf(original) }
    var previewMode by remember { mutableStateOf(true) }
    var discard by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    val dirty = draft != original
    SettingsEditor(
        title = stringResource(R.string.global_context_screen_built_in_context),
        onBack = { if (dirty) discard = true else onDismiss() },
        canSave = dirty,
        onSave = { GlobalContext.setBuiltInTemplate(draft); onDismiss() }
    ) {
        DsAdaptiveSlidingSelector(options = listOf(DsSegmentOption(true, stringResource(R.string.agclio_context_ui_preview)), DsSegmentOption(false, stringResource(R.string.agclio_context_ui_edit))), selected = previewMode, onSelect = { previewMode = it })
        DsSegmentedContent(
            selected = previewMode,
            indexOf = { if (it) 0 else 1 },
            modifier = Modifier.fillMaxWidth(),
            label = "global_context_builtin_preview"
        ) { isPreview ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                if (isPreview) {
                    ContextMarkdownPreview(GlobalContext.renderBuiltInTemplate(draft))
                } else {
                    Text(stringResource(R.string.agclio_context_ui_runtime_notes), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    DsTextField(value = draft, onValueChange = { draft = it },
                        placeholder = stringResource(R.string.agclio_context_ui_global_instructions_placeholder), singleLine = false,
                        minLines = 10, maxLines = 24, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.agclio_context_ui_reset), icon = DsRoundedIcons.Refresh,
                enabled = draft != GlobalContext.defaultBuiltInTemplate(),
                onClick = { reset = true })
        }
    }
    if (discard) DsConfirmDialog(title = stringResource(R.string.agclio_context_ui_discard_title), message = stringResource(R.string.agclio_context_ui_unsaved),
        confirmLabel = stringResource(R.string.agclio_context_ui_discard), dismissLabel = stringResource(R.string.agclio_context_ui_continue), onDismiss = { discard = false },
        onConfirm = { discard = false; onDismiss() })
    if (reset) DsConfirmDialog(title = stringResource(R.string.agclio_context_ui_reset_title), message = stringResource(R.string.agclio_context_ui_reset_detail),
        confirmLabel = stringResource(R.string.agclio_context_ui_restore), dismissLabel = stringResource(R.string.accounts_ui_cancel), onDismiss = { reset = false },
        onConfirm = { draft = GlobalContext.defaultBuiltInTemplate(); reset = false })
}

@Composable
private fun ContextMarkdownPreview(text: String) {
    if (text.isBlank()) {
        DsEmptyState(icon = DsRoundedIcons.File, title = stringResource(R.string.agclio_context_ui_preview_empty))
    } else {
        SettingsContentCard {
            SelectionContainer { MarkdownContent(content = text) }
        }
    }
}

@Composable
internal fun NativeContextFileEditor(label: String, target: AgyNativeConfigTarget, onDismiss: () -> Unit) {
    val resources = LocalResources.current
    val context = LocalContext.current
    val manager = remember(context) { AgyNativeConfigManager(context) }
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<AgyNativeConfigSnapshot?>(null) }
    var draft by remember { mutableStateOf("") }
    var previewMode by remember { mutableStateOf(true) }
    var instructionField by remember { mutableStateOf<OpenCodeInstructionField?>(null) }
    var instructionText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var confirmReload by remember { mutableStateOf(false) }
    val initialRuntimeId = remember { runtime.id }
    val sameRuntime = runtime.id == initialRuntimeId
    val dirty = snapshot?.let { it.text != draft } == true
    LaunchedEffect(reload) {
        if (runtime.id != initialRuntimeId) return@LaunchedEffect
        busy = true
        error = null
        try {
            val result = manager.inspect(target)
            check(result.runtimeId == initialRuntimeId) { resources.getString(R.string.agclio_context_ui_editor_runtime_changed) }
            snapshot = result
            draft = result.text
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: resources.getString(R.string.agclio_context_ui_native_read_failed) }
        finally { busy = false }
    }
    SettingsEditor(title = label,
        onBack = { if (!busy) { if (dirty) discard = true else onDismiss() } },
        canSave = !busy && sameRuntime && dirty,
        onSave = {
            val before = snapshot
            if (!busy && sameRuntime && before != null && dirty) {
                busy = true
                error = null
                val text = draft
                scope.launch {
                    try {
                        manager.save(before, text)
                        onDismiss()
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (failure: Exception) { error = failure.message ?: resources.getString(R.string.agclio_context_ui_save_failed) }
                    finally { busy = false }
                }
            }
        }) {
        if (!sameRuntime) DsHintBanner(text = stringResource(R.string.agclio_context_ui_runtime_changed), tone = DsStatusTone.WARNING)
        snapshot?.let { state ->
            DsSectionHeader(if (state.exists) stringResource(R.string.agclio_context_ui_native_file) else stringResource(R.string.agclio_context_ui_file_missing),
                subtitle = state.path)
            if (state.kind.markdown) {
                DsAdaptiveSlidingSelector(options = listOf(DsSegmentOption(true, stringResource(R.string.agclio_context_ui_preview)), DsSegmentOption(false, stringResource(R.string.agclio_context_ui_edit))), selected = previewMode, onSelect = { previewMode = it })
                DsSegmentedContent(
                    selected = previewMode,
                    indexOf = { if (it) 0 else 1 },
                    modifier = Modifier.fillMaxWidth(),
                    label = "global_context_native_preview"
                ) { isPreview ->
                    if (isPreview) {
                        ContextMarkdownPreview(draft)
                    } else DsTextField(value = draft, onValueChange = { draft = it },
                        placeholder = stringResource(R.string.agclio_context_ui_native_markdown_placeholder),
                        enabled = !busy && sameRuntime, singleLine = false, minLines = 10, maxLines = 24,
                        modifier = Modifier.fillMaxWidth())
                }
            } else {
                var showOpenCodeGuide by remember { mutableStateOf(false) }
                DsDisclosureHeader(title = stringResource(R.string.agclio_context_ui_opencode_field_help), expanded = showOpenCodeGuide, onToggle = { showOpenCodeGuide = !showOpenCodeGuide }, compact = true)
                DsExpandableContent(expanded = showOpenCodeGuide) {
                    Text(stringResource(R.string.agclio_context_ui_opencode_field_help_detail), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val fields = remember(state.kind, draft) {
                    runCatching { nativeOpenCodeInstructionFields(state.kind, draft) }.getOrNull()
                }
                if (fields != null && fields.isNotEmpty()) {
                    DsSettingsGroup(fields.size) { index ->
                        val field = fields[index]
                        DsSettingsRow(title = field.title,
                            subtitle = if (field.value == null) stringResource(R.string.agclio_context_ui_inherited_default) else stringResource(R.string.agclio_context_ui_configured),
                            showChevron = true, enabled = !busy && sameRuntime,
                            onClick = { instructionField = field; instructionText = field.editText() })
                    }
                }
                DsTextField(value = draft, onValueChange = { draft = it },
                    placeholder = stringResource(R.string.agclio_context_ui_native_json_placeholder),
                    enabled = !busy && sameRuntime, singleLine = false, minLines = 10, maxLines = 24,
                    modifier = Modifier.fillMaxWidth())
            }
        }
        if (busy) DsLoadingRow(stringResource(R.string.agclio_context_ui_native_working))
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

    }
    instructionField?.let { field ->
        DsConfirmDialog(title = field.title, message = if (field.array) stringResource(R.string.agclio_context_ui_opencode_array_hint) else stringResource(R.string.agclio_context_ui_opencode_prompt_edit),
            confirmLabel = stringResource(R.string.agclio_context_ui_apply), dismissLabel = stringResource(R.string.accounts_ui_cancel), onDismiss = { instructionField = null },
            onConfirm = {
                val before = snapshot
                if (before != null && !busy && sameRuntime) {
                    try {
                        draft = editNativeOpenCodeInstruction(before.kind, draft, field, instructionText)
                        error = null
                        instructionField = null
                    } catch (failure: Exception) { error = failure.message ?: resources.getString(R.string.agclio_context_ui_field_failed) }
                }
            }, content = {
                DsTextField(value = instructionText, onValueChange = { instructionText = it },
                    singleLine = false, minLines = 4, maxLines = 12, modifier = Modifier.fillMaxWidth())
            })
    }
    if (discard) DsConfirmDialog(title = stringResource(R.string.agclio_context_ui_discard_title), message = stringResource(R.string.agclio_context_ui_native_draft),
        confirmLabel = stringResource(R.string.agclio_context_ui_discard), dismissLabel = stringResource(R.string.agclio_context_ui_continue), onDismiss = { discard = false },
        onConfirm = { discard = false; onDismiss() })
    if (confirmReload) DsConfirmDialog(title = stringResource(R.string.agclio_context_ui_reload_title), message = stringResource(R.string.agclio_context_ui_reload_warning),
        confirmLabel = stringResource(R.string.agclio_context_ui_reload), dismissLabel = stringResource(R.string.accounts_ui_cancel), onDismiss = { confirmReload = false },
        onConfirm = { confirmReload = false; reload++ })
}

@Composable
internal fun EntryEditor(
    entry: GlobalContext.Entry,
    isNew: Boolean,
    onSave: (GlobalContext.Entry) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    var title by remember { mutableStateOf(entry.title) }
    var text by remember { mutableStateOf(entry.text) }
    var frequency by remember { mutableStateOf(entry.frequency) }
    var confirmDelete by remember { mutableStateOf(false) }
    val isProject = entry.isProjectScoped
    SettingsEditor(
        title = if (isProject) {
            if (isNew) stringResource(R.string.agclio_context_ui_project_context_new) else stringResource(R.string.agclio_context_ui_project_context_edit)
        } else {
            stringResource(if (isNew) R.string.global_context_screen_new_context else R.string.global_context_screen_edit_context)
        },
        onBack = onDismiss,
        canSave = text.isNotBlank(),
        onSave = {
            onSave(
                entry.copy(
                    title = title.trim(),
                    text = text.trim(),
                    everyMessage = frequency == ai.antigem.data.session.ContextFrequency.EVERY_TURN,
                    nativeOnly = false,
                    targetAgents = emptySet(),
                    targetModels = emptySet(),
                    frequency = frequency
                )
            )
        }
    ) {
        if (isProject) {
            Text(
                text = stringResource(R.string.agclio_context_ui_project_context_help),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
        DsTextField(
            value = title,
            onValueChange = { title = it },
            singleLine = true,
            label = stringResource(R.string.global_context_screen_title),
            placeholder = stringResource(R.string.global_context_screen_e_g_language),
            modifier = Modifier.fillMaxWidth()
        )
        DsTextField(
            value = text,
            onValueChange = { text = it },
            label = stringResource(R.string.global_context_screen_what_the_agent_should_know_or_do),
            singleLine = false,
            minLines = 5,
            maxLines = 12,
            modifier = Modifier.fillMaxWidth(),
            placeholder = if (isProject) stringResource(R.string.agclio_context_ui_project_context_placeholder) else stringResource(R.string.agclio_context_ui_context_placeholder),
            colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor())
        )
        DsGroupedCard {
            DsOptionRow(
                title = stringResource(R.string.global_context_screen_when_to_send),
                subtitle = stringResource(
                    when (frequency) {
                        ai.antigem.data.session.ContextFrequency.EVERY_TURN -> R.string.agclio_context_every_desc
                        ai.antigem.data.session.ContextFrequency.MANUAL -> R.string.agclio_context_manual_desc
                        ai.antigem.data.session.ContextFrequency.FIRST_TURN -> R.string.agclio_context_first_desc
                    }
                ),
                options = listOf(
                    DsSegmentOption(ai.antigem.data.session.ContextFrequency.FIRST_TURN, stringResource(R.string.agclio_context_first)),
                    DsSegmentOption(ai.antigem.data.session.ContextFrequency.EVERY_TURN, stringResource(R.string.agclio_context_every)),
                    DsSegmentOption(ai.antigem.data.session.ContextFrequency.MANUAL, stringResource(R.string.agclio_context_manual)),
                ),
                selected = frequency,
                onSelect = { frequency = it }
            )
        }
        if (!isNew) {
            DsDangerRow(
                label = stringResource(R.string.browser_screen_delete),
                icon = DsRoundedIcons.Delete,
                onClick = { confirmDelete = true }
            )
        }
    }

    if (confirmDelete) {
        DsConfirmDialog(
            title = stringResource(R.string.run_screen_delete, (entry.title.ifBlank { stringResource(R.string.agclio_context_ui_untitled) }).toString()),
            message = stringResource(R.string.global_context_screen_new_messages_will_no_longer_carry_it),
            confirmLabel = stringResource(R.string.browser_screen_delete),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            onConfirm = { confirmDelete = false; onDelete() },
            onDismiss = { confirmDelete = false },
            destructive = true
        )
    }
}


@Composable
private fun NativeGlobalContextPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val publisher = remember(context) { NativeGlobalContextPublisher(context) }
    val entries by GlobalContext.entries.collectAsStateWithLifecycle()
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    key(runtime.id) {
        NativeGlobalContextRuntimePage(runtime.id, publisher, entries, onBack)
    }
}

@Composable
private fun NativeGlobalContextRuntimePage(
    runtimeId: String,
    publisher: NativeGlobalContextPublisher,
    entries: List<GlobalContext.Entry>,
    onBack: () -> Unit
) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf(NativeGlobalContextTarget.CODEX) }
    val nativeEntries = remember(entries) { entries.filter { it.enabled && it.nativeOnly && it.text.isNotBlank() } }
    var preview by remember(target, nativeEntries) { mutableStateOf<NativeGlobalContextPublisher.Preview?>(null) }
    val pageOperation = rememberSettingsOperation()
    val busy by pageOperation.busy
    var message by remember(target) { mutableStateOf<String?>(null) }
    var messageTone by remember(target) { mutableStateOf(DsStatusTone.NEUTRAL) }
    var confirm by remember(target, nativeEntries) { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var observations by remember(nativeEntries, revision) { mutableStateOf<Map<NativeGlobalContextTarget, NativeGlobalContextObservation>>(emptyMap()) }
    val checking = observations.size < NativeGlobalContextTarget.entries.size
    LaunchedEffect(runtimeId, nativeEntries, revision, busy) {
        if (!busy) {
            for (destination in NativeGlobalContextTarget.entries) {
                if (observations.containsKey(destination)) continue
                val result = publisher.observe(destination, runtimeId, nativeEntries)
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                observations = observations + (destination to result)
            }
        }
    }
    fun inspect(remove: Boolean) {
        pageOperation.launch(scope, onStart = { preview = null; message = null }) {
            try { preview = publisher.preview(target, remove, expectedRuntimeId = runtimeId) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { messageTone = DsStatusTone.DANGER; message = failure.message ?: resources.getString(R.string.agclio_context_ui_read_failed) }
        }
    }
    DsSettingsSubPage {
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.agclio_context_ui_back_global), enabled = !busy, onClick = onBack)
        }
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(
                title = stringResource(R.string.agclio_context_ui_sync_native_status),
                subtitle = stringResource(R.string.agclio_context_ui_enabled_native_count, entries.count { it.nativeOnly && it.enabled && it.text.isNotBlank() })
            )
            if (checking && !busy) ai.antigem.ui.designsystem.DsLoadingRow(stringResource(R.string.agclio_context_ui_checking_targets))
            DsSettingsGroup(NativeGlobalContextTarget.entries.size) { index ->
                val destination = NativeGlobalContextTarget.entries[index]
                val observation = observations[destination]
                val state = observation?.state
                val stateLabel = state?.let { nativeGlobalContextStateLabel(it) }
                val label = if (observation?.diagnostic != null && state != NativeGlobalContextState.UNAVAILABLE)
                    stringResource(R.string.agclio_context_ui_unconfirmed_path, stateLabel.orEmpty()) else stateLabel ?: stringResource(R.string.agclio_context_ui_checking)
                Column(Modifier.fillMaxWidth()) {
                    DsSettingsRow(
                        title = destination.label,
                        subtitle = label,
                        enabled = !busy,
                        trailing = { DsAnimatedSelectionCheck(selected = destination == target) },
                        onClick = { if (!busy) target = destination }
                    )
                    observation?.let { item ->
                        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            item.path?.let { SelectionContainer { Text(it, style = AgclioDesign.typography.rowSubtitle) } }
                            item.diagnostic?.let { ai.antigem.ui.designsystem.DsHintBanner(text = it,
                                tone = if (state == NativeGlobalContextState.UNAVAILABLE) DsStatusTone.DANGER else DsStatusTone.WARNING) }
                        }
                    }
                }
            }
            ai.antigem.ui.designsystem.DsActionPair(
                secondaryLabel = stringResource(R.string.agclio_context_ui_preview_remove), primaryLabel = stringResource(R.string.agclio_context_ui_preview_sync),
                onSecondary = { inspect(true) }, onPrimary = { inspect(false) },
                primaryEnabled = !busy, secondaryEnabled = !busy)
        }
        preview?.let { p ->
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(stringResource(R.string.agclio_context_ui_current_block), subtitle = p.snapshot.path)
                ContextMarkdownPreview(p.before.orEmpty())
            }
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsSectionHeader(stringResource(R.string.agclio_context_ui_updated_block))
                ContextMarkdownPreview(p.after.orEmpty())
            }
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                DsButton(
                    text = stringResource(R.string.agclio_context_ui_confirm_write),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy && p.changed,
                    onClick = { confirm = true }
                )
                if (!p.changed) SettingsSectionFooter(stringResource(R.string.agclio_context_ui_in_sync_no_write))
            }
        }
        if (busy) ai.antigem.ui.designsystem.DsLoadingRow(stringResource(R.string.agclio_context_ui_checking_instructions))
        message?.let { ai.antigem.ui.designsystem.DsHintBanner(text = it, tone = messageTone) }
    }
    if (confirm) DsConfirmDialog(title = stringResource(R.string.agclio_context_ui_sync_confirm_title),
        message = stringResource(R.string.agclio_context_ui_sync_confirm_detail),
        confirmLabel = stringResource(R.string.agclio_context_ui_write), dismissLabel = stringResource(R.string.accounts_ui_cancel), confirmEnabled = !busy && preview?.changed == true, onDismiss = { confirm = false },
        onConfirm = {
            confirm = false
            val p = preview
            if (!busy && p?.changed == true) {
                pageOperation.launch(scope) {
                    try {
                        val result = publisher.publish(p)
                        preview = null
                        messageTone = DsStatusTone.SUCCESS
                        message = resources.getString(R.string.agclio_context_ui_sync_success, result.path)
                        revision++
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (failure: Exception) {
                        preview = null
                        messageTone = DsStatusTone.DANGER
                        message = failure.message ?: resources.getString(R.string.agclio_context_ui_sync_failed)
                        revision++
                    }
                }
            }
        })
}

@Composable
private fun nativeGlobalContextStateLabel(state: NativeGlobalContextState): String = stringResource(when (state) {
    NativeGlobalContextState.NO_INSTRUCTIONS -> R.string.agclio_context_ui_state_no_instructions
    NativeGlobalContextState.NOT_PUBLISHED -> R.string.agclio_context_ui_state_not_published
    NativeGlobalContextState.IN_SYNC -> R.string.agclio_context_ui_state_in_sync
    NativeGlobalContextState.UPDATE_REQUIRED -> R.string.agclio_context_ui_state_update_required
    NativeGlobalContextState.REMOVE_REQUIRED -> R.string.agclio_context_ui_state_remove_required
    NativeGlobalContextState.UNAVAILABLE -> R.string.agclio_context_ui_state_unavailable
})
