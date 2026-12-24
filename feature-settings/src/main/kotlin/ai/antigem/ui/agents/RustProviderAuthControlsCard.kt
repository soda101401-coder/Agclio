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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ai.antigem.core.resources.R
import ai.antigem.data.session.AuthLoginRequest
import ai.antigem.data.session.AuthLogoutRequest
import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.AuthStatusUpdateRequest
import ai.antigem.data.session.RustBridgeControlStore
import ai.antigem.data.session.ProviderAuthStatus
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import kotlinx.coroutines.launch

/**
 * Thin Kotlin settings card backed exclusively by [RustBridgeControlStore].
 * Replaces the retired legacy `AgyAccountsCard` and `SavedAccountsVaultCard` components.
 */
@Composable
fun RustProviderAuthControlsCard(
    kind: AgentKind,
    refreshKey: Any? = Unit,
    onAfterSync: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    runtimeId: String? = null,
) {
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val authStatuses by RustBridgeControlStore.authStatuses.collectAsStateWithLifecycle()
    val preflight by RustBridgeControlStore.preflight.collectAsStateWithLifecycle()
    val refreshing by RustBridgeControlStore.refreshing.collectAsStateWithLifecycle()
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
        if (runtimeId != null) RustBridgeControlStore.readScopedAuthStatus(providerId, runtimeId).onSuccess { observedStatus = it }
        else RustBridgeControlStore.refreshAuthStatuses()
    }

    val (phaseLabel, phaseTone) = when (effectivePhase) {
        AuthPhase.SIGNED_IN -> stringResource(R.string.claude_settings_screen_signed_in) to DsStatusTone.SUCCESS
        AuthPhase.SIGNING_IN -> stringResource(R.string.agclio_acp_dialog_checking) to DsStatusTone.NEUTRAL
        AuthPhase.EXPIRED -> stringResource(R.string.agy_cloud_ui_not_ready) to DsStatusTone.WARNING
        AuthPhase.ERROR -> stringResource(R.string.agy_cloud_ui_not_ready) to DsStatusTone.DANGER
        AuthPhase.SIGNED_OUT -> stringResource(R.string.settings_signed_out) to DsStatusTone.NEUTRAL
        AuthPhase.UNKNOWN -> stringResource(R.string.agclio_acp_dialog_checking) to DsStatusTone.NEUTRAL
    }

    val summary = listOfNotNull(
        status?.email?.takeIf { it.isNotBlank() } ?: status?.accountLabel?.takeIf { it.isNotBlank() },
        status?.plan?.takeIf { it.isNotBlank() },
        status?.authMode?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")

    DsGroupedCard(modifier = modifier.fillMaxWidth()) {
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
            val displayError = probeError ?: status?.error?.takeIf { it.isNotBlank() }
            if (displayError != null) {
                DsHintBanner(text = displayError, tone = DsStatusTone.WARNING)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DsButton(
                    text = stringResource(R.string.agclio_acp_dialog_refresh),
                    leadingIcon = DsRoundedIcons.Refresh,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !probing && !refreshing,
                    loading = probing || refreshing,
                    onClick = {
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
                    },
                )
                if (effectivePhase == AuthPhase.SIGNED_IN) {
                    DsButton(
                        text = "Sign out",
                        kind = DsButtonKind.OUTLINE,
                        size = DsButtonSize.COMPACT,
                        enabled = !probing && !refreshing,
                        onClick = {
                            scope.launch {
                                probing = true
                                probeError = null
                                val res = RustBridgeControlStore.logoutAuth(
                                    AuthLogoutRequest(provider = providerId)
                                )
                                res.onSuccess { observedStatus = it }
                                res.onFailure { err -> probeError = err.message }
                                probing = false
                                onAfterSync?.invoke()
                            }
                        },
                    )
                } else {
                    DsButton(
                        text = "Sign in",
                        kind = DsButtonKind.PRIMARY,
                        size = DsButtonSize.COMPACT,
                        enabled = !probing && !refreshing && effectivePhase != AuthPhase.SIGNING_IN,
                        onClick = {
                            scope.launch {
                                probing = true
                                probeError = null
                                val res = RustBridgeControlStore.startAuthLogin(
                                    AuthLoginRequest(provider = providerId)
                                )
                                res.onSuccess { updated ->
                                    observedStatus = updated
                                    updated.loginUrl?.takeIf { it.isNotBlank() }?.let { url ->
                                        runCatching { uriHandler.openUri(url) }
                                    }
                                }
                                res.onFailure { err -> probeError = err.message }
                                probing = false
                                onAfterSync?.invoke()
                            }
                        },
                    )
                }
            }
        }
    }
}
