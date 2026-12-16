package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsMetricTileData
import ai.antigem.ui.designsystem.DsMetricTileRow
import ai.antigem.ui.designsystem.DsStatusHeroCard
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import ai.antigem.data.agent.codex.CodexAccount
import ai.antigem.data.agent.codex.CodexRateLimits
import ai.antigem.data.agent.codex.CodexState
import ai.antigem.data.agent.codex.CodexStatus
import ai.antigem.ui.agents.codexStatusLabelRes
import ai.antigem.ui.designsystem.DsUsageMeter

@Composable
internal fun CodexSettingsStatusCard(
    account: CodexAccount?,
    limits: CodexRateLimits?,
    status: CodexStatus?,
    state: CodexState,
    cardBg: Color,
) {
    val planLabel = account?.plan?.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() }
        ?: limits?.plan?.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() }
    val versionLabel = status?.version?.takeIf { it.isNotBlank() }
    val codexTone = when {
        status?.running == true || state == CodexState.READY -> DsStatusTone.SUCCESS
        status?.starting == true -> DsStatusTone.WARNING
        state == CodexState.NOT_INSTALLED || !status?.error.isNullOrBlank() -> DsStatusTone.DANGER
        else -> DsStatusTone.NEUTRAL
    }
    val codexStatusBadge = when {
        status?.running == true -> stringResource(R.string.status_card_codex_running)
        state == CodexState.READY -> stringResource(codexStatusLabelRes(state))
        status?.installed == true -> stringResource(R.string.status_card_codex_stopped)
        else -> stringResource(codexStatusLabelRes(state))
    }
    val primaryLimit = limits?.primary
    val codexMetrics = listOf(
        DsMetricTileData(
            label = stringResource(R.string.status_card_codex_plan),
            value = planLabel ?: stringResource(codexStatusLabelRes(state))
        ),
        DsMetricTileData(
            label = stringResource(R.string.status_card_codex_version),
            value = versionLabel ?: "—"
        )
    )
    DsStatusHeroCard(
        title = "Codex",
        subtitle = listOfNotNull(
            planLabel,
            versionLabel?.let { if (it.startsWith("v")) it else "v$it" }
        ).joinToString(" · ").ifBlank { stringResource(codexStatusLabelRes(state)) },
        statusLabel = codexStatusBadge,
        tone = codexTone,
        lifecycleDot = status?.running == true,
        leading = {
            ai.antigem.ui.components.AgentBrandLogo(
                ai.antigem.domain.model.AgentKind.CODEX,
                size = ai.antigem.ui.components.BrandLogoSizes.Settings
            )
        },
        containerColor = cardBg
    ) {
        DsMetricTileRow(items = codexMetrics)
        if (primaryLimit != null) {
            val usedFraction = (primaryLimit.usedPercent / 100.0).toFloat().coerceIn(0f, 1f)
            DsUsageMeter(
                label = stringResource(R.string.codex_settings_screen_usage_limits),
                value = stringResource(R.string.codex_settings_screen_used, primaryLimit.usedPercent.toInt().toString()),
                fraction = usedFraction
            )
        }
    }
}
