package ai.antigem.ui.opencode

import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsInsetBlock
import ai.antigem.ui.settings.SettingsSheet
import ai.antigem.ui.settings.SettingsSubPage
import ai.antigem.ui.settings.SettingsTopBarActions
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.data.agent.opencode.OpenCodeCustomModel
import ai.antigem.data.agent.opencode.OpenCodeCustomProvider
import androidx.compose.ui.window.DialogProperties

import ai.antigem.ui.designsystem.DsSettingsRow

import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsLoadingRow

import ai.antigem.ui.designsystem.DsHintBanner

import ai.antigem.ui.designsystem.DsGroupedCard

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.theme.AgclioDesign

import ai.antigem.theme.AppColors
import ai.antigem.core.resources.R
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.opencode.OpenCodeAuth
import ai.antigem.data.agent.opencode.OpenCodeBridgeClient
import ai.antigem.data.agent.opencode.OpenCodeChatBackend
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.components.ModelBrandLogo
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsAnchoredPopup
import androidx.compose.foundation.layout.Box
import ai.antigem.ui.designsystem.DsJoinedActionPair
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsMorphingContent

/** Subscriptions people sign in with most, shown as quick tiles (id → tile title and hint). */
private val QUICK = listOf(
    Triple("openai", "ChatGPT / OpenAI", R.string.agclio_opencode_auth_quick_openai),
    Triple("github-copilot", "GitHub Copilot", R.string.agclio_opencode_auth_quick_copilot),
    Triple("claude-agent", "Claude Code", R.string.agclio_opencode_auth_quick_claude),
    Triple("xai", "SuperGrok / xAI", R.string.agclio_opencode_auth_quick_grok),
    Triple("opencode", "OpenCode Zen", R.string.agclio_opencode_auth_quick_zen),
    Triple("opencode-go", "OpenCode Go", R.string.agclio_opencode_auth_quick_go),
    Triple("openrouter", "OpenRouter", R.string.agclio_opencode_auth_quick_router),
    Triple("anthropic", "Anthropic API", R.string.agclio_opencode_auth_quick_anthropic)
)

@Composable
private fun ProviderMarkIcon(providerId: String, providerName: String, size: androidx.compose.ui.unit.Dp = 20.dp) {
    val mark = remember(providerId, providerName) { BrandMarks.forProvider(providerId, providerName) }
    if (mark != null) {
        BrandLogo(spec = mark, size = size, tone = BrandLogoTone.BrandColor)
    } else {
        Icon(
            imageVector = DsRoundedIcons.Cloud,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(size)
        )
    }
}

@Composable
private fun ProviderIconTile(providerId: String, providerName: String) {
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
        contentAlignment = Alignment.Center
    ) {
        ProviderMarkIcon(providerId, providerName, size = 20.dp)
    }
}

/** Settings → OpenCode → Providers: connected accounts, quick connect list, model visibility, and signing in. */
@Composable
fun OpenCodeProvidersPage(backend: OpenCodeChatBackend, onCustomProviderSaved: () -> Unit = {}) {
    val context = LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val auth = remember(context) { AuthPreferences.getInstance(context) }
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsState(initial = AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsState(initial = AuthPreferences.currentBridgeHttpUrl)
    key(backend, runtime.id, remote, endpoint) { OpenCodeProvidersContent(backend, onCustomProviderSaved) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OpenCodeProvidersContent(backend: OpenCodeChatBackend, onCustomProviderSaved: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val loginStates by backend.providerSignIns.collectAsState()
    var providerLocation by remember { mutableStateOf<OpenCodeBridgeClient.McpLocation?>(null) }
    val models by backend.availableModels.collectAsState()
    var integrations by remember { mutableStateOf<List<OpenCodeAuth.Integration>>(emptyList()) }
    var credentials by remember { mutableStateOf<List<OpenCodeAuth.Credential>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var signingIn by remember { mutableStateOf<OpenCodeAuth.Integration?>(null) }
    var showAll by remember { mutableStateOf(false) }
    var showAddCard by remember { mutableStateOf(false) }

    suspend fun reload(target: OpenCodeBridgeClient.McpLocation? = null) {
        loading = true
        try {
            val location = target ?: backend.client.providerLocation()
            val freshIntegrations = backend.client.integrations(location).getOrThrow()
            val freshCredentials = backend.client.credentials(location).getOrThrow()
            currentCoroutineContext().ensureActive()
            providerLocation = location
            integrations = freshIntegrations
            credentials = freshCredentials
            error = null
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message
        } finally { loading = false }
    }
    LaunchedEffect(Unit) { reload() }
    val completed = providerLocation?.let { location ->
        integrations.mapNotNull { backend.providerSignIn(location, it.id, loginStates) }.filter { it.completed }
    }.orEmpty()
    LaunchedEffect(completed.map { it.attempt?.id }) {
        val location = providerLocation ?: return@LaunchedEffect
        if (completed.isNotEmpty() && signingIn == null) {
            reload(location)
            completed.forEach { backend.forgetProviderSignIn(location, it.integrationId) }
        }
    }
    val byId = integrations.associateBy { it.id }

    SettingsTopBarActions {
        DsTopBarExpandButton(
            expanded = showAddCard,
            onToggle = { showAddCard = !showAddCard },
            contentDescription = stringResource(R.string.open_code_custom_provider_add_title)
        )
    }

    OpenCodeCustomProviderExpandCard(
        expanded = showAddCard,
        backend = backend,
        onDismiss = { showAddCard = false },
        onSaved = {
            showAddCard = false
            backend.refreshModels()
            onCustomProviderSaved()
            scope.launch { reload() }
        }
    )

    var menuCredId by remember { mutableStateOf<String?>(null) }
    var pendingDisconnect by remember { mutableStateOf<Pair<String, String>?>(null) }
    val pending = providerLocation?.let { location ->
        integrations.filter { backend.providerSignIn(location, it.id, loginStates)?.active == true }
    }.orEmpty()
    if (pending.isNotEmpty()) {
        DsSettingsGroup(count = pending.size) { idx ->
            val integration = pending[idx]
            DsSettingsRow(
                title = integration.name,
                subtitle = stringResource(R.string.agclio_opencode_auth_tap_continue),
                leading = { ProviderIconTile(integration.id, integration.name) },
                showChevron = true,
                onClick = { signingIn = integration }
            )
        }
    }

    val allModels by backend.allModels.collectAsState()
    val hiddenModels by backend.hiddenModels.collectAsState()
    val hiddenProviders by backend.hiddenProviders.collectAsState()
    val modelGroupsById = remember(allModels) { allModels.groupBy { backend.providerOf(it.id) } }
    var editingProviderId by remember { mutableStateOf<String?>(null) }

    val connected = integrations.filter { it.connected }
    val connectedIds = remember(connected) { connected.mapTo(HashSet()) { it.id } }

    SettingsSection {
        DsSectionHeader(
            title = stringResource(R.string.open_code_providers_page_your_providers),
            subtitle = pluralStringResource(R.plurals.agclio_opencode_auth_models_available, models.size, models.size)
        )
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        if (connected.isEmpty() && error == null && !loading) {
            SettingsContentCard {
                DsEmptyState(
                    icon = DsRoundedIcons.Model,
                    title = stringResource(R.string.open_code_providers_page_nothing_connected_yet_opencode_s_free_models),
                    kind = DsEmptyStateKind.INLINE
                )
            }
        }
        if (connected.isNotEmpty()) {
            DsSettingsGroup(count = connected.size) { idx ->
                val integ = connected[idx]
                val providerModels = modelGroupsById[integ.id]
                val providerOn = integ.id !in hiddenProviders
                val onCount = providerModels?.count { it.id !in hiddenModels } ?: 0
                val modelSubtitle = providerModels?.let { list ->
                    if (providerOn) stringResource(R.string.open_code_providers_page_of_models_on, onCount.toString(), list.size.toString())
                    else stringResource(R.string.open_code_providers_page_off_models, list.size.toString())
                }
                Column(modifier = Modifier.fillMaxWidth()) {
                    DsSettingsRow(
                        title = integ.name,
                        subtitle = modelSubtitle,
                        leading = { ProviderIconTile(integ.id, integ.name) },
                        onClick = if (providerModels != null) ({ editingProviderId = integ.id }) else null,
                        trailing = if (providerModels != null) {
                            {
                                DsSwitch(
                                    checked = providerOn,
                                    onCheckedChange = { backend.setProviderEnabled(integ.id, it) }
                                )
                            }
                        } else {
                            {
                                DsButton(
                                    text = stringResource(R.string.open_code_providers_page_add_account),
                                    kind = DsButtonKind.TEXT,
                                    onClick = { signingIn = integ }
                                )
                            }
                        }
                    )
                    val creds = credentials.filter { it.integrationId == integ.id }
                    integ.connections.forEach { conn ->
                        val cred = creds.firstOrNull { it.id == conn.id }
                        val active = cred?.active ?: (integ.connections.size == 1)
                        val canManage = conn.id.startsWith("cred")
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 66.dp, end = 12.dp, top = 2.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    conn.label,
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    listOfNotNull(
                                        when (cred?.type ?: conn.method) {
                                            "key" -> stringResource(R.string.agclio_opencode_auth_api_key)
                                            "oauth" -> stringResource(R.string.agclio_opencode_auth_signed_in)
                                            else -> cred?.type ?: conn.method
                                        },
                                        if (active && integ.connections.size > 1) stringResource(R.string.agclio_opencode_auth_active) else null
                                    ).joinToString(" · "),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (canManage) {
                                Box {
                                    DsIconButton(
                                        icon = DsRoundedIcons.More,
                                        label = stringResource(R.string.agclio_opencode_auth_actions, conn.label),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        onClick = { menuCredId = conn.id }
                                    )
                                    DsAnchoredPopup(
                                        expanded = menuCredId == conn.id,
                                        onDismissRequest = { if (menuCredId == conn.id) menuCredId = null },
                                        fitContent = true
                                    ) {
                                        if (!active) {
                                            DsActionItem(
                                                text = { Text(stringResource(R.string.open_code_providers_page_use_this)) },
                                                leadingIcon = { Icon(DsRoundedIcons.Check, null) },
                                                onClick = {
                                                    menuCredId = null
                                                    scope.launch {
                                                        val target = providerLocation ?: return@launch
                                                        backend.client.activateCredential(conn.id, target)
                                                            .onSuccess { showOpenCodeProviderToast(context.getString(R.string.agclio_opencode_auth_switched, conn.label)); backend.refreshModels() }
                                                            .onFailure { showOpenCodeProviderToast(context.getString(R.string.agclio_opencode_auth_switch_failed, it.message.orEmpty()), ok = false) }
                                                        reload(target)
                                                    }
                                                }
                                            )
                                        }
                                        DsActionItem(
                                            text = { Text(stringResource(R.string.open_code_providers_page_add_account)) },
                                            leadingIcon = { Icon(DsRoundedIcons.Add, null) },
                                            onClick = {
                                                menuCredId = null
                                                signingIn = integ
                                            }
                                        )
                                        DsActionItem(
                                            text = { Text(stringResource(R.string.agy_cloud_ui_disconnect)) },
                                            leadingIcon = { Icon(DsRoundedIcons.Delete, null) },
                                            destructive = true,
                                            onClick = {
                                                menuCredId = null
                                                pendingDisconnect = conn.id to integ.name
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDisconnect?.let { (credId, name) ->
        DsConfirmDialog(
            title = stringResource(R.string.agclio_opencode_auth_disconnect_title, name),
            message = stringResource(R.string.agclio_opencode_auth_disconnect_warning),
            confirmLabel = stringResource(R.string.agy_cloud_ui_disconnect),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { pendingDisconnect = null },
            onConfirm = {
                pendingDisconnect = null
                scope.launch {
                    val target = providerLocation ?: return@launch
                    backend.client.removeCredential(credId, target)
                        .onSuccess { showOpenCodeProviderToast(context.getString(R.string.agclio_opencode_auth_disconnected, name)); backend.refreshModels() }
                        .onFailure { showOpenCodeProviderToast(context.getString(R.string.agclio_opencode_auth_disconnect_failed, it.message.orEmpty()), ok = false) }
                    reload(target)
                }
            }
        )
    }

    // Only show model-visibility rows for providers not already listed under Your Providers (e.g. free built-in or custom endpoints).
    ModelsCard(
        backend = backend,
        excludeProviderIds = connectedIds,
        editingProviderId = editingProviderId,
        onEditProvider = { editingProviderId = it }
    )

    val unconnectedQuick = QUICK.filter { (id, _, _) -> byId[id]?.connected == false }
    SettingsSection(title = stringResource(R.string.agy_cloud_ui_connect)) {
        if (unconnectedQuick.isNotEmpty()) {
            DsSettingsGroup(count = unconnectedQuick.size) { idx ->
                val (id, title, hint) = unconnectedQuick[idx]
                val integ = byId.getValue(id)
                DsSettingsRow(
                    title = title,
                    subtitle = stringResource(hint),
                    leading = { ProviderIconTile(id, title) },
                    showChevron = true,
                    onClick = { signingIn = integ }
                )
            }
        }
        DsButton(
            text = stringResource(R.string.open_code_providers_page_all_providers, (integrations.size.takeIf { it > 0 } ?: "").toString()),
            onClick = { showAll = true },
            kind = DsButtonKind.PRIMARY,
            enabled = integrations.isNotEmpty(),
            leadingIcon = DsRoundedIcons.Search,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (showAll) {
        AllProvidersSheet(integrations.filter { it.signInMethods.isNotEmpty() }, onDismiss = { showAll = false }) {
            showAll = false
            signingIn = it
        }
    }
    signingIn?.let { integ ->
        providerLocation?.let { location ->
            ProviderSignInSheet(backend, integ, location = location, onDismiss = { signingIn = null }) {
                signingIn = null
                scope.launch { reload(location) }
            }
        }
    }
}

@Composable
private fun OpenCodeCustomProviderExpandCard(
    expanded: Boolean,
    backend: OpenCodeChatBackend,
    onDismiss: () -> Unit,
    onSaved: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var name by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("openai") }
    var baseUrl by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var modelInput by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(expanded) {
        if (expanded) saveError = null
    }

    val parsedModels = remember(modelInput) {
        modelInput.split(',', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map { OpenCodeCustomModel(it) }
    }
    val canSave = !saving && name.isNotBlank() && baseUrl.isNotBlank() && parsedModels.isNotEmpty()

    DsTopBarExpandCard(
        expanded = expanded,
        title = stringResource(R.string.open_code_custom_provider_add_title),
        label = "opencode_add_custom_provider_card"
    ) {
        DsAdaptiveSlidingSelector(
            options = listOf(
                DsSegmentOption("openai", stringResource(R.string.open_code_custom_provider_openai_compatible)),
                DsSegmentOption("anthropic", "Anthropic")
            ),
            selected = kind,
            onSelect = { if (!saving) kind = it },
            style = DsSlidingSelectorStyle.HighContrast,
            enabled = !saving,
            modifier = Modifier.fillMaxWidth()
        )
        DsSettingsGroup(4) { index ->
            Box(Modifier.padding(AgclioDesign.spacing.cardPadding)) {
                when (index) {
                    0 -> DsTextField(
                        value = name,
                        onValueChange = { name = it; saveError = null },
                        label = stringResource(R.string.open_code_custom_provider_name),
                        placeholder = stringResource(R.string.open_code_custom_provider_provider_example),
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth()
                    )
                    1 -> DsTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it; saveError = null },
                        label = stringResource(R.string.claude_providers_page_base_url),
                        placeholder = if (kind == "anthropic") "https://api.example.com/v1" else "http://localhost:11434/v1",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth()
                    )
                    2 -> DsPasswordField(
                        value = apiKey,
                        onValueChange = { apiKey = it; saveError = null },
                        label = stringResource(R.string.open_code_custom_provider_api_key),
                        supportingText = stringResource(R.string.open_code_custom_provider_local_key_hint),
                        showDescription = stringResource(R.string.open_code_custom_provider_show_key),
                        hideDescription = stringResource(R.string.open_code_custom_provider_hide_key),
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth()
                    )
                    else -> DsTextField(
                        value = modelInput,
                        onValueChange = { modelInput = it; saveError = null },
                        label = stringResource(R.string.open_code_custom_provider_model_id),
                        placeholder = stringResource(R.string.open_code_custom_provider_model_example),
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
        saveError?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
        DsActionPair(
            secondaryLabel = stringResource(R.string.accounts_ui_cancel),
            primaryLabel = stringResource(R.string.browser_screen_add),
            onSecondary = { if (!saving) onDismiss() },
            secondaryEnabled = !saving,
            primaryEnabled = canSave,
            primaryLoading = saving,
            onPrimary = {
                if (!canSave) return@DsActionPair
                saving = true
                saveError = null
                scope.launch {
                    try {
                        backend.client.saveCustomProvider(
                            OpenCodeCustomProvider(
                                name = name.trim(),
                                kind = kind,
                                base_url = baseUrl.trim(),
                                api_key = apiKey.trim().ifBlank { null },
                                models = parsedModels
                            )
                        ).onSuccess { saved ->
                            showOpenCodeProviderToast(context.getString(R.string.open_code_custom_provider_saved, saved.name))
                            name = ""
                            baseUrl = ""
                            apiKey = ""
                            modelInput = ""
                            onSaved()
                        }.onFailure { failure ->
                            saveError = failure.message?.takeIf(String::isNotBlank)
                                ?: context.getString(R.string.open_code_custom_provider_save_failed)
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } finally {
                        saving = false
                    }
                }
            }
        )
    }
}

/**
 * Every provider that has models (connected accounts, OpenCode's free models, custom endpoints), each with a switch
 * for the whole provider and, opened, a switch per model. Turned-off ones are left out of the model picker; this is
 * kept by the app only, OpenCode itself still has them.
 */
@Composable
private fun ModelsCard(
    backend: OpenCodeChatBackend,
    excludeProviderIds: Set<String> = emptySet(),
    editingProviderId: String? = null,
    onEditProvider: (String?) -> Unit = {}
) {
    val all by backend.allModels.collectAsState()
    val hiddenModels by backend.hiddenModels.collectAsState()
    val hiddenProviders by backend.hiddenProviders.collectAsState()
    if (all.isEmpty()) return
    val allGroups = all.groupBy { backend.providerOf(it.id) }.toList().sortedBy { (_, ms) -> ms.first().baseName.lowercase() }
    val visibleGroups = allGroups.filter { (providerId, _) -> providerId !in excludeProviderIds }
    val dim = MaterialTheme.colorScheme.onSurfaceVariant

    if (visibleGroups.isNotEmpty()) {
        SettingsSection(title = stringResource(R.string.open_code_providers_page_models)) {
            DsSettingsGroup(count = visibleGroups.size) { idx ->
                val (providerId, models) = visibleGroups[idx]
                val providerOn = providerId !in hiddenProviders
                val onCount = models.count { it.id !in hiddenModels }
                DsSettingsRow(
                    title = models.first().baseName,
                    subtitle = if (providerOn) stringResource(R.string.open_code_providers_page_of_models_on, onCount.toString(), models.size.toString())
                        else stringResource(R.string.open_code_providers_page_off_models, models.size.toString()),
                    leading = { ProviderIconTile(providerId, models.first().baseName) },
                    onClick = { onEditProvider(providerId) },
                    trailing = {
                        DsSwitch(
                            checked = providerOn,
                            onCheckedChange = { backend.setProviderEnabled(providerId, it) }
                        )
                    }
                )
            }
        }
    }

    val activeGroup = editingProviderId?.let { id -> allGroups.firstOrNull { it.first == id } }
    if (activeGroup != null) {
        val (providerId, models) = activeGroup
        val providerOn = providerId !in hiddenProviders
        var query by remember(providerId) { mutableStateOf("") }
        SettingsSubPage(
            title = models.first().baseName,
            onBack = { onEditProvider(null) },
            scrollContent = false,
            actions = {
                DsSwitch(checked = providerOn, onCheckedChange = { backend.setProviderEnabled(providerId, it) })
            }
        ) {
            DsJoinedActionPair(
                first = DsAction(
                    label = stringResource(R.string.open_code_providers_page_all_on),
                    enabled = providerOn,
                    onClick = { backend.setProviderModelsEnabled(providerId, true) }
                ),
                second = DsAction(
                    label = stringResource(R.string.open_code_providers_page_all_off),
                    enabled = providerOn,
                    onClick = { backend.setProviderModelsEnabled(providerId, false) }
                ),
                modifier = Modifier.fillMaxWidth()
            )
            if (models.size > 12) {
                DsSearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = stringResource(R.string.open_code_providers_page_search_models, models.size.toString()),
                    clearDescription = stringResource(R.string.accounts_ui_close),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            val visible = models.filter { query.isBlank() || it.displayName.contains(query, true) || it.id.contains(query, true) }
            DsGroupedCard(modifier = Modifier.fillMaxWidth().weight(1f)) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(AgclioDesign.spacing.cardPadding)
                ) {
                    items(visible, key = { it.id }) { m ->
                        val modelMark = remember(m.id, m.displayName) { BrandMarks.forModel(m.id, m.displayName) }
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            if (modelMark != null) {
                                BrandLogo(spec = modelMark, size = 18.dp, tone = BrandLogoTone.BrandColor)
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    m.displayName, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (providerOn) 1f else 0.45f)
                                )
                                Text(m.id.substringAfter('/'), style = AgclioDesign.typography.rowSubtitle, color = dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            DsSwitch(
                                checked = m.id !in hiddenModels,
                                onCheckedChange = { backend.setModelEnabled(m.id, it) },
                                enabled = providerOn
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AllProvidersSheet(list: List<OpenCodeAuth.Integration>, onDismiss: () -> Unit, onPick: (OpenCodeAuth.Integration) -> Unit) {
    var query by remember { mutableStateOf("") }
    SettingsSubPage(
        title = stringResource(R.string.open_code_providers_page_connect_a_provider),
        onBack = onDismiss,
        scrollContent = false
    ) {
        DsSearchField(
            value = query,
            onValueChange = { query = it },
            placeholder = stringResource(R.string.open_code_providers_page_search_providers, list.size.toString()),
            clearDescription = stringResource(R.string.accounts_ui_close),
            modifier = Modifier.fillMaxWidth()
        )
        val shown = list.filter { query.isBlank() || it.name.contains(query, true) || it.id.contains(query, true) }
        DsGroupedCard(modifier = Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(AgclioDesign.spacing.sm)
            ) {
                items(shown, key = { it.id }) { integ ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onPick(integ) }
                            .padding(AgclioDesign.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
                    ) {
                        ProviderIconTile(integ.id, integ.name)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                integ.name,
                                style = AgclioDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                integ.signInMethods.map { method ->
                                    stringResource(when {
                                        method.isKey -> R.string.agclio_opencode_auth_api_key
                                        method.isExternal -> R.string.agclio_opencode_auth_server_login
                                        else -> R.string.agclio_opencode_auth_sign_in
                                    })
                                }.distinct().joinToString(" · "),
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (integ.connected) DsStatusPill(label = stringResource(R.string.open_code_providers_page_connected), tone = DsStatusTone.SUCCESS)
                    }
                }
            }
        }
    }
}
