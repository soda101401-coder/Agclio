package ai.antigem.ui.opencode

import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsInsetBlock
import ai.antigem.ui.settings.SettingsSheet
import ai.antigem.ui.settings.SettingsSubPage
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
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
import kotlinx.coroutines.delay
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

private fun toast(msg: String, ok: Boolean = true) = AppToastHelper.showToast(msg, if (ok) ChatToastType.SUCCESS else ChatToastType.ERROR)

private fun methodIcon(m: OpenCodeAuth.Method): ImageVector = when {
    m.isKey -> DsRoundedIcons.Key
    m.isExternal -> DsRoundedIcons.Link
    m.looksLikeDeviceCode -> DsRoundedIcons.Monitor
    else -> DsRoundedIcons.External
}

@Composable
private fun methodHint(m: OpenCodeAuth.Method, remote: Boolean): String = when {
    m.isKey -> m.envNames.firstOrNull()?.let { stringResource(R.string.agclio_opencode_auth_api_key_env, it) }
        ?: stringResource(R.string.agclio_opencode_auth_paste_key)
    m.isExternal -> stringResource(R.string.agclio_opencode_auth_server_credentials)
    m.looksLikeDeviceCode -> stringResource(R.string.agclio_opencode_auth_device_code)
    remote -> stringResource(R.string.agclio_opencode_auth_remote_browser)
    else -> stringResource(R.string.agclio_opencode_auth_local_browser)
}

@Composable
private fun ProviderMarkIcon(providerId: String, providerName: String, size: androidx.compose.ui.unit.Dp = 22.dp) {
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

/** Settings → OpenCode → Providers: connected accounts, quick connect list, model visibility, and signing in. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OpenCodeProvidersPage(backend: OpenCodeChatBackend) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val runtime by remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
        .collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    val remote = AuthPreferences.currentRemoteMode
    val loginStates by backend.providerSignIns.collectAsState()
    var providerLocation by remember(runtime.id, remote) { mutableStateOf<OpenCodeBridgeClient.McpLocation?>(null) }
    val models by backend.availableModels.collectAsState()
    var integrations by remember { mutableStateOf<List<OpenCodeAuth.Integration>>(emptyList()) }
    var credentials by remember { mutableStateOf<List<OpenCodeAuth.Credential>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var signingIn by remember { mutableStateOf<OpenCodeAuth.Integration?>(null) }
    var showAll by remember { mutableStateOf(false) }

    suspend fun reload(target: OpenCodeBridgeClient.McpLocation? = null) {
        loading = true
        try {
            val location = target ?: backend.client.providerLocation()
            providerLocation = location
            integrations = backend.client.integrations(location).getOrThrow()
            credentials = backend.client.credentials(location).getOrThrow()
            error = null
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message
        } finally { loading = false }
    }
    LaunchedEffect(runtime.id, remote) {
        signingIn = null
        integrations = emptyList()
        credentials = emptyList()
        reload()
    }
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
                leading = { ProviderMarkIcon(integration.id, integration.name, size = 22.dp) },
                showChevron = true,
                onClick = { signingIn = integration }
            )
        }
    }

    SettingsContentCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.open_code_providers_page_your_providers), style = AgclioDesign.typography.rowTitle)
                Text(
                    pluralStringResource(R.plurals.agclio_opencode_auth_models_available, models.size, models.size),
                    style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        error?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }

        val connected = integrations.filter { it.connected }
        if (connected.isEmpty() && error == null && !loading) {
            DsEmptyState(
                icon = DsRoundedIcons.Model,
                title = stringResource(R.string.open_code_providers_page_nothing_connected_yet_opencode_s_free_models),
                kind = DsEmptyStateKind.INLINE
            )
        }
        connected.forEach { integ ->
            DsHairlineDivider(Modifier.padding(vertical = 8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ProviderMarkIcon(integ.id, integ.name, size = 22.dp)
                Text(integ.name, style = AgclioDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                DsButton(
                    text = stringResource(R.string.open_code_providers_page_add_account),
                    kind = DsButtonKind.TEXT,
                    onClick = { signingIn = integ }
                )
            }
            val creds = credentials.filter { it.integrationId == integ.id }
            integ.connections.forEach { conn ->
                val cred = creds.firstOrNull { it.id == conn.id }
                val active = cred?.active ?: (integ.connections.size == 1)
                val canManage = conn.id.startsWith("cred")
                Row(
                    Modifier.fillMaxWidth().padding(start = 32.dp, top = 4.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(conn.label, style = AgclioDesign.typography.rowSubtitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(
                                when (cred?.type ?: conn.method) { "key" -> stringResource(R.string.agclio_opencode_auth_api_key); "oauth" -> stringResource(R.string.agclio_opencode_auth_signed_in); else -> cred?.type ?: conn.method },
                                if (active && integ.connections.size > 1) stringResource(R.string.agclio_opencode_auth_active) else null
                            ).joinToString(" · "),
                            style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant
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
                                                    .onSuccess { toast(context.getString(R.string.agclio_opencode_auth_switched, conn.label)); backend.refreshModels() }
                                                    .onFailure { toast(context.getString(R.string.agclio_opencode_auth_switch_failed, it.message.orEmpty()), ok = false) }
                                                reload(target)
                                            }
                                        }
                                    )
                                }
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
                        .onSuccess { toast(context.getString(R.string.agclio_opencode_auth_disconnected, name)); backend.refreshModels() }
                        .onFailure { toast(context.getString(R.string.agclio_opencode_auth_disconnect_failed, it.message.orEmpty()), ok = false) }
                    reload(target)
                }
            }
        )
    }

    ModelsCard(backend)

    SettingsContentCard {
        Text(stringResource(R.string.agy_cloud_ui_connect), style = AgclioDesign.typography.rowTitle)
        val tiles = QUICK.filter { byId.containsKey(it.first) }
        tiles.forEach { (id, title, hint) ->
            val integ = byId.getValue(id)
            DsHairlineDivider(Modifier.padding(vertical = 4.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .clickable { signingIn = integ }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ProviderMarkIcon(id, title, size = 22.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = AgclioDesign.typography.rowTitle
                    )
                    Text(
                        text = stringResource(hint),
                        style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (integ.connected) {
                    DsStatusPill(label = stringResource(R.string.open_code_providers_page_connected), tone = DsStatusTone.SUCCESS)
                } else {
                    DsButton(
                        text = stringResource(R.string.agy_cloud_ui_connect),
                        kind = DsButtonKind.SECONDARY,
                        minHeight = 34.dp,
                        onClick = { signingIn = integ }
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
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

/**
 * Every provider that has models (connected accounts, OpenCode's free models, custom endpoints), each with a switch
 * for the whole provider and, opened, a switch per model. Turned-off ones are left out of the model picker; this is
 * kept by the app only, OpenCode itself still has them.
 */
@Composable
private fun ModelsCard(backend: OpenCodeChatBackend) {
    val all by backend.allModels.collectAsState()
    val hiddenModels by backend.hiddenModels.collectAsState()
    val hiddenProviders by backend.hiddenProviders.collectAsState()
    if (all.isEmpty()) return
    val groups = all.groupBy { backend.providerOf(it.id) }.toList().sortedBy { (_, ms) -> ms.first().baseName.lowercase() }
    var editingProviderId by remember { mutableStateOf<String?>(null) }
    val dim = MaterialTheme.colorScheme.onSurfaceVariant

    SettingsContentCard {
        Text(stringResource(R.string.open_code_providers_page_models), style = AgclioDesign.typography.rowTitle)
        groups.forEach { (providerId, models) ->
            val providerOn = providerId !in hiddenProviders
            val onCount = models.count { it.id !in hiddenModels }
            DsHairlineDivider(Modifier.padding(vertical = 6.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(AgclioDesign.radii.sm)).clickable { editingProviderId = providerId }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ProviderMarkIcon(providerId, models.first().baseName, size = 20.dp)
                Column(Modifier.weight(1f)) {
                    Text(models.first().baseName, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (providerOn) stringResource(R.string.open_code_providers_page_of_models_on, onCount.toString(), models.size.toString()) else stringResource(R.string.open_code_providers_page_off_models, models.size.toString()),
                        style = AgclioDesign.typography.rowSubtitle, color = dim
                    )
                }
                DsSwitch(checked = providerOn, onCheckedChange = { backend.setProviderEnabled(providerId, it) })
            }
        }
    }

    val activeGroup = editingProviderId?.let { id -> groups.firstOrNull { it.first == id } }
    if (activeGroup != null) {
        val (providerId, models) = activeGroup
        val providerOn = providerId !in hiddenProviders
        var query by remember(providerId) { mutableStateOf("") }
        SettingsSubPage(
            title = models.first().baseName,
            onBack = { editingProviderId = null },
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
                LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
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
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp)) {
                items(shown, key = { it.id }) { integ ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(AgclioDesign.radii.sm)).clickable { onPick(integ) }.padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        ProviderMarkIcon(integ.id, integ.name, size = 22.dp)
                        Column(Modifier.weight(1f)) {
                            Text(integ.name, style = AgclioDesign.typography.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                integ.signInMethods.map { method ->
                                    stringResource(when {
                                        method.isKey -> R.string.agclio_opencode_auth_api_key
                                        method.isExternal -> R.string.agclio_opencode_auth_server_login
                                        else -> R.string.agclio_opencode_auth_sign_in
                                    })
                                }.distinct().joinToString(" · "),
                                style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (integ.connected) DsStatusPill(label = stringResource(R.string.open_code_providers_page_connected), tone = DsStatusTone.SUCCESS)
                    }
                }
            }
        }
    }
}

/**
 * Signing in to one provider: pick the method (when it has several), answer its questions, then the key, the
 * device code, the browser (with the server-mode address step) or the server's own login.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ProviderSignInSheet(backend: OpenCodeChatBackend, integ: OpenCodeAuth.Integration,
    location: OpenCodeBridgeClient.McpLocation, onDismiss: () -> Unit, onConnected: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val remote = AuthPreferences.currentRemoteMode
    val methods = integ.signInMethods.sortedBy { m ->
        // in server mode the device code works best; on the phone the browser sign-in is as good
        when { m.isOAuth && m.looksLikeDeviceCode -> 0; m.isOAuth -> if (remote) 2 else 0; m.isExternal -> 1; else -> 3 }
    }
    val loginStates by backend.providerSignIns.collectAsState()
    val login = backend.providerSignIn(location, integ.id, loginStates)
    var method by remember { mutableStateOf(methods.firstOrNull { it.id == login?.methodId } ?: methods.singleOrNull()) }
    val answers = remember { mutableStateMapOf<String, String>() }
    var key by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var autoOpen by remember { mutableStateOf(false) }
    val attempt = login?.takeIf { it.active }?.attempt
    var failed by remember { mutableStateOf<String?>(null) }
    var pasted by remember { mutableStateOf("") }
    var now by remember { mutableStateOf(System.currentTimeMillis()) }

    fun finish(msg: String) {
        toast(msg)
        if (login?.completed != true) backend.refreshModels()
        onConnected()
    }
    LaunchedEffect(login?.methodId) {
        login?.methodId?.let { id -> methods.firstOrNull { it.id == id }?.let { method = it } }
    }
    LaunchedEffect(login) {
        val state = login ?: return@LaunchedEffect
        when {
            state.completed -> {
                backend.forgetProviderSignIn(location, integ.id)
                finish(context.getString(R.string.agclio_opencode_auth_connected, integ.name))
            }
            state.error != null -> {
                autoOpen = false
                failed = state.error
                backend.forgetProviderSignIn(location, integ.id)
            }
            state.attempt != null && autoOpen -> {
                autoOpen = false
                val a = state.attempt ?: return@LaunchedEffect
                now = System.currentTimeMillis()
                a.userCode?.let { c -> (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Code", c)) }
                if (a.url.isNotBlank()) {
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(a.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { failed = context.getString(R.string.agclio_opencode_auth_no_browser) }
                }
            }
        }
    }
    LaunchedEffect(attempt?.id) {
        if (attempt == null) return@LaunchedEffect
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }

    val signInMark = remember(integ.id, integ.name) { BrandMarks.forProvider(integ.id, integ.name) }
    SettingsSheet(
        title = integ.name,
        subtitle = if (integ.connected) stringResource(R.string.open_code_providers_page_add_another_account) else stringResource(R.string.open_code_providers_page_connect_your_account),
        leading = {
            if (signInMark != null) {
                BrandLogo(spec = signInMark, size = BrandLogoSizes.Detail, tone = BrandLogoTone.BrandColor)
            } else {
                AgentBrandLogo(ai.antigem.domain.model.AgentKind.OPENCODE, size = BrandLogoSizes.Detail, tone = BrandLogoTone.BrandColor)
            }
        },
        onDismiss = onDismiss
    ) {
        Column(Modifier.fillMaxWidth()) {

            val signInPhase = when {
                method == null -> 0
                attempt != null -> 2
                else -> 1
            }
            DsMorphingContent(
                targetState = Triple(signInPhase, method, attempt),
                modifier = Modifier.fillMaxWidth(),
                direction = { from, to -> to.first.compareTo(from.first) },
                contentKey = { it.first },
                label = "opencode_provider_signin_step"
            ) { (phase, m, currentAttempt) ->
                Column(Modifier.fillMaxWidth()) {
            when {
                // ---- pick a method
                phase == 0 || m == null -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (methods.isEmpty()) Text(stringResource(R.string.open_code_providers_page_this_provider_has_no_way_to_sign), style = AgclioDesign.typography.rowSubtitle)
                    methods.forEach { opt ->
                        DsGroupedCard {
                            DsSettingsRow(title = OpenCodeAuth.methodTitle(opt),
                                subtitle = methodHint(opt, remote), icon = methodIcon(opt),
                                onClick = { method = opt; failed = null })
                        }
                    }
                }

                // ---- an attempt is running
                phase == 2 && currentAttempt != null -> {
                    val a = currentAttempt
                    val code = a.userCode
                    Text(OpenCodeAuth.methodTitle(m), style = AgclioDesign.typography.rowTitle)
                    Spacer(Modifier.height(10.dp))
                    if (code != null) {
                        Text(stringResource(R.string.open_code_providers_page_enter_this_code_on_the_sign_in), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(6.dp))
                        SettingsInsetBlock(modifier = Modifier.fillMaxWidth(), radius = AgclioDesign.radii.md) {
                            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(code, fontSize = 26.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, letterSpacing = 2.sp,
                                    modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
                                DsIconButton(
                                    icon = DsRoundedIcons.Copy,
                                    label = stringResource(R.string.code_block_copy_code),
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    onClick = {
                                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Code", code))
                                        toast(context.getString(R.string.agclio_opencode_auth_copied))
                                    }
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    } else if (a.instructions.isNotBlank()) {
                        Text(a.instructions, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(10.dp))
                    }
                    DsButton(
                        text = if (code != null) stringResource(R.string.open_code_providers_page_copy_code_open_sign_in_page) else stringResource(R.string.codex_settings_screen_open_sign_in_page),
                        kind = DsButtonKind.PRIMARY,
                        leadingIcon = DsRoundedIcons.External,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            if (code != null) (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Code", code))
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(a.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                .onFailure { toast(context.getString(R.string.agclio_opencode_auth_no_browser), ok = false) }
                        }
                    )
                    Spacer(Modifier.height(10.dp))
                    val left = a.expiresAt?.let { ((it - now) / 1000).coerceAtLeast(0) }
                    DsLoadingRow(
                        left?.let {
                            val timer = "${it / 60}:${(it % 60).toString().padStart(2, '0')}"
                            stringResource(R.string.agclio_opencode_auth_waiting_timed, timer)
                        } ?: stringResource(R.string.agclio_opencode_auth_waiting)
                    )
                    // the provider shows a code to paste back
                    if (a.mode == "code" || a.paste) {
                        Spacer(Modifier.height(12.dp))
                        DsTextField(value = pasted, onValueChange = { pasted = it }, label = stringResource(R.string.open_code_providers_page_code_from_the_provider), modifier = Modifier.fillMaxWidth(), placeholder = stringResource(R.string.agclio_opencode_auth_paste_code), colors = ai.antigem.ui.designsystem.dsTextFieldColors(ai.antigem.ui.designsystem.dsGroupedCardColor()))
                        Spacer(Modifier.height(6.dp))
                        DsButton(
                            text = stringResource(R.string.claude_login_dialog_submit_code),
                            kind = DsButtonKind.SECONDARY,
                            enabled = pasted.isNotBlank() && !busy,
                            loading = busy,
                            onClick = {
                                busy = true
                                scope.launch {
                                    backend.client.completeOAuth(integ.id, a.id, pasted.trim(), location).onFailure { failed = it.message }
                                    busy = false
                                }
                            }
                        )
                    } else if (a.returnsToLoopback && remote) {
                        // server mode: the browser lands on this phone's 127.0.0.1; its address goes to the server
                        Spacer(Modifier.height(12.dp))
                        DsGroupedCard {
                            Column(Modifier.padding(12.dp)) {
                                Text(stringResource(R.string.open_code_providers_page_after_you_sign_in), style = AgclioDesign.typography.rowTitle)
                                Text(
                                    stringResource(R.string.agclio_opencode_auth_loopback_help),
                                    style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(Modifier.height(8.dp))
                                DsTextField(
                                    value = pasted,
                                    onValueChange = { pasted = it },
                                    placeholder = "http://127.0.0.1:…/callback?code=…",
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(6.dp))
                                DsButton(
                                    text = stringResource(R.string.open_code_providers_page_finish_sign_in),
                                    kind = DsButtonKind.SECONDARY,
                                    enabled = pasted.isNotBlank() && !busy,
                                    loading = busy,
                                    onClick = {
                                        busy = true
                                        scope.launch {
                                            backend.client.forwardOAuthCallback(pasted.trim(), location)
                                                .onSuccess { toast(context.getString(R.string.agclio_opencode_auth_sent_to_server)) }
                                                .onFailure { failed = it.message }
                                            busy = false
                                        }
                                    }
                                )
                            }
                        }
                    }
                    DsExpandableContent(expanded = failed != null) {
                        failed?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    }
                    DsButton(
                        text = stringResource(R.string.accounts_ui_cancel),
                        kind = DsButtonKind.TEXT,
                        onClick = {
                            backend.cancelProviderSignIn(location, integ.id)
                        }
                    )
                }

                // ---- the chosen method: its form, then the action
                else -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(methodIcon(m), null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(OpenCodeAuth.methodTitle(m), style = AgclioDesign.typography.rowTitle, modifier = Modifier.weight(1f))
                        if (methods.size > 1) DsButton(text = stringResource(R.string.open_code_providers_page_other_ways), kind = DsButtonKind.TEXT, onClick = { method = null; failed = null })
                    }
                    Text(methodHint(m, remote), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    AuthForm(m.form, answers)
                    if (m.isKey) {
                        DsPasswordField(
                            value = key,
                            onValueChange = { key = it },
                            label = stringResource(R.string.claude_providers_page_api_key),
                            showDescription = stringResource(R.string.agclio_opencode_auth_show),
                            hideDescription = stringResource(R.string.agclio_opencode_auth_hide),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (integ.connections.any { it.method == "key" }) stringResource(R.string.open_code_providers_page_saved_by_opencode_on_the_server_it, integ.name.toString())
                            else stringResource(R.string.open_code_providers_page_saved_by_opencode_on_the_server),
                            style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    DsExpandableContent(expanded = failed != null) {
                        failed?.let { DsHintBanner(text = it, tone = DsStatusTone.DANGER) }
                    }
                    Spacer(Modifier.height(12.dp))
                    val missing = OpenCodeAuth.missing(m.form, answers)
                    DsButton(
                        text = when {
                            m.isKey -> stringResource(R.string.agy_cloud_ui_connect)
                            m.isExternal -> stringResource(R.string.open_code_providers_page_use_the_server_s_login)
                            else -> stringResource(R.string.open_code_providers_page_start_sign_in)
                        },
                        kind = DsButtonKind.PRIMARY,
                        enabled = !busy && login?.active != true && missing == null && (!m.isKey || key.isNotBlank()),
                        loading = busy || login?.starting == true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            busy = true
                            failed = null
                            scope.launch {
                                val answer = OpenCodeAuth.answer(m.form, answers)
                                when {
                                    m.isKey -> backend.client.connectKey(integ.id, key.trim(), answer, location = location)
                                        .onSuccess { finish(context.getString(R.string.agclio_opencode_auth_connected, integ.name)) }.onFailure { failed = it.message }
                                    m.isExternal -> backend.client.connectExternal(integ.id, m.id.orEmpty(), answer, location)
                                        .onSuccess { finish(context.getString(R.string.agclio_opencode_auth_connected, integ.name)) }.onFailure { failed = it.message }
                                    else -> {
                                        autoOpen = true
                                        backend.startProviderSignIn(location, integ.id, m.id.orEmpty(), answer)
                                    }
                                }
                                busy = false
                            }
                        }
                    )
                    if (missing != null) Text(stringResource(R.string.open_code_providers_page_fill_in, missing.toString()), style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                }
            }
                }
            }
        }
    }
}

/** A sign-in method's questions (choices as chips, typed answers as text fields); hidden ones keep their default. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AuthForm(form: List<OpenCodeAuth.Field>, answers: MutableMap<String, String>) {
    val visible = OpenCodeAuth.visibleFields(form, answers)
    visible.forEach { f ->
        val value = answers[f.key] ?: f.default.orEmpty()
        Text(if (f.required) f.title else stringResource(R.string.agclio_opencode_auth_optional_field, f.title), style = AgclioDesign.typography.rowTitle)
        f.description?.let { Text(it, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Spacer(Modifier.height(4.dp))
        if (f.options.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                f.options.forEach { (v, label, _) ->
                    DsPresetChip(selected = value == v, onClick = { answers[f.key] = v }, label = label)
                }
            }
            if (f.custom) {
                DsTextField(
                    value = value,
                    onValueChange = { answers[f.key] = it },
                    placeholder = f.placeholder ?: stringResource(R.string.open_code_providers_page_or_type_it),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        } else if (f.type == "boolean") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                DsPresetChip(selected = value == "true", onClick = { answers[f.key] = "true" }, label = stringResource(R.string.open_code_providers_page_yes))
                DsPresetChip(selected = value == "false", onClick = { answers[f.key] = "false" }, label = stringResource(android.R.string.no))
            }
        } else {
            DsTextField(
                value = value,
                onValueChange = { answers[f.key] = it },
                placeholder = f.placeholder,
                keyboardOptions = KeyboardOptions(keyboardType = if (f.type == "number" || f.type == "integer") KeyboardType.Number else KeyboardType.Text),
                modifier = Modifier.fillMaxWidth()
            )
        }
        Spacer(Modifier.height(10.dp))
    }
}
