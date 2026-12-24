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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ai.antigem.data.session.AuthPhase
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
        if (descriptor.agentKind != null) {
            RustProviderAuthControlsCard(
                kind = descriptor.agentKind,
                refreshKey = refreshTick,
            )
        } else {
            UnifiedGenericAuthCard(
                providerName = descriptor.displayName,
                status = authStatus,
                onRefresh = { refreshTick++ },
            )
        }

        if (authStatus != null && authStatus.quotas.isNotEmpty()) {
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
                    // Pending Rust /api/v2/providers/config mutation endpoint: keep draft diff ready & inform cleanly.
                    val count = currentDraft.overrides.size
                    saveNotice = "Prepared $count unified config change(s) for ${descriptor.displayName} (${currentDraft.dirtyJsonPatch().keys.joinToString(", ")})."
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
    providerName: String,
    status: ProviderAuthStatus?,
    onRefresh: () -> Unit,
) {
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
            status?.error?.takeIf { it.isNotBlank() }?.let { err ->
                DsHintBanner(text = err, tone = DsStatusTone.WARNING)
            }
            DsButton(
                text = "Refresh",
                leadingIcon = DsRoundedIcons.Refresh,
                kind = DsButtonKind.SECONDARY,
                size = DsButtonSize.COMPACT,
                onClick = onRefresh,
            )
        }
    }
}

@Composable
private fun UnifiedQuotaCard(status: ProviderAuthStatus) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        DsSectionHeader(title = "Usage & Quotas")
        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
            status.quotas.forEachIndexed { idx, q ->
                if (idx > 0) {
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
                    trailing = { DsStatusPill(label = percentText, tone = tone, numeric = true) },
                )
            }
        }
    }
}
