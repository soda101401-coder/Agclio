package ai.antigem.ui.unified

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ai.antigem.data.session.AgyConfigUpdateV2Request
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.AuthStatusUpdateRequest
import ai.antigem.data.session.PaseoV2ConfigUpdateRequest
import ai.antigem.data.session.ProviderAuthStatus
import ai.antigem.data.session.ProviderCapabilities
import ai.antigem.data.session.ProviderControlCatalogResponse
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.agents.RustProviderAuthControlsCard
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.settings.SettingsPageBody
import ai.antigem.ui.settings.SettingsTopBarActions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlin.math.roundToInt

/**
 * Single unified settings shell for all 7 CLI providers backed by Rust `/api/v2/...`.
 *
 * Zero per-provider UI pages: switches across providers via [UnifiedProviderRegistry], renders
 * unified `/api/v2/auth/status` + quota windows, fetches `/api/v2/providers` &
 * `/api/v2/providers/controls`, and renders all controls + capability actions generically.
 */
@Composable
fun UnifiedProviderSettingsScreen(
    initialProvider: ProviderId = ProviderId.CLAUDE,
    onOpenLegacyProviderPage: ((ProviderId) -> Unit)? = null,
    onOpenCapabilityAction: ((ProviderId, UnifiedActionCategory) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var selectedProvider by remember(initialProvider) { mutableStateOf(initialProvider) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var capabilities by remember(selectedProvider) { mutableStateOf<ProviderCapabilities?>(null) }
    var catalogResponse by remember(selectedProvider) { mutableStateOf<ProviderControlCatalogResponse?>(null) }
    var draft by remember(selectedProvider) { mutableStateOf<UnifiedSchemaDraftState?>(null) }
    var saveNotice by remember(selectedProvider) { mutableStateOf<String?>(null) }

    val scope = rememberCoroutineScope()
    val authStatuses by RustBridgeControlStore.authStatuses.collectAsStateWithLifecycle()
    val descriptor = remember(selectedProvider) { UnifiedProviderRegistry.descriptorFor(selectedProvider) }

    SettingsTopBarActions {
        DsCircleIconButton(
            icon = DsRoundedIcons.Refresh,
            contentDescription = "Refresh provider catalog",
            onClick = { refreshTick++ },
        )
    }

    LaunchedEffect(selectedProvider, refreshTick) {
        loading = true
        loadError = null
        saveNotice = null
        try {
            RustBridgeControlStore.refreshAuthStatuses()
            val capResult = RustBridgeControlStore.readProviderCapabilities(provider = selectedProvider)
            val ctrlResult = RustBridgeControlStore.readProviderControls(provider = selectedProvider)

            val resolvedCap = capResult.getOrNull()?.firstOrNull { it.provider == selectedProvider }
            val resolvedCtrl = ctrlResult.getOrNull()
            capabilities = resolvedCap
            catalogResponse = resolvedCtrl

            val schema = UnifiedProviderSchemaMapper.fromCatalog(
                provider = selectedProvider,
                catalog = resolvedCtrl?.catalog,
                capabilities = resolvedCap,
                source = resolvedCtrl?.source ?: "unavailable",
            )
            draft = UnifiedSchemaDraftState(schema = schema)

            loadError = ctrlResult.exceptionOrNull()?.message
                ?: resolvedCtrl?.catalogError?.takeIf { it.isNotBlank() }
                ?: capResult.exceptionOrNull()?.message
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            loading = false
        }
    }

    SettingsPageBody(modifier = modifier) {
        // 1. Unified Provider Selector Strip (zero per-provider pages)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            UnifiedProviderRegistry.all.forEach { item ->
                val phase = authStatuses[item.provider]?.phase ?: AuthPhase.UNKNOWN
                val dot = if (phase == AuthPhase.SIGNED_IN) " ·" else ""
                DsPresetChip(
                    label = "${item.displayName}$dot",
                    selected = item.provider == selectedProvider,
                    onClick = { selectedProvider = item.provider },
                )
            }
        }

        // 2. Unified Auth & Quota Card
        val authStatus = authStatuses[selectedProvider]
        val openNativeLogin = onOpenLegacyProviderPage?.let { open -> { open(selectedProvider) } }
        if (descriptor.agentKind != null) {
            RustProviderAuthControlsCard(
                kind = descriptor.agentKind,
                refreshKey = refreshTick,
                onOpenNativeLogin = openNativeLogin,
            )
        } else {
            UnifiedGenericAuthCard(
                provider = selectedProvider,
                providerName = descriptor.displayName,
                status = authStatus,
                onRefresh = { refreshTick++ },
                onOpenNativeLogin = openNativeLogin,
            )
        }

        DsHintBanner(
            text = androidx.compose.ui.res.stringResource(ai.antigem.core.resources.R.string.agclio_unified_auth_native_settings_required),
            tone = DsStatusTone.NEUTRAL,
        )

        if (authStatus != null && (authStatus.quotas.isNotEmpty() || (authStatus.balance != null && authStatus.balance !is JsonNull))) {
            UnifiedQuotaCard(authStatus)
        }

        // 3. Runtime Capabilities Summary Pills
        val cap = capabilities
        if (cap != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                if (cap.protocol.isNotBlank()) {
                    DsStatusPill(label = cap.protocol, tone = DsStatusTone.NEUTRAL)
                }
                if (cap.permissionModel.isNotBlank()) {
                    DsStatusPill(label = cap.permissionModel, tone = DsStatusTone.NEUTRAL)
                }
                catalogResponse?.source?.takeIf { it.isNotBlank() }?.let { src ->
                    DsStatusPill(label = "catalog: $src", tone = DsStatusTone.SUCCESS)
                }
            }
        }

        // 4. Schema-Driven Controls Form
        if (loading && draft == null) {
            DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                DsLoadingRow(label = "Loading ${descriptor.displayName} controls…")
            }
        }

        if (loadError != null) {
            DsHintBanner(
                text = loadError ?: "",
                tone = DsStatusTone.WARNING,
                actionLabel = "Retry",
                onAction = { refreshTick++ },
            )
        }

        val currentDraft = draft
        if (currentDraft != null && currentDraft.schema.sections.isNotEmpty()) {
            UnifiedSchemaFormRenderer(
                draft = currentDraft,
                onDraftChange = {
                    draft = it
                    saveNotice = null
                },
                onSave = {
                    val patch = currentDraft.dirtyJsonPatch()
                    if (selectedProvider == ProviderId.AGY) {
                        val req = AgyConfigUpdateV2Request(
                            autoExecutionPolicy = (patch["autoExecutionPolicy"] as? JsonPrimitive)?.contentOrNull,
                            nonWorkspaceFileAccessPolicy = (patch["nonWorkspaceFileAccessPolicy"] as? JsonPrimitive)?.contentOrNull,
                            artifactReviewMode = (patch["artifactReviewMode"] as? JsonPrimitive)?.contentOrNull,
                            enableTerminalSandbox = (patch["enableTerminalSandbox"] as? JsonPrimitive)?.booleanOrNull,
                            planningMode = (patch["planningMode"] as? JsonPrimitive)?.contentOrNull,
                        )
                        val hasKnownField = req.autoExecutionPolicy != null ||
                            req.nonWorkspaceFileAccessPolicy != null ||
                            req.artifactReviewMode != null ||
                            req.enableTerminalSandbox != null ||
                            req.planningMode != null
                        if (hasKnownField) {
                            scope.launch {
                                RustBridgeControlStore.updateAgyConfig(req)
                                    .onSuccess {
                                        draft = currentDraft.discard()
                                        saveNotice = "Saved ${descriptor.displayName} config changes."
                                        refreshTick++
                                    }
                                    .onFailure { err ->
                                        saveNotice = "Failed to save ${descriptor.displayName} config: ${err.message ?: "unknown error"}"
                                    }
                            }
                        } else {
                            saveNotice = "Prepared ${currentDraft.overrides.size} unified config change(s) for ${descriptor.displayName} (${patch.keys.joinToString(", ")})."
                        }
                    } else if (selectedProvider == ProviderId.PASEO) {
                        val req = PaseoV2ConfigUpdateRequest(
                            enabled = (patch["enabled"] as? JsonPrimitive)?.booleanOrNull,
                            mode = (patch["mode"] as? JsonPrimitive)?.contentOrNull,
                            endpoint = (patch["endpoint"] as? JsonPrimitive)?.contentOrNull,
                            authMode = (patch["authMode"] as? JsonPrimitive)?.contentOrNull,
                            dataDirectory = (patch["dataDirectory"] as? JsonPrimitive)?.contentOrNull,
                            password = (patch["password"] as? JsonPrimitive)?.contentOrNull,
                            clearPassword = (patch["clearPassword"] as? JsonPrimitive)?.booleanOrNull,
                            localCredential = (patch["localCredential"] as? JsonPrimitive)?.contentOrNull,
                            clearLocalCredential = (patch["clearLocalCredential"] as? JsonPrimitive)?.booleanOrNull,
                        )
                        val hasKnownField = req.enabled != null ||
                            req.mode != null ||
                            req.endpoint != null ||
                            req.authMode != null ||
                            req.dataDirectory != null ||
                            req.password != null ||
                            req.clearPassword != null ||
                            req.localCredential != null ||
                            req.clearLocalCredential != null
                        if (hasKnownField) {
                            scope.launch {
                                RustBridgeControlStore.updatePaseoConfig(req)
                                    .onSuccess {
                                        draft = currentDraft.discard()
                                        saveNotice = "Saved ${descriptor.displayName} config changes."
                                        refreshTick++
                                    }
                                    .onFailure { err ->
                                        saveNotice = "Failed to save ${descriptor.displayName} config: ${err.message ?: "unknown error"}"
                                    }
                            }
                        } else {
                            saveNotice = "Prepared ${currentDraft.overrides.size} unified config change(s) for ${descriptor.displayName} (${patch.keys.joinToString(", ")})."
                        }
                    } else {
                        saveNotice = "Prepared ${currentDraft.overrides.size} unified config change(s) for ${descriptor.displayName} (${patch.keys.joinToString(", ")})."
                    }
                },
            )
        } else if (!loading) {
            DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                DsEmptyState(
                    icon = DsRoundedIcons.Settings,
                    title = "No schema controls advertised",
                    subtitle = "Start the Rust runtime or connect ${descriptor.displayName} to inspect its live control catalog.",
                )
            }
        }

        if (saveNotice != null) {
            DsHintBanner(text = saveNotice ?: "", tone = DsStatusTone.NEUTRAL)
        }

        // 5. Capability-Driven Extension Actions (no hardcoded provider switches)
        val actions = currentDraft?.schema?.actions.orEmpty()
        if (actions.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                DsSectionHeader(title = "Capabilities & Extensions")
                DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                    actions.forEachIndexed { idx, action ->
                        if (idx > 0) {
                            DsHairlineDivider(
                                modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg)
                            )
                        }
                        DsSettingsRow(
                            title = action.title,
                            subtitle = action.subtitle,
                            trailingText = action.badge,
                            showChevron = onOpenCapabilityAction != null,
                            onClick = onOpenCapabilityAction?.let { handler ->
                                { handler(selectedProvider, action.category) }
                            },
                        )
                    }
                }
            }
        }

        // 6. Optional transition link to legacy provider page during parallel rollout
        if (onOpenLegacyProviderPage != null) {
            DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = "Open legacy ${descriptor.displayName} settings",
                    subtitle = "Fallback while migrating remaining provider-native screens",
                    showChevron = true,
                    onClick = { onOpenLegacyProviderPage(selectedProvider) },
                )
            }
        }
    }
}

@Composable
private fun UnifiedGenericAuthCard(
    provider: ProviderId,
    providerName: String,
    status: ProviderAuthStatus?,
    onRefresh: () -> Unit,
    onOpenNativeLogin: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    var busy by remember(provider) { mutableStateOf(false) }
    var actionError by remember(provider) { mutableStateOf<String?>(null) }
    val phase = status?.phase ?: AuthPhase.UNKNOWN
    val (label, tone) = when (phase) {
        AuthPhase.SIGNED_IN -> "Signed in" to DsStatusTone.SUCCESS
        AuthPhase.SIGNING_IN -> "Signing in" to DsStatusTone.NEUTRAL
        AuthPhase.EXPIRED -> "Expired" to DsStatusTone.WARNING
        AuthPhase.ERROR -> "Error" to DsStatusTone.DANGER
        AuthPhase.SIGNED_OUT -> "Signed out" to DsStatusTone.NEUTRAL
        AuthPhase.UNKNOWN -> "Unknown" to DsStatusTone.NEUTRAL
    }
    val summary = listOfNotNull(
        status?.email?.takeIf { it.isNotBlank() } ?: status?.accountLabel?.takeIf { it.isNotBlank() },
        status?.plan?.takeIf { it.isNotBlank() },
        status?.authMode?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")

    DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "$providerName Account", style = AgclioDesign.typography.rowTitle)
                DsStatusPill(label = label, tone = tone)
            }
            if (summary.isNotBlank()) {
                Text(
                    text = summary,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val displayError = actionError ?: status?.error?.takeIf { it.isNotBlank() }
            if (displayError != null) {
                DsHintBanner(text = displayError, tone = DsStatusTone.WARNING)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onOpenNativeLogin != null && phase != AuthPhase.SIGNED_IN) {
                    DsButton(
                        text = androidx.compose.ui.res.stringResource(ai.antigem.core.resources.R.string.agclio_agy_account_sign_in),
                        leadingIcon = DsRoundedIcons.Login,
                        kind = DsButtonKind.PRIMARY,
                        size = DsButtonSize.COMPACT,
                        enabled = !busy,
                        onClick = onOpenNativeLogin,
                    )
                }
                DsButton(
                    text = "Refresh",
                    leadingIcon = DsRoundedIcons.Refresh,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !busy,
                    loading = busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            actionError = null
                            RustBridgeControlStore.updateAuthStatus(
                                AuthStatusUpdateRequest(provider = provider, probeOnly = true)
                            ).onFailure { actionError = it.message }
                            busy = false
                            onRefresh()
                        }
                    },
                )

            }
        }
    }
}

private fun formatUnifiedBalance(balance: kotlinx.serialization.json.JsonElement?): String? = when (balance) {
    null, is JsonNull -> null
    is JsonPrimitive -> balance.contentOrNull?.takeIf { it.isNotBlank() }
    is JsonObject -> {
        val amount = (balance["formatted"] ?: balance["display"] ?: balance["amount"] ?: balance["balance"])
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
        val currency = (balance["currency"] as? JsonPrimitive)?.contentOrNull
        when {
            !amount.isNullOrBlank() && !currency.isNullOrBlank() && !amount.contains(currency, ignoreCase = true) -> "$amount $currency"
            !amount.isNullOrBlank() -> amount
            else -> null
        }
    }
    else -> null
}

private fun formatQuotaWindowSubtitle(windowDurationMins: Long?, resetsAtMs: Long?): String? {
    val parts = buildList {
        windowDurationMins?.takeIf { it > 0L }?.let { mins ->
            val label = when {
                mins % (60L * 24L) == 0L -> "${mins / (60L * 24L)}d window"
                mins % 60L == 0L -> "${mins / 60L}h window"
                else -> "${mins}m window"
            }
            add(label)
        }
        resetsAtMs?.takeIf { it > 0L }?.let { resetAt ->
            val diffMs = resetAt - System.currentTimeMillis()
            if (diffMs > 0L) {
                val totalMins = (diffMs / 60_000L).coerceAtLeast(1L)
                val hours = totalMins / 60L
                val mins = totalMins % 60L
                val days = hours / 24L
                val remHours = hours % 24L
                val rel = when {
                    days > 0L -> if (remHours > 0L) "${days}d ${remHours}h" else "${days}d"
                    hours > 0L -> if (mins > 0L) "${hours}h ${mins}m" else "${hours}h"
                    else -> "${mins}m"
                }
                add("Resets in $rel")
            }
        }
    }
    return parts.joinToString(" · ").ifBlank { null }
}

@Composable
private fun UnifiedQuotaCard(status: ProviderAuthStatus) {
    val balanceText = remember(status.balance) { formatUnifiedBalance(status.balance) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        DsSectionHeader(title = "Usage & Quotas")
        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
            var rowCount = 0
            if (balanceText != null) {
                DsSettingsRow(
                    title = "Balance",
                    trailing = { DsStatusPill(label = balanceText, tone = DsStatusTone.NEUTRAL, numeric = true) },
                )
                rowCount++
            }
            status.quotas.forEach { q ->
                if (rowCount > 0) {
                    DsHairlineDivider(
                        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg)
                    )
                }
                val rem = q.remainingPercent
                val used = q.usedPercent
                val percentText = when {
                    rem != null -> "${rem.roundToInt()}% left"
                    used != null -> "${used.roundToInt()}% used"
                    else -> "—"
                }
                val tone = when {
                    (rem ?: 100.0) <= 10.0 -> DsStatusTone.DANGER
                    (rem ?: 100.0) <= 25.0 -> DsStatusTone.WARNING
                    else -> DsStatusTone.SUCCESS
                }
                DsSettingsRow(
                    title = q.label?.takeIf { it.isNotBlank() } ?: q.id,
                    subtitle = formatQuotaWindowSubtitle(q.windowDurationMins, q.resetsAtMs),
                    trailing = { DsStatusPill(label = percentText, tone = tone, numeric = true) },
                )
                rowCount++
            }
        }
    }
}
