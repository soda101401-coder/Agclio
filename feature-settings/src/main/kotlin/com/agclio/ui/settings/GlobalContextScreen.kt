package com.agclio.ui.settings

import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.DsDangerRow
import com.agclio.ui.designsystem.DsRoundedIcons

import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsSubPage
import com.agclio.ui.designsystem.DsSwitch
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsEmptyState

import com.agclio.core.resources.R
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
import com.agclio.data.context.GlobalContext
import com.agclio.data.agent.agy.AgyNativeConfigKind
import com.agclio.data.agent.agy.AgyNativeConfigManager
import com.agclio.data.agent.agy.AgyNativeConfigSnapshot
import com.agclio.data.agent.agy.AgyNativeConfigTarget
import com.agclio.data.agent.agy.OpenCodeInstructionField
import com.agclio.data.agent.agy.nativeOpenCodeInstructionFields
import com.agclio.data.agent.agy.editNativeOpenCodeInstruction
import com.agclio.ui.components.MarkdownContent
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsLoadingRow
import com.agclio.data.memory.NativeGlobalContextPublisher
import com.agclio.data.memory.NativeGlobalContextTarget
import com.agclio.data.memory.NativeGlobalContextObservation
import com.agclio.data.memory.NativeGlobalContextState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.components.bouncyVerticalScroll
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsDisclosureHeader
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsPrimaryPillButton
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.dsSoftSelectedFill
import com.agclio.ui.designsystem.DsSegmentedContent
import com.agclio.ui.designsystem.DsAnimatedSelectionCheck
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Settings → Agents → Global context: the app's editable built-in context and the user's own
 * entries, each sent in the first message of a chat or with every message.
 */
@Composable
fun GlobalContextScreen(codex: com.agclio.data.agent.codex.CodexSessionFacade? = null) {
    val builtInOn by GlobalContext.builtInEnabled.collectAsStateWithLifecycle()
    val entries by GlobalContext.entries.collectAsStateWithLifecycle()
    var showInjectionHub by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<GlobalContext.Entry?>(null) }
    val createEntry = { editing = GlobalContext.Entry(title = "", text = "") }
    val hasTopBarHost = LocalSettingsTopBarActions.current != null
    if (hasTopBarHost) {
        SettingsTopBarActions {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Add,
                contentDescription = stringResource(R.string.browser_screen_add),
                onClick = createEntry,
            )
        }
    }
    DsSettingsSubPage {
        DsSettingsGroup(2, dividerStartIndent = 54.dp) { index ->
            when (index) {
                0 -> DsSettingsRow(
                    title = stringResource(R.string.global_context_screen_built_in_context),
                    subtitle = GlobalContext.runtimeDisplayName.takeIf { it.isNotBlank() },
                    icon = DsRoundedIcons.Context,
                    trailing = { DsSwitch(builtInOn, { GlobalContext.setBuiltInEnabled(it) }) }
                )
                else -> DsSettingsRow(
                    title = stringResource(R.string.agclio_context_ui_injection_title),
                    subtitle = stringResource(R.string.agclio_context_ui_injection_subtitle),
                    icon = DsRoundedIcons.Eye,
                    showChevron = true,
                    onClick = { showInjectionHub = true }
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(
                title = stringResource(R.string.agclio_chat_custom_context),
                trailingAction = if (!hasTopBarHost) {
                    {
                        DsButton(
                            text = stringResource(R.string.browser_screen_add),
                            onClick = createEntry,
                            kind = DsButtonKind.TEXT,
                            leadingIcon = DsRoundedIcons.Add,
                        )
                    }
                } else null
            )
            if (entries.isEmpty()) {
                DsEmptyState(icon = DsRoundedIcons.Context, title = stringResource(R.string.agclio_chat_no_context))
            } else {
                DsSettingsGroup(entries.size) { index ->
                    val e = entries[index]
                    val scopeLabel = stringResource(R.string.agclio_context_ui_all_agents)
                    val freqLabel = when (e.frequency) {
                        com.agclio.data.session.ContextFrequency.EVERY_TURN -> stringResource(R.string.agclio_chat_every_message)
                        com.agclio.data.session.ContextFrequency.MANUAL -> stringResource(R.string.agclio_chat_manual_message)
                        com.agclio.data.session.ContextFrequency.FIRST_TURN -> stringResource(R.string.agclio_chat_first_message)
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
            DsSectionFooter(stringResource(R.string.agclio_context_ui_global_scope))
        }
    }

    if (showInjectionHub) ContextInjectionAndTemplateHub(onDismiss = { showInjectionHub = false })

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
private fun ContextInjectionAndTemplateHub(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val runtime by remember(context) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(context))
    val enabled by GlobalContext.builtInEnabled.collectAsStateWithLifecycle()
    val custom by GlobalContext.builtInTemplate.collectAsStateWithLifecycle()
    val entries by GlobalContext.entries.collectAsStateWithLifecycle()
    val active by com.agclio.data.render.RenderBundle.active.collectAsStateWithLifecycle()
    val tellAgents by com.agclio.data.render.RenderBundle.tellAgents.collectAsStateWithLifecycle()
    val deliveryPreview = remember(runtime, enabled, custom, entries, active, tellAgents) { GlobalContext.previewNewChat() }

    val original = custom ?: GlobalContext.defaultBuiltInTemplate()
    var draft by remember(original) { mutableStateOf(original) }
    var tab by remember { mutableStateOf(0) } // 0 = actual injection, 1 = built-in template
    var editTemplate by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    val dirty = draft != original

    SettingsEditor(
        title = stringResource(R.string.agclio_context_ui_injection_title),
        onBack = { if (dirty) discard = true else onDismiss() },
        canSave = dirty,
        onSave = { GlobalContext.setBuiltInTemplate(draft); onDismiss() }
    ) {
        DsAdaptiveSlidingSelector(
            options = listOf(
                DsSegmentOption(0, stringResource(R.string.agclio_context_ui_preview)),
                DsSegmentOption(1, stringResource(R.string.agclio_chat_view_prompt)),
            ),
            selected = tab,
            onSelect = { tab = it },
            modifier = Modifier.fillMaxWidth()
        )
        DsSegmentedContent(
            selected = tab,
            indexOf = { it },
            modifier = Modifier.fillMaxWidth(),
            label = "global_context_hub"
        ) { currentTab ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                if (currentTab == 0) {
                    if (deliveryPreview.isBlank()) {
                        DsEmptyState(icon = DsRoundedIcons.File, title = stringResource(R.string.agclio_context_ui_injection_empty))
                    } else {
                        SettingsContentCard {
                            SelectionContainer {
                                Text(deliveryPreview, style = AgclioDesign.typography.rowSubtitle)
                            }
                        }
                    }
                } else {
                    if (!editTemplate) {
                        ContextMarkdownPreview(GlobalContext.renderBuiltInTemplate(draft))
                    } else {
                        DsTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            placeholder = stringResource(R.string.agclio_context_ui_global_instructions_placeholder),
                            singleLine = false,
                            minLines = 10,
                            maxLines = 24,
                            modifier = Modifier.fillMaxWidth()
                        )
                        DsSectionFooter(stringResource(R.string.agclio_context_ui_runtime_notes))
                    }
                    DsSettingsGroup(2, dividerStartIndent = 54.dp) { idx ->
                        when (idx) {
                            0 -> DsSettingsRow(
                                title = stringResource(if (editTemplate) R.string.agclio_context_ui_preview else R.string.agclio_context_ui_edit),
                                icon = if (editTemplate) DsRoundedIcons.Eye else DsRoundedIcons.Edit,
                                onClick = { editTemplate = !editTemplate }
                            )
                            else -> DsSettingsRow(
                                title = stringResource(R.string.agclio_context_ui_reset),
                                icon = DsRoundedIcons.Refresh,
                                enabled = draft != GlobalContext.defaultBuiltInTemplate(),
                                onClick = { reset = true }
                            )
                        }
                    }
                }
            }
        }
    }
    if (discard) DsConfirmDialog(
        title = stringResource(R.string.agclio_context_ui_discard_title),
        message = stringResource(R.string.agclio_context_ui_unsaved),
        confirmLabel = stringResource(R.string.agclio_context_ui_discard),
        dismissLabel = stringResource(R.string.agclio_context_ui_continue),
        onDismiss = { discard = false },
        onConfirm = { discard = false; onDismiss() }
    )
    if (reset) DsConfirmDialog(
        title = stringResource(R.string.agclio_context_ui_reset_title),
        message = stringResource(R.string.agclio_context_ui_reset_detail),
        confirmLabel = stringResource(R.string.agclio_context_ui_restore),
        dismissLabel = stringResource(R.string.accounts_ui_cancel),
        onDismiss = { reset = false },
        onConfirm = { draft = GlobalContext.defaultBuiltInTemplate(); reset = false }
    )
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
    val runtime by remember(context) { com.agclio.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsStateWithLifecycle(initialValue = com.agclio.data.local.RuntimeEnvironments.current(context))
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
    SettingsEditor(
        title = stringResource(if (isNew) R.string.global_context_screen_new_context else R.string.global_context_screen_edit_context),
        onBack = onDismiss,
        canSave = text.isNotBlank(),
        onSave = {
            onSave(
                entry.copy(
                    title = title.trim(),
                    text = text.trim(),
                    everyMessage = frequency == com.agclio.data.session.ContextFrequency.EVERY_TURN,
                    nativeOnly = false,
                    frequency = frequency
                )
            )
        }
    ) {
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
            placeholder = stringResource(R.string.agclio_context_ui_context_placeholder),
            colors = com.agclio.ui.designsystem.dsTextFieldColors(com.agclio.ui.designsystem.dsGroupedCardColor())
        )
        DsGroupedCard {
            DsOptionRow(
                title = stringResource(R.string.global_context_screen_when_to_send),
                subtitle = stringResource(
                    when (frequency) {
                        com.agclio.data.session.ContextFrequency.EVERY_TURN -> R.string.agclio_context_every_desc
                        com.agclio.data.session.ContextFrequency.MANUAL -> R.string.agclio_context_manual_desc
                        com.agclio.data.session.ContextFrequency.FIRST_TURN -> R.string.agclio_context_first_desc
                    }
                ),
                options = listOf(
                    DsSegmentOption(com.agclio.data.session.ContextFrequency.FIRST_TURN, stringResource(R.string.agclio_context_first)),
                    DsSegmentOption(com.agclio.data.session.ContextFrequency.EVERY_TURN, stringResource(R.string.agclio_context_every)),
                    DsSegmentOption(com.agclio.data.session.ContextFrequency.MANUAL, stringResource(R.string.agclio_context_manual)),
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

