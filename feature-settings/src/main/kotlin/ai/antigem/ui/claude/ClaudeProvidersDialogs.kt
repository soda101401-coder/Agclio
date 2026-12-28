package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeFetchRaw
import ai.antigem.data.agent.claude.ClaudeModelsMapping
import ai.antigem.data.agent.claude.ClaudeProvider
import ai.antigem.data.agent.claude.ClaudeProviderModel
import ai.antigem.data.agent.claude.ClaudeRawKey
import ai.antigem.data.agent.claude.tokenLabel
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.QuotaAmber
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAnchoredChoiceMenu
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsChoiceMenuOption
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSpacedColumn
import ai.antigem.ui.settings.SettingsSheet
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ai.antigem.ui.designsystem.DsInsetBlock

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModelEditDialog(model: ClaudeProviderModel, provider: ClaudeProvider, onDismiss: () -> Unit, onSave: (ClaudeProviderModel) -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    var name by remember { mutableStateOf(model.name.orEmpty()) }
    var ctx by remember { mutableStateOf(if (model.context_length > 0) model.context_length.toString() else "") }
    var out by remember { mutableStateOf(if (model.max_output_tokens > 0) model.max_output_tokens.toString() else "") }
    var thinkMode by remember { mutableStateOf(model.thinking_mode) }
    var budgetText by remember { mutableStateOf(if (model.thinking_budget > 0) model.thinking_budget.toString() else "16000") }
    val ctxValue = parseTokens(ctx)
    val outValue = parseTokens(out)
    val budget = budgetText.trim().toIntOrNull()
    val budgetOk = thinkMode != "budget" || (budget != null && budget >= 1024)
    val inherited = if (provider.thinking_budget > 0) stringResource(R.string.agclio_claude_provider_thinking_count, tokenLabel(provider.thinking_budget.toLong())) else stringResource(R.string.agclio_claude_provider_no_thinking_budget)
    SettingsSheet(
        title = model.id,
        onDismiss = onDismiss,
        scrollContent = true,
        footer = {
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = stringResource(R.string.agclio_claude_provider_confirm),
                onSecondary = onDismiss,
                onPrimary = {
                    onSave(
                        model.copy(
                            name = name.trim().ifBlank { null }, context_length = ctxValue ?: 0, max_output_tokens = outValue ?: 0,
                            thinking_mode = thinkMode, thinking_budget = if (thinkMode == "budget") budget ?: 0 else 0
                        )
                    )
                },
                primaryEnabled = ctxValue != null && outValue != null && budgetOk,
                modifier = Modifier.fillMaxWidth()
            )
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DsFormGroup {
                DsFormFieldRow(
                    label = stringResource(R.string.claude_providers_page_display_name_optional),
                    value = name,
                    onValueChange = { name = it },
                    placeholder = stringResource(R.string.agclio_claude_provider_use_id),
                    imeAction = ImeAction.Next
                )
                DsFormFieldRow(
                    label = stringResource(R.string.claude_providers_page_context_window_tokens),
                    value = ctx,
                    onValueChange = { ctx = it },
                    isError = ctxValue == null,
                    unit = "tokens",
                    placeholder = if (provider.default_context > 0) stringResource(R.string.claude_providers_page_default_2, (tokenLabel(provider.default_context)).toString()) else stringResource(R.string.agclio_claude_provider_context_example),
                    supportingText = stringResource(R.string.claude_providers_page_used_by_the_context_chip_and_for),
                    imeAction = ImeAction.Next
                )
                DsFormFieldRow(
                    label = stringResource(R.string.claude_providers_page_max_output_tokens_optional),
                    value = out,
                    onValueChange = { out = it },
                    isError = outValue == null,
                    unit = "tokens",
                    placeholder = if (provider.default_max_output > 0) stringResource(R.string.claude_providers_page_default_2, (tokenLabel(provider.default_max_output)).toString()) else stringResource(R.string.claude_providers_page_e_g_8k),
                    imeAction = ImeAction.Done,
                    showDivider = false
                )
            }
            DsOptionRow(
                title = stringResource(R.string.claude_chat_controls_thinking),
                subtitle = stringResource(R.string.claude_providers_page_the_provider_s_model_list_says_this).takeIf { model.can_think },
                options = listOf(
                    DsSegmentOption("", stringResource(R.string.agclio_claude_provider_inherit)),
                    DsSegmentOption("off", stringResource(R.string.agclio_claude_provider_never_send)),
                    DsSegmentOption("budget", stringResource(R.string.agclio_claude_provider_custom_budget))
                ),
                selected = thinkMode,
                onSelect = { thinkMode = it },
                modifier = Modifier.fillMaxWidth()
            )
            val thinkOrder = listOf("", "off", "budget")
            DsMorphingContent(
                targetState = thinkMode,
                modifier = Modifier.fillMaxWidth(),
                direction = { from, to -> thinkOrder.indexOf(to).compareTo(thinkOrder.indexOf(from)) },
                label = "claude_model_think_mode"
            ) { mode ->
                when (mode) {
                    "" -> Text(stringResource(R.string.claude_providers_page_inherits_the_provider, inherited.toString()), style = AgclioDesign.typography.rowSubtitle, color = muted)
                    "off" -> Text(stringResource(R.string.claude_providers_page_thinking_in_the_chat_never_sends_a), style = AgclioDesign.typography.rowSubtitle, color = muted)
                    else -> DsFormGroup {
                        DsFormFieldRow(
                            label = stringResource(R.string.claude_providers_page_thinking_budget_tokens),
                            value = budgetText,
                            onValueChange = { budgetText = it },
                            isError = !budgetOk,
                            supportingText = stringResource(R.string.claude_providers_page_at_least_1024_sent_when_thinking_is),
                            unit = "tokens",
                            digitsOnly = true,
                            maxLength = 7,
                            imeAction = ImeAction.Done,
                            placeholder = "16000",
                            showDivider = false
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun FetchedModelsDialog(
    providerName: String,
    models: List<ClaudeProviderModel>,
    current: List<ClaudeProviderModel>,
    onDismiss: () -> Unit,
    onAdd: (List<ClaudeProviderModel>) -> Unit
) {
    val existing = remember(current) { current.map { it.id }.toSet() }
    var picked by remember { mutableStateOf(models.map { it.id }.filter { it !in existing }.toSet()) }
    var query by remember { mutableStateOf("") }
    val shown = models.filter { query.isBlank() || it.id.contains(query, true) || it.name.orEmpty().contains(query, true) }
    SettingsSheet(
        title = stringResource(R.string.claude_providers_page_models_2, providerName.toString(), models.size.toString()),
        onDismiss = onDismiss,
        scrollContent = false,
        footer = {
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = if (picked.isEmpty()) stringResource(R.string.claude_providers_page_update_sizes) else stringResource(R.string.claude_providers_page_add, picked.size.toString()),
                onSecondary = onDismiss,
                onPrimary = { onAdd(models.filter { it.id in picked }) },
                modifier = Modifier.fillMaxWidth()
            )
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            if (models.size > 8) {
                DsSearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = stringResource(R.string.browser_screen_search),
                    clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            DsJoinedActionPair(
                first = DsAction(
                    label = stringResource(R.string.claude_providers_page_select_all),
                    onClick = { picked = picked + shown.map { it.id }.filter { it !in existing } }
                ),
                second = DsAction(
                    label = stringResource(R.string.claude_providers_page_none),
                    onClick = { picked = picked - shown.map { it.id }.toSet() }
                ),
                modifier = Modifier.fillMaxWidth()
            )
            LazyColumn(Modifier.heightIn(max = 380.dp)) {
                items(shown, key = { it.id }) { m ->
                    val added = m.id in existing
                    val displayName = m.name?.takeIf { it.isNotBlank() }
                    val subtitleParts = listOfNotNull(
                        m.id.takeIf { displayName != null && displayName != m.id },
                        m.localizedClaudeContextLabel(),
                        stringResource(R.string.agclio_claude_provider_supports_reasoning).takeIf { m.can_think },
                        stringResource(R.string.agclio_claude_provider_added).takeIf { added }
                    )
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .clickable(enabled = !added) { picked = if (m.id in picked) picked - m.id else picked + m.id },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        DsCheckbox(checked = added || m.id in picked, onCheckedChange = null, enabled = !added)
                        Spacer(Modifier.width(AgclioDesign.spacing.sm))
                        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                            Text(
                                text = displayName ?: m.id,
                                style = AgclioDesign.typography.rowSubtitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (subtitleParts.isNotEmpty()) {
                                Text(
                                    text = subtitleParts.joinToString(" · "),
                                    style = AgclioDesign.typography.codeInline,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The request and the raw answer of a model fetch, so a server problem can be told from an app problem. */
@Composable
internal fun RawResponseDialog(raw: ClaudeFetchRaw, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val verdict = when {
        raw.status == 0 -> stringResource(R.string.agclio_claude_provider_raw_no_response)
        raw.status !in 200..299 -> stringResource(R.string.agclio_claude_provider_raw_http_failed, raw.status)
        raw.entries == 0 -> stringResource(R.string.agclio_claude_provider_raw_http_empty, raw.status)
        raw.kept < raw.entries -> stringResource(R.string.agclio_claude_provider_raw_filtered, raw.kept, raw.entries)
        else -> stringResource(R.string.agclio_claude_provider_raw_all, raw.entries)
    }
    val truncated = stringResource(R.string.agclio_claude_provider_truncated)
    val text = buildString {
        appendLine("GET ${raw.url}")
        raw.request_headers.forEach { appendLine(it) }
        appendLine()
        appendLine("HTTP ${raw.status}")
        append(raw.body)
        if (raw.truncated) append("\n$truncated")
    }
    SettingsSheet(
        title = stringResource(R.string.claude_providers_page_raw_response),
        onDismiss = onDismiss,
        footer = {
            DsButton(
                text = stringResource(R.string.copy_text),
                kind = DsButtonKind.PRIMARY,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    clipboard.setText(AnnotatedString(text))
                    AppToastHelper.showToast(context.getString(R.string.agclio_claude_provider_copied), ChatToastType.SUCCESS)
                },
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(verdict, style = AgclioDesign.typography.rowTitle)
            Text("GET ${raw.url}", style = AgclioDesign.typography.codeInline)
            raw.request_headers.forEach { Text(it, style = AgclioDesign.typography.codeInline, color = muted) }
            DsHairlineDivider()
            Text(stringResource(R.string.claude_providers_page_http_listed_kept, raw.status.toString(), raw.entries.toString(), raw.kept.toString()), style = AgclioDesign.typography.rowSubtitle, color = muted)
            if (raw.pages > 0) {
                Text(
                    stringResource(
                        R.string.agclio_claude_provider_pages_and_mode,
                        pluralStringResource(R.plurals.agclio_claude_provider_pages, raw.pages, raw.pages),
                        raw.pagination.ifBlank { stringResource(R.string.agclio_claude_provider_no_field) },
                    ),
                    style = AgclioDesign.typography.rowSubtitle, color = muted
                )
            }
            if (raw.paging_error.isNotBlank()) Text(stringResource(R.string.claude_providers_page_stopped_early, raw.paging_error.toString()), style = AgclioDesign.typography.rowSubtitle, color = QuotaAmber)
            Text(stringResource(R.string.claude_providers_page_the_body_below_is_the_first_page), style = AgclioDesign.typography.rowSubtitle, color = muted)
            DsInsetBlock(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                Column(Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState()).padding(8.dp)) {
                    Text(raw.body.ifBlank { stringResource(R.string.agclio_claude_provider_raw_empty) } + if (raw.truncated) "\n$truncated" else "", style = AgclioDesign.typography.codeInline)
                }
            }
        }
    }
}

/** A text field for a path / name with a dropdown of suggestions (typing anything still works). */
@Composable
private fun SuggestField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    options: List<ClaudeRawKey>,
    placeholder: String? = null,
    autoLabel: String? = null,
    showDivider: Boolean = true,
    imeAction: ImeAction = ImeAction.Next
) {
    val automatic = stringResource(R.string.agclio_claude_provider_auto_detect)
    val root = stringResource(R.string.agclio_claude_provider_top_level)
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        DsFormFieldRow(
            label = label,
            value = value,
            onValueChange = onValueChange,
            placeholder = placeholder ?: automatic,
            showDivider = showDivider,
            imeAction = imeAction,
            trailingIcon = {
                DsIconButton(
                    icon = DsRoundedIcons.Down,
                    label = stringResource(R.string.claude_providers_page_choose),
                    onClick = { open = !open }
                )
            }
        )
        val suggestions = options
        DsAnchoredChoiceMenu(
            expanded = open,
            options = buildList {
                add(DsChoiceMenuOption(id = "", label = autoLabel ?: automatic))
                suggestions.forEach { o ->
                    add(
                        DsChoiceMenuOption(
                            id = o.path,
                            label = o.path.ifBlank { root },
                            subtitle = o.sample.takeIf { it.isNotBlank() },
                        )
                    )
                }
            },
            selectedId = value,
            onSelect = { onValueChange(it) },
            onDismissRequest = { open = false },
            maxMenuWidth = 300.dp,
        )
    }
}

/**
 * Tells the fetch how to read a provider whose model list the app does not understand by itself: where the array is,
 * which field is the id / name / size, and how the pages are chained. Suggestions come from the last fetch's answer.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModelsMappingDialog(
    raw: ClaudeFetchRaw?,
    initial: ClaudeModelsMapping,
    onDismiss: () -> Unit,
    onApply: (ClaudeModelsMapping) -> Unit
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    var m by remember { mutableStateOf(initial) }
    val lists = raw?.lists.orEmpty()
    val topKeys = raw?.top_keys.orEmpty()
    // the keys of the list being mapped (the chosen path, else the first list found)
    val current = lists.firstOrNull { it.path == m.list_path } ?: lists.firstOrNull()
    val itemKeys = current?.keys.orEmpty()
    var sizeText by remember { mutableStateOf(if (initial.page_size > 0) initial.page_size.toString() else "") }
    SettingsSheet(
        title = stringResource(R.string.claude_providers_page_field_mapping_pagination_2),
        onDismiss = onDismiss,
        scrollContent = true,
        footer = {
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = stringResource(R.string.claude_providers_page_apply_fetch),
                onSecondary = onDismiss,
                onPrimary = { onApply(m) },
                modifier = Modifier.fillMaxWidth()
            )
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (raw == null || lists.isEmpty()) stringResource(R.string.claude_providers_page_fetch_once_to_get_suggestions_from_the)
                else stringResource(R.string.claude_providers_page_suggestions_come_from_the_last_answer_leave),
                style = AgclioDesign.typography.rowSubtitle, color = muted
            )
            Text(stringResource(R.string.claude_providers_page_where_the_models_are), style = AgclioDesign.typography.rowTitle)
            DsFormGroup {
                SuggestField(
                    m.list_path, { m = m.copy(list_path = it) }, stringResource(R.string.agclio_claude_provider_list_path),
                    lists.map { ClaudeRawKey(it.path, stringResource(if (it.strings) R.string.agclio_claude_provider_string_entries else R.string.agclio_claude_provider_entries, it.count)) },
                    showDivider = false
                )
            }
            Text(stringResource(R.string.claude_providers_page_fields_of_one_model), style = AgclioDesign.typography.rowTitle)
            DsFormGroup {
                SuggestField(m.id_field, { m = m.copy(id_field = it) }, "ID", itemKeys)
                SuggestField(m.name_field, { m = m.copy(name_field = it) }, stringResource(R.string.agclio_claude_provider_display_name), itemKeys, stringResource(R.string.agclio_claude_provider_no_field))
                SuggestField(m.context_field, { m = m.copy(context_field = it) }, stringResource(R.string.agclio_claude_provider_context_window), itemKeys, stringResource(R.string.agclio_claude_provider_no_field))
                SuggestField(m.max_output_field, { m = m.copy(max_output_field = it) }, stringResource(R.string.agclio_claude_provider_max_output), itemKeys, stringResource(R.string.agclio_claude_provider_no_field))
                DsFormFieldRow(
                    label = stringResource(R.string.claude_providers_page_remove_from_the_start_of_every_id),
                    value = m.strip_prefix,
                    onValueChange = { m = m.copy(strip_prefix = it) },
                    placeholder = stringResource(R.string.claude_providers_page_e_g_models),
                    imeAction = ImeAction.Done,
                    showDivider = false
                )
            }

            DsAnchoredChoiceRow(
                title = stringResource(R.string.claude_providers_page_pagination),
                options = listOf(
                    DsSegmentOption("", stringResource(R.string.agclio_claude_provider_auto_detect)),
                    DsSegmentOption("none", stringResource(R.string.agclio_claude_provider_no_pagination)),
                    DsSegmentOption("cursor", stringResource(R.string.agclio_claude_provider_cursor)),
                    DsSegmentOption("token", stringResource(R.string.agclio_claude_provider_page_token)),
                    DsSegmentOption("next_url", stringResource(R.string.agclio_claude_provider_next_url))
                ),
                selected = m.pagination,
                onSelect = { m = m.copy(pagination = it) }
            )
            val paginationOrder = listOf("", "none", "cursor", "token", "next_url")
            DsMorphingContent(
                targetState = m.pagination,
                modifier = Modifier.fillMaxWidth(),
                direction = { from, to -> paginationOrder.indexOf(to).compareTo(paginationOrder.indexOf(from)) },
                label = "claude_models_pagination"
            ) { pagination ->
                DsSpacedColumn(
                    modifier = Modifier.fillMaxWidth(),
                    verticalSpacing = 8.dp
                ) {
                    Text(
                        when (pagination) {
                            "" -> stringResource(R.string.agclio_claude_provider_auto_page_help) +
                                (raw?.takeIf { it.pages > 0 }?.let {
                                    " " + stringResource(
                                        R.string.agclio_claude_provider_last_page_run,
                                        pluralStringResource(R.plurals.agclio_claude_provider_pages, it.pages, it.pages),
                                        it.pagination.ifBlank { stringResource(R.string.agclio_claude_provider_no_field) },
                                    )
                                } ?: "")
                            "none" -> stringResource(R.string.claude_providers_page_only_the_first_page_is_read)
                            "cursor" -> stringResource(R.string.claude_providers_page_while_the_flag_is_true_the_next)
                            "token" -> stringResource(R.string.claude_providers_page_the_next_request_sends_the_token_from)
                            else -> stringResource(R.string.claude_providers_page_the_next_request_goes_to_the_url)
                        },
                        style = AgclioDesign.typography.rowSubtitle, color = muted
                    )
                    if (pagination != "none") {
                        DsFormGroup {
                            if (pagination == "cursor") {
                                SuggestField(m.more_field, { m = m.copy(more_field = it) }, stringResource(R.string.agclio_claude_provider_more_field), topKeys, "has_more")
                            }
                            if (pagination == "cursor" || pagination == "token" || pagination == "next_url") {
                                SuggestField(
                                    m.next_field, { m = m.copy(next_field = it) },
                                    when (pagination) { "cursor" -> stringResource(R.string.agclio_claude_provider_last_id_field); "token" -> stringResource(R.string.agclio_claude_provider_token_field); else -> stringResource(R.string.agclio_claude_provider_url_field) },
                                    topKeys, stringResource(R.string.agclio_claude_provider_default_field)
                                )
                            }
                            if (pagination == "cursor" || pagination == "token") {
                                DsFormFieldRow(
                                    label = stringResource(R.string.claude_providers_page_query_parameter_to_send_it_in),
                                    value = m.page_param,
                                    onValueChange = { m = m.copy(page_param = it) },
                                    placeholder = if (pagination == "cursor") "after_id" else "page_token",
                                    imeAction = ImeAction.Next
                                )
                            }
                            DsFormFieldRow(
                                label = stringResource(R.string.claude_providers_page_page_size_optional),
                                value = sizeText,
                                onValueChange = { sizeText = it; m = m.copy(page_size = it.toIntOrNull() ?: 0) },
                                placeholder = stringResource(R.string.claude_providers_page_provider_s_default),
                                digitsOnly = true,
                                maxLength = 6,
                                imeAction = if (m.page_size > 0) ImeAction.Next else ImeAction.Done,
                                showDivider = m.page_size > 0
                            )
                            DsExpandableContent(expanded = m.page_size > 0) {
                                DsFormFieldRow(
                                    label = stringResource(R.string.claude_providers_page_parameter_name_for_the_page_size),
                                    value = m.limit_param,
                                    onValueChange = { m = m.copy(limit_param = it) },
                                    placeholder = "limit",
                                    imeAction = ImeAction.Done,
                                    showDivider = false
                                )
                            }
                        }
                    }
                }
            }
            Text(stringResource(R.string.claude_providers_page_at_most_100_pages_20_000_models), style = AgclioDesign.typography.rowSubtitle, color = muted)
            DsButton(
                text = stringResource(R.string.claude_providers_page_reset),
                onClick = { m = ClaudeModelsMapping(); sizeText = "" },
                kind = DsButtonKind.TEXT
            )
        }
    }
}
