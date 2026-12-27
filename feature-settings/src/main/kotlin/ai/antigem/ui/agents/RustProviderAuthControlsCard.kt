package ai.antigem.ui.agents

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ai.antigem.core.resources.R
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.AuthStatusUpdateRequest
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.data.session.ProviderAuthStatus
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsAction
import ai.antigem.ui.designsystem.DsActionGroup
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsHairlineDivider
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.math.roundToInt

/**
 * Thin Kotlin settings card backed exclusively by [RustBridgeControlStore].
 * Replaces the retired legacy `AgyAccountsCard` and `SavedAccountsVaultCard` components.
 */
@Composable
fun RustProviderAuthControlsCard(
    kind: AgentKind,
    refreshKey: Any? = Unit,
    onAfterSync: (() -> Unit)? = null,
    onOpenNativeLogin: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    runtimeId: String? = null,
    showAccountCard: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    val authCatalog by RustBridgeControlStore.scopedAuthCatalog.collectAsStateWithLifecycle()
    val authStatuses = RustBridgeControlStore.currentAuthRows(authCatalog)
    val preflight by RustBridgeControlStore.preflight.collectAsStateWithLifecycle()
    val refreshing by RustBridgeControlStore.refreshing.collectAsStateWithLifecycle()
    val rustHostStatus by LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val bridgeReady = AuthPreferences.isRemoteEndpoint() || rustHostStatus is LocalServerStatus.Running
    val routeScope = RustPublicServices.sharedBridgeScope()
    var probing by remember(kind, runtimeId, routeScope) { mutableStateOf(false) }
    var probeError by remember(kind, runtimeId, routeScope) { mutableStateOf<String?>(null) }
    var observedStatus by remember(kind, runtimeId, routeScope) { mutableStateOf<ProviderAuthStatus?>(null) }

    val providerId = remember(kind) { RustBridgeControlStore.providerIdFor(kind) }
    val status = observedStatus ?: authStatuses[providerId].takeIf { runtimeId == null }
    val preflightProvider = preflight?.providers?.firstOrNull {
        it.provider.equals(providerId.wire, ignoreCase = true)
    }
    val effectivePhase = status?.phase?.takeUnless { it == AuthPhase.UNKNOWN }
        ?: preflightProvider?.authPhase.takeIf { runtimeId == null && observedStatus == null }
        ?: AuthPhase.UNKNOWN

    LaunchedEffect(kind, refreshKey, runtimeId, routeScope) {
        if (runtimeId != null) {
            probing = true
            probeError = null
            try {
                RustBridgeControlStore.readScopedAuthStatus(providerId, runtimeId)
                    .onSuccess { observedStatus = it }
                    .onFailure { err -> probeError = err.message }
            } finally {
                probing = false
            }
        } else {
            RustBridgeControlStore.refreshAuthStatuses()
        }
    }

    val missingBinary = runtimeId == null && observedStatus == null && preflightProvider?.binaryInstalled == false
    val (phaseLabel, phaseTone) = when (effectivePhase) {
        AuthPhase.SIGNED_IN -> stringResource(R.string.claude_settings_screen_signed_in) to DsStatusTone.SUCCESS
        AuthPhase.SIGNING_IN -> stringResource(R.string.agclio_acp_dialog_checking) to DsStatusTone.NEUTRAL
        AuthPhase.EXPIRED -> stringResource(R.string.agy_cloud_ui_not_ready) to DsStatusTone.WARNING
        AuthPhase.ERROR -> stringResource(R.string.agy_cloud_ui_not_ready) to DsStatusTone.DANGER
        AuthPhase.SIGNED_OUT -> if (missingBinary) {
            stringResource(R.string.agclio_settings_dsh_not_installed) to DsStatusTone.WARNING
        } else {
            stringResource(R.string.settings_signed_out) to DsStatusTone.NEUTRAL
        }
        AuthPhase.UNKNOWN -> when {
            probing || refreshing -> stringResource(R.string.agclio_acp_dialog_checking) to DsStatusTone.NEUTRAL
            missingBinary -> stringResource(R.string.agclio_settings_dsh_not_installed) to DsStatusTone.WARNING
            probeError != null -> stringResource(R.string.agy_cloud_ui_not_ready) to DsStatusTone.WARNING
            else -> stringResource(R.string.agclio_settings_not_connected) to DsStatusTone.NEUTRAL
        }
    }

    val summary = listOfNotNull(
        status?.email?.takeIf { it.isNotBlank() } ?: status?.accountLabel?.takeIf { it.isNotBlank() },
        status?.plan?.takeIf { it.isNotBlank() },
        status?.authMode?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")

    if (showAccountCard) DsGroupedCard(modifier = modifier.fillMaxWidth()) {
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
                Text(
                    text = stringResource(R.string.claude_settings_screen_account),
                    style = AgclioDesign.typography.rowTitle,
                )
                DsStatusPill(label = phaseLabel, tone = phaseTone)
            }
            if (summary.isNotBlank()) {
                Text(
                    text = summary,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val displayError = probeError
                ?: status?.error?.takeIf { it.isNotBlank() }
                ?: preflightProvider?.authError?.takeIf { runtimeId == null && observedStatus == null && it.isNotBlank() }
            val preflightActionHint = preflightProvider?.nextAction
                ?.takeIf { runtimeId == null && observedStatus == null && displayError == null && effectivePhase != AuthPhase.SIGNED_IN }
                ?.takeIf { it.isNotBlank() && it != "none" && it != "ready" }
            if (displayError != null) {
                val errorTone = if (effectivePhase == AuthPhase.ERROR) DsStatusTone.DANGER else DsStatusTone.WARNING
                DsHintBanner(text = displayError, tone = errorTone)
            } else if (preflightActionHint != null) {
                DsHintBanner(text = preflightActionHint.replace('_', ' '), tone = DsStatusTone.NEUTRAL)
            }
            DsActionGroup(
                actions = buildList {
                    if(onOpenNativeLogin != null && effectivePhase != AuthPhase.SIGNED_IN) add(DsAction(
                        label = androidx.compose.ui.res.stringResource(ai.antigem.core.resources.R.string.agclio_agy_account_sign_in),
                        onClick=onOpenNativeLogin,kind=DsButtonKind.PRIMARY,enabled=(!AuthPreferences.isRemoteEndpoint() || bridgeReady) && !(probing || refreshing),leadingIcon=DsRoundedIcons.Login
                    ))
                    add(DsAction(label=stringResource(R.string.agclio_acp_dialog_refresh),kind=DsButtonKind.SECONDARY,enabled=bridgeReady && !(probing || refreshing),loading=probing || refreshing,
                        leadingIcon=DsRoundedIcons.Refresh,onClick={
                        scope.launch {
                            probing = true
                            probeError = null
                            val res = RustBridgeControlStore.updateAuthStatus(
                                AuthStatusUpdateRequest(
                                    provider = providerId,
                                    probeOnly = true,
                                ), runtimeId = runtimeId,
                            )
                            res.onSuccess { observedStatus = it }
                            res.onFailure { err -> probeError = err.message }
                            probing = false
                            onAfterSync?.invoke()
                        }
                    }))
                },
                size=DsButtonSize.COMPACT,
            )
        }
    }
    // Codex has a native Usage page and Claude has its native Plan Usage on this
    // account page. Neither gets a second quota display. Other providers retain
    // actual observations from the retired dashboard, without a second owner.
    status?.takeUnless { kind == AgentKind.CODEX || kind == AgentKind.CLAUDE }?.let { observed ->
        val quotaStatus = if (kind == AgentKind.DSH) observed.copy(balance = null) else observed
        if (quotaStatus.quotas.isNotEmpty() || formatProviderBalance(quotaStatus.balance) != null)
            ProviderQuotaCard(quotaStatus)
    }
}

private fun formatProviderBalance(balance: kotlinx.serialization.json.JsonElement?): String? = when (balance) {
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

@Composable
private fun formatQuotaWindowSubtitle(windowDurationMins: Long?, resetsAtMs: Long?): String? {
    val parts = buildList {
        windowDurationMins?.takeIf { it > 0L }?.let { mins ->
            val label = when {
                mins % (60L * 24L) == 0L -> stringResource(R.string.agent_management_quota_days, mins / (60L * 24L))
                mins % 60L == 0L -> stringResource(R.string.agent_management_quota_hours, mins / 60L)
                else -> stringResource(R.string.agent_management_quota_minutes, mins)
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
                add(stringResource(R.string.agent_management_quota_resets, rel))
            }
        }
    }
    return parts.joinToString(" · ").ifBlank { null }
}

@Composable
private fun formatQuotaTitle(id: String, rawLabel: String?): String {
    val genericPrefixes = setOf("group", "default", "primary", "secondary", "5h", "7d")
    val pool = id.substringBefore(":", "").trim()
        .takeIf { it.isNotEmpty() && it.lowercase() !in genericPrefixes }
    val normalized = rawLabel?.trim().orEmpty()
    val localized = when {
        normalized.equals("Weekly Limit Remaining", ignoreCase = true) ->
            stringResource(R.string.agent_management_quota_weekly)
        normalized.equals("Five Hour Limit Remaining", ignoreCase = true) ->
            stringResource(R.string.agent_management_quota_five_hour)
        normalized.isNotEmpty() -> normalized
        else -> id
    }
    return if (pool != null && !localized.contains(pool, ignoreCase = true)) {
        "$pool · $localized"
    } else {
        localized
    }
}

@Composable
private fun ProviderQuotaCard(status: ProviderAuthStatus) {
    val balanceText = remember(status.balance) { formatProviderBalance(status.balance) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
    ) {
        DsSectionHeader(title = stringResource(R.string.agent_management_quota_title))
        DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
            var rowCount = 0
            if (balanceText != null) {
                DsSettingsRow(
                    title = stringResource(R.string.agent_management_quota_balance),
                    trailing = { DsStatusPill(label = balanceText, tone = DsStatusTone.NEUTRAL, numeric = true) },
                )
                rowCount++
            }
            status.quotas.forEach { q ->
                if (rowCount > 0) {
                    ai.antigem.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                }
                val rem = q.remainingPercent?.takeIf { it.isFinite() }
                val used = q.usedPercent?.takeIf { it.isFinite() }
                val percentText = when {
                    rem != null -> stringResource(R.string.agent_management_quota_remaining, rem.roundToInt())
                    used != null -> stringResource(R.string.agent_management_quota_used, used.roundToInt())
                    else -> "—"
                }
                val tone = when {
                    rem == null -> DsStatusTone.NEUTRAL
                    rem <= 10.0 -> DsStatusTone.DANGER
                    rem <= 25.0 -> DsStatusTone.WARNING
                    else -> DsStatusTone.SUCCESS
                }
                DsSettingsRow(
                    title = formatQuotaTitle(q.id, q.label),
                    subtitle = formatQuotaWindowSubtitle(q.windowDurationMins, q.resetsAtMs),
                    trailing = { DsStatusPill(label = percentText, tone = tone, numeric = true) },
                )
                rowCount++
            }
        }
    }
}
