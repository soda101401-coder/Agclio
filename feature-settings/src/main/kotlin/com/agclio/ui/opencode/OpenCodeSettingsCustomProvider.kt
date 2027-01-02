package com.agclio.ui.opencode
import com.agclio.ui.designsystem.DsEmptyState
import com.agclio.ui.designsystem.DsEmptyStateKind

import com.agclio.core.resources.R
import com.agclio.data.agent.opencode.OpenCodeSessionFacade
import com.agclio.data.agent.opencode.OpenCodeCustomModel
import com.agclio.data.agent.opencode.OpenCodeCustomProvider
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.BrandLogo
import com.agclio.ui.components.BrandLogoTone
import com.agclio.ui.components.BrandMarks
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsActionSearchField
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsCheckbox
import com.agclio.ui.designsystem.DsDisclosureHeader
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsFormFieldRow
import com.agclio.ui.designsystem.DsFormGroup
import com.agclio.ui.designsystem.DsHintBanner
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsPasswordFormFieldRow
import com.agclio.ui.designsystem.DsPresetChip
import com.agclio.ui.designsystem.DsCategoryStrip
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSearchField
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsStatusTone
import com.agclio.ui.designsystem.DsTopBarExpandCard
import com.agclio.ui.settings.SettingsContentCard
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private fun openCodeCustomModelIds(input: String): List<String> =
    input.split(',', '\n').map(String::trim).filter(String::isNotEmpty).distinct()

/** Which of a provider's models the list shows. */
private enum class ModelFilter(val labelRes: Int) {
    ALL(R.string.open_code_custom_provider_all),
    ADDED(R.string.open_code_custom_provider_added),
    IMAGES(R.string.open_code_custom_provider_images),
    REASONING(R.string.open_code_custom_provider_reasoning)
}

/**
 * A single custom provider draft and save action. The compact create card can open the same
 * detailed editor used for existing providers, without giving up its draft or pasting model IDs again.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OpenCodeCustomProviderEditor(
    backend: OpenCodeSessionFacade,
    initial: OpenCodeCustomProvider,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
    expanded: Boolean? = null,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val isNew = initial.id.isBlank()
    var name by remember { mutableStateOf(initial.name) }
    var kind by remember { mutableStateOf(initial.kind.ifBlank { "openai" }) }
    var baseUrl by remember { mutableStateOf(initial.base_url) }
    var apiKey by remember { mutableStateOf("") }
    // the models that will be saved, by id
    val models = remember { mutableStateMapOf<String, OpenCodeCustomModel>().apply { initial.models.forEach { put(it.id, it) } } }
    var fetched by remember { mutableStateOf<List<OpenCodeCustomModel>>(emptyList()) }
    var newModel by remember { mutableStateOf("") }
    var quickModelInput by remember { mutableStateOf("") }
    var showModelEditor by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ModelFilter.ALL) }
    var fetching by remember { mutableStateOf(false) }
    var hasFetched by remember { mutableStateOf(false) }
    var discoveryRevision by remember { mutableStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var keyExpanded by remember(expanded) { mutableStateOf(apiKey.isNotBlank()) }
    val quickModelIds = remember(quickModelInput) { openCodeCustomModelIds(quickModelInput) }
    val canSave = !saving && name.isNotBlank() && baseUrl.isNotBlank() &&
        (models.isNotEmpty() || quickModelIds.isNotEmpty())
    LaunchedEffect(expanded) {
        if (expanded == false) showModelEditor = false
        if (expanded == true) error = null
    }

    // every model the list can show: the endpoint's, then the saved or hand-added ones it does not list
    val rows by remember {
        derivedStateOf {
            val fetchedIds = fetched.mapTo(HashSet()) { it.id }
            fetched + models.values.filter { it.id !in fetchedIds }.sortedBy { it.id.lowercase() }
        }
    }
    val shown by remember {
        derivedStateOf {
            val q = query.trim()
            rows.filter { m ->
                val cur = models[m.id] ?: m
                (q.isEmpty() || m.id.contains(q, true) || m.name?.contains(q, true) == true) && when (filter) {
                    ModelFilter.ALL -> true
                    ModelFilter.ADDED -> models.containsKey(m.id)
                    ModelFilter.IMAGES -> cur.images
                    ModelFilter.REASONING -> cur.reasoning
                }
            }
        }
    }

    fun invalidateDiscovery() {
        discoveryRevision++
        fetched = emptyList()
        hasFetched = false
        error = null
    }

    fun fetch() {
        val revision = discoveryRevision
        val requestedKind = kind
        val requestedUrl = baseUrl.trim()
        val requestedKey = apiKey.trim()
        fetching = true
        error = null
        scope.launch {
            try {
                val result = backend.client.fetchModels(requestedKind, requestedUrl, requestedKey, initial.id)
                if (revision != discoveryRevision) return@launch
                result
                    .onSuccess { list ->
                        fetched = list.distinctBy { it.id }
                        when {
                            list.isEmpty() -> error = context.getString(R.string.open_code_custom_provider_no_models_from_endpoint)
                            // nothing chosen yet (a new provider): every model the endpoint lists is on; untick the unwanted ones
                            isNew && models.isEmpty() && !hasFetched -> fetched.forEach { models[it.id] = it }
                            // Saved and manually edited capabilities remain authoritative on refresh.
                            else -> fetched.forEach { f ->
                                models[f.id]?.let { o ->
                                    models[f.id] = o.copy(
                                        context_length = o.context_length?.takeIf { it > 0 } ?: f.context_length,
                                        max_output_tokens = o.max_output_tokens?.takeIf { it > 0 } ?: f.max_output_tokens,
                                        detected = f.detected ?: o.detected
                                    )
                                }
                            }
                        }
                        if (list.isNotEmpty()) hasFetched = true
                    }
                    .onFailure {
                        error = it.message?.takeIf(String::isNotBlank) ?: context.getString(R.string.open_code_custom_provider_fetch_failed)
                    }
            } finally {
                fetching = false
            }
        }
    }

    fun addModels(ids: List<String>) {
        ids.forEach { id -> if (!models.containsKey(id)) models[id] = OpenCodeCustomModel(id) }
    }

    fun save() {
        if (saving || !canSave) return
        val pendingModels = quickModelIds.filterNot(models::containsKey).map { OpenCodeCustomModel(it) }
        val request = initial.copy(
            name = name.trim(), kind = kind, base_url = baseUrl.trim(), api_key = apiKey.trim().ifBlank { null },
            models = (models.values + pendingModels).sortedBy { it.id.lowercase() },
        )
        saving = true
        error = null
        scope.launch {
            try {
                backend.client.saveCustomProvider(request)
                    .onSuccess {
                        openCodeSettingsToast(context.getString(R.string.open_code_custom_provider_saved, it.name))
                        if (expanded != null) {
                            name = ""
                            baseUrl = ""
                            apiKey = ""
                            quickModelInput = ""
                            newModel = ""
                            query = ""
                            filter = ModelFilter.ALL
                            models.clear()
                            invalidateDiscovery()
                            showModelEditor = false
                        }
                        onSaved()
                    }
                    .onFailure {
                        error = it.message?.takeIf(String::isNotBlank)
                            ?: context.getString(R.string.open_code_custom_provider_save_failed)
                    }
            } finally {
                saving = false
            }
        }
    }

    val passwordField: @Composable () -> Unit = {
        DsPasswordFormFieldRow(
            label = stringResource(R.string.open_code_custom_provider_api_key),
            value = apiKey,
            onValueChange = {
                if (apiKey != it) {
                    apiKey = it
                    invalidateDiscovery()
                }
            },
            supportingText = if (!isNew && initial.has_api_key) {
                val hint = initial.api_key_hint ?: stringResource(R.string.open_code_custom_provider_saved_key)
                stringResource(R.string.open_code_custom_provider_keep_key, hint)
            } else {
                stringResource(R.string.open_code_custom_provider_local_key_hint)
            },
            showDescription = stringResource(R.string.open_code_custom_provider_show_key),
            hideDescription = stringResource(R.string.open_code_custom_provider_hide_key),
            imeAction = ImeAction.Done,
            enabled = !saving,
            showDivider = false
        )
    }
    val fields: @Composable (Boolean) -> Unit = { compact ->
        val detectedMark = remember(name, baseUrl) { BrandMarks.forProvider(name, baseUrl) }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            if (detectedMark != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    BrandLogo(spec = detectedMark, size = 20.dp, tone = BrandLogoTone.BrandColor)
                    Text(
                        text = name.ifBlank { stringResource(R.string.open_code_custom_provider_provider_fallback) },
                        style = AgclioDesign.typography.rowTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            DsOptionRow(
                title = stringResource(R.string.agclio_dsh_models_protocol),
                options = listOf(
                    DsSegmentOption("openai", stringResource(R.string.open_code_custom_provider_openai_compatible)),
                    DsSegmentOption("anthropic", "Anthropic")
                ),
                selected = kind,
                onSelect = {
                    if (!saving && kind != it) {
                        kind = it
                        invalidateDiscovery()
                    }
                }
            )
            DsFormGroup {
                DsFormFieldRow(
                    label = stringResource(R.string.open_code_custom_provider_name),
                    value = name,
                    enabled = !saving,
                    onValueChange = { name = it },
                    placeholder = stringResource(R.string.open_code_custom_provider_provider_example),
                    required = true,
                    imeAction = ImeAction.Next
                )
                DsFormFieldRow(
                    label = stringResource(R.string.claude_providers_page_base_url),
                    value = baseUrl,
                    enabled = !saving,
                    onValueChange = {
                        if (baseUrl != it) {
                            baseUrl = it
                            invalidateDiscovery()
                        }
                    },
                    placeholder = if (kind == "anthropic") "https://api.example.com/v1" else "http://localhost:11434/v1",
                    isUrl = true,
                    required = true,
                    imeAction = ImeAction.Next,
                    showDivider = !compact,
                )
                if (!compact) passwordField()
            }
            if (compact) {
                DsDisclosureHeader(
                    title = stringResource(R.string.extension_form_optional_key),
                    expanded = keyExpanded,
                    summary = stringResource(R.string.extension_form_configured).takeIf { apiKey.isNotBlank() },
                    onToggle = { if (!saving) keyExpanded = !keyExpanded },
                    compact = true,
                )
                DsExpandableContent(expanded = keyExpanded) { DsFormGroup { passwordField() } }
            }
        }
    }
    if (expanded != null) {
        DsTopBarExpandCard(
            expanded = expanded,
            title = stringResource(R.string.open_code_custom_provider_add_title),
            label = "opencode_add_custom_provider_card",
        ) {
            fields(true)
            DsFormGroup {
                DsFormFieldRow(
                    label = stringResource(R.string.open_code_custom_provider_model_id),
                    value = quickModelInput,
                    onValueChange = { quickModelInput = it; error = null },
                    placeholder = stringResource(R.string.open_code_custom_provider_model_example),
                    enabled = !saving,
                    required = models.isEmpty(),
                    imeAction = ImeAction.Done,
                    showDivider = false,
                )
            }
            DsButton(
                text = if (models.isEmpty()) stringResource(R.string.open_code_custom_provider_models)
                else stringResource(R.string.open_code_custom_provider_models_selected, models.size),
                kind = DsButtonKind.SECONDARY,
                enabled = !saving,
                onClick = {
                    addModels(quickModelIds)
                    quickModelInput = ""
                    showModelEditor = true
                },
            )
            error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
            DsActionPair(
                secondaryLabel = stringResource(R.string.accounts_ui_cancel),
                primaryLabel = stringResource(R.string.browser_screen_add),
                onSecondary = { if (!saving) onDismiss() },
                secondaryEnabled = !saving,
                primaryEnabled = canSave,
                primaryLoading = saving,
                onPrimary = { save() },
            )
        }
        if (!expanded || !showModelEditor) return
    }
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    com.agclio.ui.settings.SettingsSubPage(
        title = if (isNew) stringResource(R.string.open_code_custom_provider_add_title) else stringResource(R.string.open_code_custom_provider_edit_title, initial.name),
        onBack = {
            if (!saving) {
                if (expanded != null) showModelEditor = false else onDismiss()
            }
        },
        onSave = { save() },
        canSave = canSave,
        scrollContent = false
    ) {
                error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                    contentPadding = PaddingValues(bottom = AgclioDesign.spacing.lg)
                ) {
                    item(key = "fields") {
                        fields(false)
                    }
                    item(key = "models-header") {
                        SettingsContentCard {
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                            ) {
                                Text(
                                    text = if (models.isEmpty()) stringResource(R.string.open_code_custom_provider_models)
                                    else stringResource(R.string.open_code_custom_provider_models_selected, models.size),
                                    style = AgclioDesign.typography.rowTitle,
                                    modifier = Modifier.align(Alignment.CenterVertically)
                                )
                                DsButton(
                                    text = if (fetching) stringResource(R.string.open_code_custom_provider_fetching) else stringResource(R.string.open_code_custom_provider_fetch),
                                    modifier = Modifier.align(Alignment.CenterVertically),
                                    onClick = { fetch() },
                                    kind = DsButtonKind.SECONDARY,
                                    enabled = baseUrl.isNotBlank() && !fetching,
                                    loading = fetching,
                                    leadingIcon = DsRoundedIcons.Refresh,
                                    minHeight = 34.dp
                                )
                            }
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                            ) {
                                Text(
                                    text = stringResource(R.string.open_code_custom_provider_model_id),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                DsActionSearchField(
                                    value = newModel,
                                    onValueChange = { newModel = it },
                                    placeholder = stringResource(R.string.open_code_custom_provider_model_example),
                                    submitDescription = stringResource(R.string.browser_screen_add),
                                    leadingIcon = null,
                                    submitIcon = DsRoundedIcons.Add,
                                    keyboardType = KeyboardType.Text,
                                    imeAction = ImeAction.Done,
                                    submitEnabled = newModel.trim().isNotBlank(),
                                    onSubmit = {
                                        addModels(openCodeCustomModelIds(newModel))
                                        newModel = ""
                                    }
                                )
                            }
                        }
                    }
                    if (rows.isNotEmpty() || query.isNotEmpty()) item(key = "models-filter") {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                        ) {
                            if (rows.size > 8 || query.isNotEmpty()) {
                                DsSearchField(
                                    value = query,
                                    onValueChange = { query = it },
                                    placeholder = stringResource(R.string.open_code_custom_provider_search_models, rows.size),
                                    clearDescription = stringResource(R.string.open_code_custom_provider_clear_search),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            if (rows.isNotEmpty()) {
                                val filterOptions = ModelFilter.entries.map { f ->
                                    val n = when (f) {
                                        ModelFilter.ALL -> rows.size
                                        ModelFilter.ADDED -> models.size
                                        ModelFilter.IMAGES -> rows.count { (models[it.id] ?: it).images }
                                        ModelFilter.REASONING -> rows.count { (models[it.id] ?: it).reasoning }
                                    }
                                    DsSegmentOption(f, "${stringResource(f.labelRes)} · $n")
                                }
                                DsCategoryStrip(
                                    items = filterOptions,
                                    selected = filter,
                                    onSelect = { filter = it },
                                    showOverflowMenu = false,
                                )
                                val allShownAdded = shown.isNotEmpty() && shown.all { models.containsKey(it.id) }
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                                ) {
                                    Text(
                                        text = if (shown.size != rows.size) stringResource(R.string.open_code_custom_provider_shown_count, shown.size, rows.size)
                                        else stringResource(R.string.open_code_custom_provider_total_count, rows.size),
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = dim,
                                        modifier = Modifier.align(Alignment.CenterVertically)
                                    )
                                    DsButton(
                                        text = if (allShownAdded) stringResource(R.string.open_code_custom_provider_deselect_shown)
                                        else stringResource(R.string.open_code_custom_provider_select_shown),
                                        modifier = Modifier.align(Alignment.CenterVertically),
                                        kind = DsButtonKind.TEXT,
                                        enabled = shown.isNotEmpty(),
                                        onClick = {
                                            if (allShownAdded) shown.forEach { models.remove(it.id) }
                                            else shown.forEach { if (!models.containsKey(it.id)) models[it.id] = it }
                                        }
                                    )
                                }
                            }
                        }
                    }
                    items(shown, key = { it.id }) { m ->
                        ProviderModelRow(
                            model = m,
                            added = models[m.id],
                            onToggle = { if (models.containsKey(m.id)) models.remove(m.id) else models[m.id] = m },
                            onChange = { models[it.id] = it }
                        )
                    }
                    if (rows.isNotEmpty() && shown.isEmpty()) item(key = "none") {
                        DsEmptyState(
                            icon = DsRoundedIcons.Search,
                            title = stringResource(R.string.open_code_custom_provider_no_match),
                            kind = DsEmptyStateKind.INLINE
                        )
                    }
                }
    }
}

/** One model of a custom provider: ticked = added; an added one shows its capability chips. */
@Composable
private fun ProviderModelRow(model: OpenCodeCustomModel, added: OpenCodeCustomModel?, onToggle: () -> Unit, onChange: (OpenCodeCustomModel) -> Unit) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val cur = added ?: model
    val modelMark = remember(model.id, model.name) { BrandMarks.forModel(model.id, model.name.orEmpty()) }
    SettingsContentCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                .clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            DsCheckbox(checked = added != null, onCheckedChange = { onToggle() })
            if (modelMark != null) {
                BrandLogo(spec = modelMark, size = 20.dp, tone = BrandLogoTone.BrandColor)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val title = model.name?.takeIf { it.isNotBlank() && it != model.id }
                Text(title ?: model.id, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val facts = listOfNotNull(
                    model.id.takeIf { title != null },
                    cur.context_length?.takeIf { it > 0 }?.let { "${it / 1000}K" },
                    if (added == null) stringResource(R.string.open_code_custom_provider_images).takeIf { cur.images } else null,
                    if (added == null) stringResource(R.string.open_code_custom_provider_reasoning).takeIf { cur.reasoning } else null,
                    if (added == null) stringResource(R.string.open_code_custom_provider_no_tools).takeIf { cur.no_tools } else null
                )
                if (facts.isNotEmpty()) {
                    Text(facts.joinToString(" · "), style = AgclioDesign.typography.rowSubtitle, color = dim)
                }
            }
        }
        if (added != null) {
            ModelCapabilityChips(added, onChange, Modifier.padding(start = 34.dp))
        }
    }
}

/** What a custom model can do, as chips the user turns on and off; [onChange] gets the changed model. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelCapabilityChips(model: OpenCodeCustomModel, onChange: (OpenCodeCustomModel) -> Unit, modifier: Modifier = Modifier) {
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm), verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
        CapabilityChip(stringResource(R.string.open_code_custom_provider_images), DsRoundedIcons.Image, model.images) { onChange(model.copy(images = it)) }
        CapabilityChip(stringResource(R.string.open_code_custom_provider_reasoning), DsRoundedIcons.Reasoning, model.reasoning) { onChange(model.copy(reasoning = it)) }
        CapabilityChip(stringResource(R.string.open_code_custom_provider_tools), DsRoundedIcons.Wrench, !model.no_tools) { onChange(model.copy(no_tools = !it)) }
    }
}

@Composable
private fun CapabilityChip(label: String, icon: ImageVector, on: Boolean, onToggle: (Boolean) -> Unit) {
    DsPresetChip(
        label = label,
        selected = on,
        onClick = { onToggle(!on) },
        leadingIcon = icon
    )
}
