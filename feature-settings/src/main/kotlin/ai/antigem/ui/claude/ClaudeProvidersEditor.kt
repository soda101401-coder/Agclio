package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeSessionFacade
import ai.antigem.data.agent.claude.ClaudeFetchRaw
import ai.antigem.data.agent.claude.ClaudeModelsMapping
import ai.antigem.data.agent.claude.ClaudeProvider
import ai.antigem.data.agent.claude.ClaudeProviderModel
import ai.antigem.data.agent.claude.ClaudeProviderTestResult
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.QuotaAmber
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.designsystem.DsAnchoredChoiceMenu
import ai.antigem.ui.designsystem.DsChoiceMenuOption
import ai.antigem.ui.designsystem.DsFormFieldRow
import ai.antigem.ui.designsystem.DsFormGroup
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsOptionRow
import ai.antigem.ui.designsystem.DsPasswordFormFieldRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSectionFooter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

// ---------------------------------------------------------------- editor

/** "128k" / "1.5m" / "200000" → tokens; blank → 0; null when it is not a number. */
internal fun parseTokens(text: String): Long? {
    val t = text.trim().lowercase().replace(",", "").replace("_", "")
    if (t.isEmpty()) return 0
    val mult = when {
        t.endsWith("m") -> 1_000_000.0
        t.endsWith("k") -> 1000.0
        else -> 1.0
    }
    val n = t.trimEnd('k', 'm').toDoubleOrNull() ?: return null
    return (n * mult).toLong().takeIf { it >= 0 }
}

private fun headersText(h: Map<String, String>) = h.entries.joinToString("\n") { "${it.key}: ${it.value}" }
private fun envText(e: Map<String, String>) = e.entries.joinToString("\n") { "${it.key}=${it.value}" }

private fun parsePairs(text: String, separator: Char, invalidMessage: String): Pair<Map<String, String>, String?> {
    val out = linkedMapOf<String, String>()
    text.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
        val i = line.indexOf(separator)
        if (i <= 0) return emptyMap<String, String>() to invalidMessage
        out[line.substring(0, i).trim()] = line.substring(i + 1).trim()
    }
    return out to null
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ProviderEditor(
    initial: ClaudeProvider,
    backend: ClaudeSessionFacade,
    note: String?,
    onDismiss: () -> Unit,
    onSave: (ClaudeProvider, (String?) -> Unit) -> Unit
) {
    val isNew = initial.id.isBlank()
    val context = LocalContext.current
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    var name by remember { mutableStateOf(initial.name) }
    var baseUrl by remember { mutableStateOf(initial.base_url) }
    var key by remember { mutableStateOf("") }
    var authMode by remember { mutableStateOf(initial.auth_mode.ifBlank { "bearer" }) }
    var modelsUrl by remember { mutableStateOf(initial.models_url) }
    var smallModel by remember { mutableStateOf(initial.small_model) }
    var models by remember { mutableStateOf(initial.models) }
    var sendThinking by remember { mutableStateOf(initial.thinking_budget > 0) }
    var budgetText by remember { mutableStateOf(if (initial.thinking_budget > 0) initial.thinking_budget.toString() else "16000") }
    var timeoutText by remember { mutableStateOf(if (initial.timeout_sec > 0) initial.timeout_sec.toString() else "") }
    var disableBetas by remember { mutableStateOf(initial.disable_betas) }
    // blank = the default (3), 0 = never retry, 1..10
    var retriesText by remember { mutableStateOf(if (initial.max_retries > 0) initial.max_retries.toString() else if (initial.max_retries < 0) "0" else "") }
    var defaultCtxText by remember { mutableStateOf(if (initial.default_context > 0) initial.default_context.toString() else "") }
    var defaultOutText by remember { mutableStateOf(if (initial.default_max_output > 0) initial.default_max_output.toString() else "") }
    var headers by remember { mutableStateOf(headersText(initial.headers)) }
    var env by remember { mutableStateOf(envText(initial.extra_env)) }
    var newModel by remember { mutableStateOf("") }
    var freeOnly by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<ClaudeProviderTestResult?>(null) }
    var fetching by remember { mutableStateOf(false) }
    var fetched by remember { mutableStateOf<List<ClaudeProviderModel>?>(null) }
    var fetchRaw by remember { mutableStateOf<ClaudeFetchRaw?>(null) }
    var fetchError by remember { mutableStateOf<String?>(null) }
    var fetchNote by remember { mutableStateOf<String?>(null) }
    var showRaw by remember { mutableStateOf(false) }
    var mapping by remember { mutableStateOf(initial.models_map) }
    var showMapping by remember { mutableStateOf(false) }
    var editingModel by remember { mutableStateOf<ClaudeProviderModel?>(null) }
    val openRouter = baseUrl.contains("openrouter.ai")
    // the provider-level defaults as typed so far: model rows and the model editor resolve their labels against it
    val draft = initial.copy(
        default_context = parseTokens(defaultCtxText) ?: 0,
        default_max_output = parseTokens(defaultOutText) ?: 0,
        thinking_budget = if (sendThinking) budgetText.trim().toIntOrNull() ?: 0 else 0
    )

    /** The provider as the form shows it, or the first problem with it. */
    fun build(map: ClaudeModelsMapping? = mapping): Pair<ClaudeProvider?, String?> {
        val (h, hErr) = parsePairs(headers, ':', context.getString(R.string.agclio_claude_provider_headers_format))
        if (hErr != null) return null to hErr
        val (e, eErr) = parsePairs(env, '=', context.getString(R.string.agclio_claude_provider_env_format))
        if (eErr != null) return null to eErr
        val budget = if (sendThinking) budgetText.trim().toIntOrNull() else 0
        if (budget == null || (budget != 0 && budget < 1024)) return null to context.getString(R.string.agclio_claude_provider_invalid_thinking)
        val timeout = if (timeoutText.isBlank()) 0 else timeoutText.trim().toIntOrNull() ?: return null to context.getString(R.string.agclio_claude_provider_invalid_timeout)
        val retriesRaw = retriesText.trim().toIntOrNull()
        if (retriesText.isNotBlank() && (retriesRaw == null || retriesRaw !in 0..10)) return null to context.getString(R.string.agclio_claude_provider_invalid_retries)
        // 0 (blank) = the default, -1 = never retry
        val retries: Int = when {
            retriesText.isBlank() -> 0
            retriesRaw == 0 -> -1
            else -> retriesRaw ?: 0
        }
        val defCtx = parseTokens(defaultCtxText) ?: return null to context.getString(R.string.agclio_claude_provider_invalid_context)
        val defOut = parseTokens(defaultOutText) ?: return null to context.getString(R.string.agclio_claude_provider_invalid_output)
        return initial.copy(
            name = name, base_url = baseUrl, api_key = key.ifBlank { null }, auth_mode = authMode,
            models_url = if (openRouter) "" else modelsUrl, small_model = smallModel, models = models,
            headers = h, extra_env = e, timeout_sec = timeout, thinking_budget = budget, disable_betas = disableBetas,
            default_context = defCtx, default_max_output = defOut, models_map = map, max_retries = retries
        ) to null
    }

    /** Fetches the provider's model list with the form's values; [map] overrides the saved field mapping (Apply & fetch). */
    fun runFetch(map: ClaudeModelsMapping? = mapping) {
        val (p, err) = build(map)
        if (p == null) {
            error = err
            return
        }
        error = null
        fetchError = null
        fetchNote = null
        fetching = true
        backend.fetchFormModels(p, freeOnly = openRouter && freeOnly) { out ->
            fetching = false
            fetchRaw = out.raw
            fetchError = out.error
            when {
                out.error != null -> Unit
                out.models.isNotEmpty() -> {
                    fetched = out.models
                    out.raw?.paging_error?.takeIf { it.isNotBlank() }?.let {
                        AppToastHelper.showToast(context.getString(R.string.agclio_claude_provider_partial_fetch, it), longDuration = true)
                    }
                }
                else -> {
                    val raw = out.raw
                    fetchNote = when {
                        raw != null && raw.entries > 0 && openRouter && freeOnly ->
                            context.getString(R.string.agclio_claude_provider_no_usable_filtered, raw.entries)
                        raw != null && raw.entries > 0 ->
                            context.getString(R.string.agclio_claude_provider_no_usable, raw.entries)
                        raw != null && raw.status > 0 ->
                            context.getString(R.string.agclio_claude_provider_no_models_http, raw.status)
                        else -> context.getString(R.string.agclio_claude_provider_no_models)
                    }
                }
            }
        }
    }

    fun runTest(model: String) {
        val (p, err) = build()
        if (p == null) {
            testResult = ClaudeProviderTestResult(error = err.orEmpty())
            return
        }
        testing = true
        testResult = null
        backend.testProvider(p, model) { res ->
            testing = false
            testResult = res
        }
    }

    ai.antigem.ui.settings.SettingsEditor(
        title = if (isNew) stringResource(R.string.claude_providers_page_add_provider) else stringResource(R.string.claude_providers_page_edit, initial.name.toString()),
        onBack = { if (!saving) onDismiss() },
        canSave = !saving && name.isNotBlank() && baseUrl.isNotBlank() && (!isNew || key.isNotBlank()),
        onSave = {
            val (p, err) = build()
            if (p == null) {
                error = err
            } else {
                saving = true
                error = null
                onSave(p) { e ->
                    saving = false
                    error = e
                }
            }
        }
    ) {
        note?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = muted) }
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

        // ---- connection
        EditorSection(stringResource(R.string.agclio_claude_provider_connection)) {
            DsFormGroup {
                DsFormFieldRow(
                    label = stringResource(R.string.browser_screen_name),
                    value = name,
                    onValueChange = { name = it },
                    placeholder = stringResource(R.string.agclio_claude_provider_provider_example),
                    required = true,
                    imeAction = ImeAction.Next
                )
                DsFormFieldRow(
                    label = stringResource(R.string.claude_providers_page_base_url),
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    placeholder = "https://api.example.com/anthropic",
                    supportingText = stringResource(R.string.claude_providers_page_claude_code_calls_base_url_v1_messages),
                    isUrl = true,
                    required = true,
                    imeAction = ImeAction.Next
                )
                DsPasswordFormFieldRow(
                    label = stringResource(R.string.claude_providers_page_api_key),
                    value = key,
                    onValueChange = { key = it },
                    showDescription = stringResource(R.string.agclio_claude_provider_show),
                    hideDescription = stringResource(R.string.agclio_claude_provider_hide),
                    supportingText = if (isNew) "sk-…" else stringResource(R.string.claude_providers_page_unchanged, (initial.api_key_hint ?: "saved").toString()),
                    required = isNew,
                    imeAction = ImeAction.Done,
                    showDivider = false
                )
            }
            DsOptionRow(
                title = stringResource(R.string.claude_providers_page_how_the_key_is_sent),
                options = listOf(
                    DsSegmentOption("bearer", stringResource(R.string.agclio_claude_provider_bearer)),
                    DsSegmentOption("x-api-key", stringResource(R.string.agclio_claude_provider_x_api_key))
                ),
                selected = authMode,
                onSelect = { authMode = it },
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                if (authMode == "bearer") stringResource(R.string.claude_providers_page_authorization_bearer_key_anthropic_auth_token_used)
                else stringResource(R.string.claude_providers_page_x_api_key_key_anthropic_api_key),
                style = AgclioDesign.typography.rowSubtitle, color = muted
            )
            AgentSettingAction(
                title = stringResource(R.string.claude_providers_page_test_connection),
                icon = DsRoundedIcons.Gauge,
                enabled = !testing && baseUrl.isNotBlank(),
                busy = testing,
                onClick = { runTest(models.firstOrNull()?.id ?: newModel.trim()) },
            )
            Text(
                stringResource(R.string.claude_providers_page_sends_one_short_message_to_with_these, (models.firstOrNull()?.id ?: stringResource(R.string.agclio_claude_provider_model_below)).toString()),
                style = AgclioDesign.typography.rowSubtitle, color = muted
            )
            testResult?.let { TestResultView(it) }
        }

        // ---- models
        EditorSection(stringResource(R.string.agclio_claude_provider_models_count, models.size), stringResource(R.string.agclio_claude_provider_model_guide)) {
            if (!openRouter) {
                DsFormGroup {
                    DsFormFieldRow(
                        label = stringResource(R.string.claude_providers_page_models_url_optional),
                        value = modelsUrl,
                        onValueChange = { modelsUrl = it },
                        placeholder = "https://api.example.com/v1/models",
                        isUrl = true,
                        imeAction = ImeAction.Done,
                        showDivider = false
                    )
                }
            } else {
                DsSettingsRow(
                    title = stringResource(R.string.claude_providers_page_only_free_models_that_can_call_tools),
                    onClick = { freeOnly = !freeOnly },
                    trailing = {
                        DsSwitch(checked = freeOnly, onCheckedChange = { freeOnly = it })
                    }
                )
            }
            val canFetch = openRouter || modelsUrl.isNotBlank()
            DsSettingsGroup(if (fetchRaw != null) 3 else 2) { idx ->
                when (idx) {
                    0 -> DsSettingsRow(
                        title = stringResource(R.string.claude_providers_page_fetch_the_provider_s_list),
                        subtitle = if (fetching) stringResource(R.string.agclio_claude_provider_fetching) else null,
                        icon = DsRoundedIcons.Download,
                        showChevron = true,
                        enabled = canFetch && !fetching && baseUrl.isNotBlank(),
                        onClick = { runFetch() },
                    )
                    1 -> DsSettingsRow(
                        title = if (mapping == null) stringResource(R.string.claude_providers_page_field_mapping_pagination) else stringResource(R.string.claude_providers_page_field_mapping_pagination_customised),
                        icon = DsRoundedIcons.Settings,
                        showChevron = true,
                        enabled = canFetch,
                        onClick = { showMapping = true },
                    )
                    else -> DsSettingsRow(
                        title = stringResource(R.string.claude_providers_page_show_the_raw_response),
                        icon = DsRoundedIcons.Code,
                        showChevron = true,
                        onClick = { showRaw = true },
                    )
                }
            }
            fetchError?.let { msg ->
                DsHintBanner(text = stringResource(R.string.claude_providers_page_could_not_fetch_the_models) + "\n" + msg, tone = DsStatusTone.DANGER)
            }
            fetchNote?.let { msg ->
                DsHintBanner(text = stringResource(R.string.claude_providers_page_no_models_to_add) + "\n" + msg, tone = DsStatusTone.WARNING)
            }
            if (!canFetch) Text(stringResource(R.string.claude_providers_page_set_a_models_url_to_fetch_the), style = AgclioDesign.typography.rowSubtitle, color = muted)
            if (isNew && key.isBlank() && canFetch) Text(stringResource(R.string.claude_providers_page_enter_the_api_key_first), style = AgclioDesign.typography.rowSubtitle, color = muted)

            models.forEach { m ->
                val displayName = m.name?.takeIf { it.isNotBlank() }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).clickable { editingModel = m }.padding(vertical = 4.dp)) {
                        Text(displayName ?: m.id, style = AgclioDesign.typography.rowSubtitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(
                                m.id.takeIf { displayName != null && displayName != m.id },
                                m.localizedClaudeContextLabel(draft) ?: stringResource(R.string.agclio_claude_provider_unknown_context),
                                m.localizedClaudeThinkingLabel(draft),
                                stringResource(R.string.agclio_claude_provider_supports_reasoning).takeIf { m.can_think }
                            ).joinToString(" · "),
                            style = AgclioDesign.typography.codeInline,
                            color = if (m.localizedClaudeContextLabel(draft) != null) muted else QuotaAmber
                        )
                    }
                    DsIconButton(
                        icon = DsRoundedIcons.Gauge,
                        label = stringResource(R.string.claude_providers_page_test),
                        iconSize = 16.dp,
                        enabled = !testing,
                        onClick = { runTest(m.id) },
                    )
                    DsIconButton(icon = DsRoundedIcons.Edit, label = stringResource(R.string.claude_providers_page_edit_model), iconSize = 16.dp, onClick = { editingModel = m })
                    DsIconButton(icon = DsRoundedIcons.Close, label = stringResource(R.string.claude_providers_page_remove_model), iconSize = 16.dp, onClick = { models = models - m })
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                DsTextField(
                    value = newModel,
                    onValueChange = { newModel = it },
                    placeholder = stringResource(R.string.agclio_claude_provider_example_id),
                    modifier = Modifier.weight(1f)
                )
                DsIconButton(
                    icon = DsRoundedIcons.Add,
                    label = stringResource(R.string.claude_providers_page_add_model),
                    tint = MaterialTheme.colorScheme.onSurface,
                    enabled = newModel.isNotBlank() && newModel.none { it.isWhitespace() } && models.none { it.id == newModel.trim() },
                    onClick = {
                        models = models + ClaudeProviderModel(newModel.trim())
                        newModel = ""
                    }
                )
            }
        }

        // ---- behaviour
        EditorSection(stringResource(R.string.agclio_claude_provider_behavior)) {
            ModelIdField(
                value = smallModel, onValueChange = { smallModel = it }, models = models,
                label = stringResource(R.string.agclio_claude_provider_background_model), placeholder = stringResource(R.string.agclio_claude_provider_background_help)
            )
            Text(
                stringResource(R.string.claude_providers_page_sonnet_opus_and_subagent_requests_are_always),
                style = AgclioDesign.typography.rowSubtitle, color = muted
            )
            DsSettingsRow(
                title = stringResource(R.string.claude_providers_page_send_a_thinking_budget),
                subtitle = stringResource(R.string.claude_providers_page_off_thinking_in_the_chat_never_sends),
                onClick = { sendThinking = !sendThinking },
                trailing = {
                    DsSwitch(checked = sendThinking, onCheckedChange = { sendThinking = it })
                }
            )
            if (sendThinking) {
                DsFormGroup {
                    DsFormFieldRow(
                        label = stringResource(R.string.claude_providers_page_thinking_budget_tokens),
                        value = budgetText,
                        onValueChange = { budgetText = it },
                        unit = "tokens",
                        digitsOnly = true,
                        maxLength = 7,
                        imeAction = ImeAction.Done,
                        placeholder = "16000",
                        showDivider = false
                    )
                }
            }
            Text(
                stringResource(R.string.claude_providers_page_this_is_the_provider_s_default_any),
                style = AgclioDesign.typography.rowSubtitle, color = muted
            )
            Text(stringResource(R.string.claude_providers_page_defaults_for_models_without_their_own_size), style = AgclioDesign.typography.rowTitle)
            DsFormGroup {
                DsFormFieldRow(
                    label = stringResource(R.string.claude_providers_page_default_context_window),
                    value = defaultCtxText,
                    onValueChange = { defaultCtxText = it },
                    isError = parseTokens(defaultCtxText) == null,
                    unit = "tokens",
                    placeholder = stringResource(R.string.claude_providers_page_e_g_128k_blank_unknown),
                    imeAction = ImeAction.Next
                )
                DsFormFieldRow(
                    label = stringResource(R.string.claude_providers_page_default_max_output),
                    value = defaultOutText,
                    onValueChange = { defaultOutText = it },
                    isError = parseTokens(defaultOutText) == null,
                    unit = "tokens",
                    placeholder = stringResource(R.string.claude_providers_page_e_g_8k_blank_unknown),
                    imeAction = ImeAction.Next
                )
                DsFormFieldRow(
                    label = stringResource(R.string.claude_providers_page_request_timeout_seconds_optional),
                    value = timeoutText,
                    onValueChange = { timeoutText = it },
                    placeholder = stringResource(R.string.claude_providers_page_default),
                    unit = "s",
                    digitsOnly = true,
                    maxLength = 5,
                    imeAction = ImeAction.Next
                )
                DsFormFieldRow(
                    label = stringResource(R.string.claude_providers_page_retries_when_a_request_fails_0_10),
                    value = retriesText,
                    onValueChange = { retriesText = it },
                    placeholder = stringResource(R.string.claude_providers_page_default_3),
                    supportingText = stringResource(R.string.claude_providers_page_rate_limits_rejected_keys_and_network_errors),
                    digitsOnly = true,
                    maxLength = 2,
                    imeAction = ImeAction.Done,
                    showDivider = false
                )
            }
            DsSettingsRow(
                title = stringResource(R.string.claude_providers_page_disable_experimental_betas),
                subtitle = stringResource(R.string.claude_providers_page_turn_on_if_the_provider_answers_400),
                onClick = { disableBetas = !disableBetas },
                trailing = {
                    DsSwitch(checked = disableBetas, onCheckedChange = { disableBetas = it })
                }
            )
        }

        // ---- advanced
        EditorSection(stringResource(R.string.agclio_claude_provider_advanced)) {
            DsTextField(
                value = headers,
                onValueChange = { headers = it },
                label = stringResource(R.string.claude_providers_page_headers_one_per_line),
                singleLine = false,
                minLines = 2,
                maxLines = 6,
                placeholder = stringResource(R.string.claude_providers_page_x_title_agclio_http_referer_https_example),
                modifier = Modifier.fillMaxWidth()
            )
            DsTextField(
                value = env,
                onValueChange = { env = it },
                label = stringResource(R.string.claude_providers_page_environment_name_value_one_per_line),
                singleLine = false,
                minLines = 2,
                maxLines = 6,
                placeholder = "CLAUDE_CODE_MAX_OUTPUT_TOKENS=8192",
                modifier = Modifier.fillMaxWidth()
            )
            Text(stringResource(R.string.claude_providers_page_these_win_over_everything_above_so_they), style = AgclioDesign.typography.rowSubtitle, color = muted)
        }
        SettingsSectionFooter(stringResource(R.string.claude_providers_page_changes_apply_the_next_time_a_chat))
    }

    editingModel?.let { m ->
        ModelEditDialog(m, draft, onDismiss = { editingModel = null }) { updated ->
            models = models.map { if (it.id == m.id) updated else it }
            editingModel = null
        }
    }

    if (showRaw) fetchRaw?.let { raw -> RawResponseDialog(raw, onDismiss = { showRaw = false }) }

    if (showMapping) {
        ModelsMappingDialog(
            raw = fetchRaw, initial = mapping ?: ClaudeModelsMapping(),
            onDismiss = { showMapping = false }
        ) { chosen ->
            val saved = chosen.takeIf { it != ClaudeModelsMapping() }
            mapping = saved
            showMapping = false
            runFetch(saved)
        }
    }

    fetched?.let { list ->
        FetchedModelsDialog(initial.name.ifBlank { name }, list, models, onDismiss = { fetched = null }) { picked ->
            // fill in sizes the saved models lack, then add the new ones
            val bySize = list.associateBy { it.id }
            models = models.map { m ->
                val f = bySize[m.id]
                if (f != null && (m.context_length == 0L || (f.can_think && !m.can_think))) {
                    m.copy(
                        context_length = m.context_length.takeIf { it > 0 } ?: f.context_length,
                        max_output_tokens = m.max_output_tokens.takeIf { it > 0 } ?: f.max_output_tokens,
                        can_think = m.can_think || f.can_think
                    )
                } else m
            } + picked.filter { p -> models.none { it.id == p.id } }
            fetched = null
        }
    }
}

@Composable
private fun EditorSection(title: String, subtitle: String? = null, content: @Composable () -> Unit) {
    SettingsSection(title = title, footer = subtitle) {
        SettingsContentCard {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        }
    }
}

/** A text field for a model id with a dropdown of the provider's models (typing any id still works). */
@Composable
private fun ModelIdField(
    value: String,
    onValueChange: (String) -> Unit,
    models: List<ClaudeProviderModel>,
    label: String,
    placeholder: String
) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        DsFormGroup {
            DsFormFieldRow(
                label = label,
                value = value,
                onValueChange = onValueChange,
                placeholder = placeholder,
                imeAction = ImeAction.Done,
                showDivider = false,
                trailingIcon = if (models.isNotEmpty()) {
                    {
                        DsIconButton(
                            icon = DsRoundedIcons.Down,
                            label = stringResource(R.string.claude_providers_page_choose_from_the_provider_s_models),
                            onClick = { open = !open }
                        )
                    }
                } else null
            )
        }
        DsAnchoredChoiceMenu(
            expanded = open,
            options = buildList {
                add(
                    DsChoiceMenuOption(
                        id = "",
                        label = stringResource(R.string.claude_providers_page_same_as_the_chat_s_model),
                    )
                )
                models.forEach { m ->
                    val name = m.name?.takeIf { it.isNotBlank() }
                    add(DsChoiceMenuOption(id = m.id, label = name ?: m.id, subtitle = m.id.takeIf { name != null && name != m.id }))
                }
            },
            selectedId = value,
            onSelect = { onValueChange(it) },
            onDismissRequest = { open = false },
            maxMenuWidth = 280.dp,
        )
    }
}
