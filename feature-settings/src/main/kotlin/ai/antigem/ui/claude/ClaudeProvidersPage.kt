package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.data.agent.claude.ClaudeProvider
import ai.antigem.data.agent.claude.ClaudeProviderModel
import ai.antigem.data.agent.claude.ClaudeProviderTestResult
import ai.antigem.data.agent.claude.limitsOf
import ai.antigem.data.agent.claude.tokenLabel
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.LocalDsScrollToTop
import ai.antigem.ui.settings.AgentSettingAction
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsInsetBlock
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsTopBarActions
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private const val OPENROUTER_BASE_URL = "https://openrouter.ai/api"

/** A starting point for a popular Anthropic-compatible provider; everything stays editable (and testable) in the editor. */
private class Preset(val label: String, val noteRes: Int, val provider: ClaudeProvider)

private val PRESETS = listOf(
    Preset(
        "OpenRouter", R.string.agclio_claude_provider_openrouter,
        ClaudeProvider(name = "OpenRouter", base_url = OPENROUTER_BASE_URL)
    ),
    Preset(
        "Kimi", R.string.agclio_claude_provider_kimi,
        ClaudeProvider(
            name = "Kimi", base_url = "https://api.moonshot.ai/anthropic", models_url = "https://api.moonshot.ai/v1/models",
            models = listOf(ClaudeProviderModel("kimi-k2-0905-preview", "Kimi K2", context_length = 262_144))
        )
    ),
    Preset(
        "DeepSeek", R.string.agclio_claude_provider_deepseek,
        ClaudeProvider(
            name = "DeepSeek", base_url = "https://api.deepseek.com/anthropic", models_url = "https://api.deepseek.com/models",
            models = listOf(
                ClaudeProviderModel("deepseek-chat", "DeepSeek Chat", context_length = 128_000),
                ClaudeProviderModel("deepseek-reasoner", "DeepSeek Reasoner", context_length = 128_000)
            )
        )
    ),
    Preset(
        "Z.ai", R.string.agclio_claude_provider_zai,
        ClaudeProvider(
            name = "Z.ai", base_url = "https://api.z.ai/api/anthropic", models_url = "https://api.z.ai/api/paas/v4/models",
            models = listOf(ClaudeProviderModel("glm-4.6", "GLM 4.6", context_length = 200_000))
        )
    ),
    Preset("Custom", R.string.agclio_claude_provider_custom, ClaudeProvider())
)

/**
 * Custom providers: Anthropic-compatible APIs whose models show up in the Claude model picker next to Claude's own.
 * A chat on one runs with that provider's endpoint, key and limits; settings.json and other chats are not changed.
 * Changes reach a chat the next time its process starts (switch the model or reopen the chat).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProvidersPage(deps: ClaudeSettingsDeps) {
    val backend = deps.backend
    val context = LocalContext.current
    val providers by backend.providers.collectAsState()
    val settingsEndpoint by backend.settingsEndpoint.collectAsState()
    val conflicts by backend.settingsConflicts.collectAsState()
    var showAddCard by remember { mutableStateOf(false) }
    var selectedPreset by remember { mutableStateOf<Preset?>(null) }
    var editing by remember { mutableStateOf<ClaudeProvider?>(null) }
    var toDelete by remember { mutableStateOf<ClaudeProvider?>(null) }
    var importing by remember { mutableStateOf(false) }
    var savedProvider by remember { mutableStateOf<ClaudeProvider?>(null) }
    var restarting by remember { mutableStateOf(false) }
    val testing = remember { mutableStateMapOf<String, Boolean>() }
    val results = remember { mutableStateMapOf<String, ClaudeProviderTestResult>() }
    LaunchedEffect(Unit) { backend.refreshProviders() }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val availablePresets = remember(providers) {
        PRESETS.filter { it.label != "OpenRouter" || providers.none { p -> p.openrouter } }
    }

    if (editing == null) {
        SettingsTopBarActions {
            DsTopBarExpandButton(
                expanded = showAddCard,
                onToggle = {
                    if (showAddCard) {
                        showAddCard = false
                    } else {
                        if (selectedPreset == null || selectedPreset !in availablePresets) {
                            selectedPreset = availablePresets.firstOrNull()
                        }
                        showAddCard = true
                    }
                },
                contentDescription = stringResource(R.string.claude_providers_page_add_a_provider)
            )
        }
    }

    ClaudeAddProviderExpandCard(
        expanded = showAddCard,
        presets = availablePresets,
        selectedPreset = selectedPreset?.takeIf { it in availablePresets } ?: availablePresets.firstOrNull(),
        onSelectPreset = { selectedPreset = it },
        onDismiss = { showAddCard = false },
        onSave = { provider, done ->
            backend.saveProvider(provider) { err ->
                done(err)
                if (err == null) {
                    showAddCard = false
                    if (provider.id.isNotBlank()) savedProvider = provider
                }
            }
        }
    )

    settingsEndpoint?.let { endpoint ->
        DsGroupedCard {
            Column(
                Modifier.padding(AgclioDesign.spacing.cardPadding).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                DsHintBanner(text = stringResource(R.string.claude_providers_page_settings_json_sends_every_chat_to, endpoint.toString()), tone = DsStatusTone.WARNING)
                Text(
                    stringResource(R.string.claude_providers_page_then_even_chats_on_claude_s_models),
                    style = AgclioDesign.typography.rowSubtitle, color = muted
                )
            }
            DsHairlineDivider()
            AgentSettingAction(
                title = if (importing) stringResource(R.string.claude_providers_page_moving) else stringResource(R.string.claude_providers_page_move_into_a_provider),
                icon = DsRoundedIcons.Download,
                enabled = !importing,
                busy = importing,
                onClick = {
                    importing = true
                    backend.importSettingsProvider { err ->
                        importing = false
                        AppToastHelper.showToast(err ?: context.getString(R.string.agclio_claude_provider_moved), if (err == null) ChatToastType.SUCCESS else ChatToastType.ERROR)
                    }
                }
            )
        }
    }

    // 1. Primary user task: Configured providers in a unified DsSettingsGroup
    if (providers.isEmpty()) {
        SettingsContentCard {
            DsEmptyState(
                icon = DsRoundedIcons.Cloud,
                title = stringResource(R.string.claude_providers_page_no_custom_providers_yet),
                subtitle = stringResource(R.string.claude_providers_page_pick_a_preset_or_add_your_own),
                actionLabel = stringResource(R.string.claude_providers_page_add_a_provider),
                onAction = {
                    if (selectedPreset == null || selectedPreset !in availablePresets) {
                        selectedPreset = availablePresets.firstOrNull()
                    }
                    showAddCard = true
                },
                kind = DsEmptyStateKind.INLINE
            )
        }

        // Quick-start presets when no providers are configured yet
        SettingsSection(
            title = stringResource(R.string.claude_providers_page_add_a_provider),
            footer = stringResource(R.string.agclio_claude_provider_guide),
        ) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                availablePresets.forEach { preset ->
                    val providerMark = remember(preset.label) {
                        ai.antigem.ui.components.BrandMarks.forProvider(preset.label, preset.label)
                    }
                    if (providerMark == null) {
                        DsButton(
                            text = if (preset.label == "Custom") stringResource(R.string.claude_providers_page_custom) else "+ ${preset.label}",
                            onClick = {
                                selectedPreset = preset
                                showAddCard = true
                            },
                            kind = DsButtonKind.SECONDARY
                        )
                    } else {
                        DsButton(
                            text = "+ ${preset.label}",
                            onClick = {
                                selectedPreset = preset
                                showAddCard = true
                            },
                            kind = DsButtonKind.SECONDARY,
                            leadingContent = {
                                ai.antigem.ui.components.BrandLogo(
                                    spec = providerMark,
                                    size = ai.antigem.ui.components.BrandLogoSizes.Capsule,
                                    tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                                )
                            }
                        )
                    }
                }
            }
        }
    } else {
        SettingsSection(
            title = stringResource(R.string.agent_settings_custom_providers),
            footer = if (conflicts.isNotEmpty()) {
                stringResource(R.string.claude_providers_page_settings_json_sets_provider_chats_override_these, conflicts.joinToString(", "))
            } else {
                stringResource(R.string.agclio_claude_provider_guide)
            }
        ) {
            DsSettingsGroup(providers.size) { index ->
                val p = providers[index]
                ProviderRow(
                    p = p,
                    testing = testing[p.id] == true,
                    result = results[p.id],
                    onEdit = {
                        showAddCard = false
                        editing = p
                    },
                    onDelete = { toDelete = p },
                    onTest = {
                        testing[p.id] = true
                        results.remove(p.id)
                        backend.testProvider(p, p.models.firstOrNull()?.id.orEmpty()) { res ->
                            testing[p.id] = false
                            results[p.id] = res
                        }
                    }
                )
            }
        }
    }

    editing?.let { p ->
        val preset = PRESETS.firstOrNull { it.provider === p }
        ProviderEditor(p, backend, note = preset?.let { stringResource(it.noteRes) }, onDismiss = { editing = null }) { saved, done ->
            backend.saveProvider(saved) { err ->
                done(err)
                if (err == null) {
                    editing = null
                    // chats already running keep the settings they started with
                    if (saved.id.isNotBlank()) savedProvider = saved
                }
            }
        }
    }

    savedProvider?.let { p ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_providers_page_saved, p.name.toString()),
            message = stringResource(R.string.agclio_claude_provider_restart_warning, p.name),
            confirmLabel = if (restarting) stringResource(R.string.agents_setup_ui_restarting) else stringResource(R.string.claude_providers_page_restart_idle_chats_now),
            dismissLabel = stringResource(R.string.bridge_ui_later),
            confirmEnabled = !restarting,
            onDismiss = { savedProvider = null },
            onConfirm = {
                restarting = true
                backend.restartProviderChats(p.id) { restarted, busy, err ->
                    restarting = false
                    savedProvider = null
                    val msg = err?.let { context.getString(R.string.agclio_claude_provider_restart_failed, it) } ?: buildString {
                        append(if (restarted == 0) context.getString(R.string.agclio_claude_provider_none_restarted) else context.resources.getQuantityString(R.plurals.agclio_claude_provider_restarted, restarted, restarted))
                        if (busy > 0) append(" · " + context.resources.getQuantityString(R.plurals.agclio_claude_provider_still_running, busy, busy))
                    }
                    AppToastHelper.showToast(msg, longDuration = true)
                }
            }
        )
    }

    toDelete?.let { p ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_providers_page_remove, p.name.toString()),
            message = stringResource(R.string.claude_providers_page_its_key_headers_and_models_are_removed),
            confirmLabel = stringResource(R.string.browser_screen_remove),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = { backend.deleteProvider(p.id); toDelete = null },
            onDismiss = { toDelete = null }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ClaudeAddProviderExpandCard(
    expanded: Boolean,
    presets: List<Preset>,
    selectedPreset: Preset?,
    onSelectPreset: (Preset) -> Unit,
    onDismiss: () -> Unit,
    onSave: (ClaudeProvider, (String?) -> Unit) -> Unit
) {
    val scrollToTop = LocalDsScrollToTop.current
    var lastPresetLabel by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var baseUrl by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(expanded, selectedPreset?.label) {
        if (!expanded) return@LaunchedEffect
        val switchedWhileOpen = lastPresetLabel != null && lastPresetLabel != selectedPreset?.label
        lastPresetLabel = selectedPreset?.label
        val template = selectedPreset?.provider ?: ClaudeProvider()
        name = template.name
        baseUrl = template.base_url
        error = null
        if (switchedWhileOpen) scrollToTop?.invoke()
    }

    DsTopBarExpandCard(
        expanded = expanded,
        title = stringResource(R.string.claude_providers_page_add_provider),
        subtitle = selectedPreset?.let { stringResource(it.noteRes) },
        label = "claude_provider_add_card"
    ) {
        if (presets.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
            ) {
                presets.forEach { preset ->
                    DsPresetChip(
                        label = if (preset.label == "Custom") stringResource(R.string.claude_providers_page_custom) else preset.label,
                        selected = selectedPreset?.label == preset.label,
                        onClick = {
                            if (!saving) {
                                onSelectPreset(preset)
                                name = preset.provider.name
                                baseUrl = preset.provider.base_url
                                error = null
                            }
                        },
                        enabled = !saving
                    )
                }
            }
        }

        error?.let { err ->
            DsHintBanner(text = err, tone = DsStatusTone.DANGER)
        }

        DsSettingsGroup(3) { index ->
            Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                when (index) {
                    0 -> DsTextField(
                        value = name,
                        onValueChange = {
                            name = it
                            error = null
                        },
                        label = stringResource(R.string.browser_screen_name),
                        placeholder = "OpenRouter / DeepSeek",
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth()
                    )
                    1 -> DsTextField(
                        value = baseUrl,
                        onValueChange = {
                            baseUrl = it
                            error = null
                        },
                        label = "Base URL",
                        placeholder = "https://api.example.com/anthropic",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth()
                    )
                    else -> DsPasswordField(
                        value = apiKey,
                        onValueChange = {
                            apiKey = it
                            error = null
                        },
                        label = "API Key",
                        showDescription = stringResource(R.string.agclio_dsh_models_show_key),
                        hideDescription = stringResource(R.string.agclio_dsh_models_hide_key),
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        val canSave = !saving && name.isNotBlank() && baseUrl.isNotBlank() && apiKey.isNotBlank()
        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = stringResource(R.string.claude_providers_page_save),
            onSecondary = { if (!saving) onDismiss() },
            secondaryEnabled = !saving,
            primaryEnabled = canSave,
            primaryLoading = saving,
            onPrimary = submit@{
                if (!canSave) return@submit
                val template = selectedPreset?.provider ?: ClaudeProvider()
                val trimmedUrl = baseUrl.trim()
                val isOpenRouter = trimmedUrl.contains("openrouter.ai")
                val draft = template.copy(
                    name = name.trim(),
                    base_url = trimmedUrl,
                    api_key = apiKey.trim(),
                    models_url = if (isOpenRouter) "" else template.models_url
                )
                saving = true
                error = null
                onSave(draft) { err ->
                    saving = false
                    if (err != null) {
                        error = err
                    } else {
                        apiKey = ""
                    }
                }
            }
        )
    }
}

@Composable
private fun ProviderRow(
    p: ClaudeProvider,
    testing: Boolean,
    result: ClaudeProviderTestResult?,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onTest: () -> Unit
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    var detailsOpen by remember(p.id) { mutableStateOf(false) }
    var showAllModels by remember(p.id) { mutableStateOf(false) }
    val providerMark = remember(p.id, p.name) {
        ai.antigem.ui.components.BrandMarks.forProvider(p.id, p.name)
    }
    val compactUrl = p.base_url.removePrefix("https://").removePrefix("http://").trimEnd('/')
    val subtitle = listOfNotNull(
        compactUrl.takeIf { it.isNotBlank() },
        stringResource(R.string.claude_providers_page_models, p.models.size.toString())
    ).joinToString(" · ")

    Column(Modifier.fillMaxWidth()) {
        // Slim ≤ 2 lines + 1 right control (expanding chevron)
        DsSettingsRow(
            title = p.name,
            subtitle = subtitle,
            leading = {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
                    contentAlignment = Alignment.Center
                ) {
                    if (providerMark != null) {
                        ai.antigem.ui.components.BrandLogo(
                            spec = providerMark,
                            size = 20.dp,
                            tone = ai.antigem.ui.components.BrandLogoTone.BrandColor
                        )
                    } else {
                        Icon(
                            imageVector = DsRoundedIcons.Cloud,
                            contentDescription = null,
                            tint = muted,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            },
            expanded = detailsOpen,
            onClick = { detailsOpen = !detailsOpen }
        )

        // Expandable on-demand detail block: config summary, models, test connection, edit/remove
        DsExpandableContent(expanded = detailsOpen) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                val metaParts = listOfNotNull(
                    p.api_key_hint?.let { stringResource(R.string.claude_providers_page_key, it) },
                    if (p.auth_mode == "x-api-key") "x-api-key" else stringResource(R.string.claude_providers_page_bearer_token),
                    if (p.thinking_budget > 0) stringResource(R.string.claude_providers_page_thinking, tokenLabel(p.thinking_budget.toLong())) else null,
                    if (p.headers.isNotEmpty()) stringResource(R.string.claude_providers_page_header, p.headers.size.toString(), if (p.headers.size == 1) "" else "s") else null,
                    if (p.extra_env.isNotEmpty()) stringResource(R.string.claude_providers_page_env, p.extra_env.size.toString()) else null,
                    if (p.timeout_sec > 0) stringResource(R.string.claude_providers_page_s_timeout, p.timeout_sec.toString()) else null,
                    if (p.disable_betas) stringResource(R.string.claude_providers_page_no_betas) else null
                )
                if (metaParts.isNotEmpty()) {
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = muted
                    )
                }

                if (p.models.isEmpty()) {
                    Text(
                        stringResource(R.string.claude_providers_page_none_yet_open_edit_to_add_model),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = muted
                    )
                } else {
                    SettingsInsetBlock(Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                .animateContentSize(AppMotion.Springs.disclosureSize(AgclioDesign.reducedMotion)),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            (if (showAllModels) p.models else p.models.take(5)).forEach { m ->
                                val displayName = m.name?.takeIf { it.isNotBlank() }
                                val modelMeta = listOfNotNull(
                                    m.id.takeIf { displayName != null && displayName != m.id },
                                    m.localizedClaudeContextLabel(p) ?: stringResource(R.string.agclio_claude_provider_unknown_context),
                                    m.localizedClaudeThinkingLabel(p)
                                ).joinToString(" · ")
                                Column(Modifier.padding(vertical = 2.dp)) {
                                    Text(
                                        text = displayName ?: m.id,
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = modelMeta,
                                        style = AgclioDesign.typography.codeInline,
                                        color = muted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (p.models.size > 5) {
                                DsButton(
                                    text = if (showAllModels) stringResource(R.string.claude_providers_page_show_fewer) else stringResource(R.string.claude_providers_page_show_all, p.models.size.toString()),
                                    kind = DsButtonKind.TEXT,
                                    onClick = { showAllModels = !showAllModels }
                                )
                            }
                        }
                    }
                }

                result?.let { TestResultView(it) }

                DsHairlineDivider()
                AgentSettingAction(
                    title = stringResource(R.string.claude_providers_page_test_connection),
                    icon = DsRoundedIcons.Gauge,
                    enabled = !testing,
                    busy = testing,
                    onClick = onTest,
                )
                DsActionPair(
                    secondaryLabel = stringResource(R.string.browser_screen_remove),
                    primaryLabel = stringResource(R.string.chat_screen_edit),
                    onSecondary = onDelete,
                    onPrimary = onEdit,
                )
            }
        }
    }
}

@Composable
internal fun TestResultView(r: ClaudeProviderTestResult) {
    val color = if (r.ok) QuotaGreen else QuotaRed
    SettingsInsetBlock {
        Row(verticalAlignment = Alignment.Top) {
            Icon(if (r.ok) DsRoundedIcons.Success else DsRoundedIcons.Error, null, tint = color, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (r.ok) {
                    Text(stringResource(R.string.claude_providers_page_connected_ms, r.latency_ms.toString()), style = AgclioDesign.typography.rowTitle)
                    Text(stringResource(R.string.claude_providers_page_answered, r.model.toString(), (if (r.reply.isNotBlank()) ": \"${r.reply.take(60)}\"" else "").toString()), style = AgclioDesign.typography.rowSubtitle)
                } else {
                    Text(stringResource(R.string.claude_providers_page_connection_failed), style = AgclioDesign.typography.rowTitle)
                    Text(r.error, style = AgclioDesign.typography.rowSubtitle)
                    if (r.hint.isNotBlank()) Text(r.hint, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (r.url.isNotBlank()) Text(r.url, style = AgclioDesign.typography.codeInline, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun ClaudeProviderModel.localizedClaudeContextLabel(provider: ClaudeProvider? = null): String? {
    val limits = provider?.limitsOf(this)
    val context = limits?.context ?: context_length
    val output = limits?.maxOutput ?: max_output_tokens
    if (context <= 0) return null
    val contextLabel = stringResource(R.string.agclio_claude_provider_context_count, tokenLabel(context))
    return if (output > 0) "$contextLabel · " + stringResource(R.string.agclio_claude_provider_output_count, tokenLabel(output)) else contextLabel
}

@Composable
internal fun ClaudeProviderModel.localizedClaudeThinkingLabel(provider: ClaudeProvider): String? {
    val budget = provider.limitsOf(this).thinkingBudget
    return when {
        budget > 0 -> stringResource(R.string.agclio_claude_provider_thinking_count, tokenLabel(budget.toLong()))
        thinking_mode == "off" -> stringResource(R.string.agclio_claude_provider_thinking_off)
        else -> null
    }
}
