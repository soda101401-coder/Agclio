package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsMetricTileData
import ai.antigem.ui.designsystem.DsMetricTileRow
import ai.antigem.ui.designsystem.DsStatusHeroCard
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountWallet
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone

@Composable
internal fun DshSettingsStatusCard(
    balanceSummary: String?,
    modelsCount: Int,
    connectedMcpCount: Int,
    mcpServersCount: Int,
    activeSchedulesCount: Int,
    schedulesCount: Int,
    phase: DshLocalRuntime.Phase,
    accountValue: String,
    engineValue: String,
    cardBg: Color,
) {
    val dshTone = when (phase) {
        DshLocalRuntime.Phase.RUNNING -> DsStatusTone.SUCCESS
        DshLocalRuntime.Phase.ERROR -> DsStatusTone.DANGER
        DshLocalRuntime.Phase.INSTALLING, DshLocalRuntime.Phase.STARTING -> DsStatusTone.WARNING
        DshLocalRuntime.Phase.STOPPED -> DsStatusTone.NEUTRAL
    }
    val dshMetrics = listOf(
        DsMetricTileData(
            label = stringResource(R.string.status_card_dsh_balance),
            value = balanceSummary ?: "—"
        ),
        DsMetricTileData(
            label = stringResource(R.string.status_card_dsh_models),
            value = modelsCount.toString()
        ),
        DsMetricTileData(
            label = stringResource(R.string.status_card_dsh_mcp),
            value = "$connectedMcpCount/${mcpServersCount}",
            tone = if (connectedMcpCount > 0) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
        ),
        DsMetricTileData(
            label = stringResource(R.string.status_card_dsh_schedules),
            value = activeSchedulesCount.toString(),
            caption = if (schedulesCount > 0) stringResource(R.string.status_card_dsh_schedules_total, schedulesCount) else null,
            tone = if (activeSchedulesCount > 0) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
        )
    )
    DsStatusHeroCard(
        title = "DeepSeek DSH",
        subtitle = accountValue,
        statusLabel = engineValue,
        tone = dshTone,
        lifecycleDot = phase == DshLocalRuntime.Phase.RUNNING,
        leading = {
            AgentBrandLogo(
                agent = AgentKind.DSH,
                size = BrandLogoSizes.Settings,
                tone = BrandLogoTone.BrandColor
            )
        },
        containerColor = cardBg
    ) {
        DsMetricTileRow(items = dshMetrics)
    }
}

@Composable
internal fun formatDshBalance(balance: DshAccountBalance?): String? {
    if (balance == null) return null
    fun List<DshAccountWallet>.fmt(): String =
        filter { it.balance.isNotBlank() }.joinToString(" / ") { "${it.balance} ${it.currency}".trim() }
    val parts = buildList {
        balance.recharge.fmt().takeIf { it.isNotEmpty() }?.let { add(stringResource(R.string.agclio_dsh_native_recharge_balance, it)) }
        balance.bonus.fmt().takeIf { it.isNotEmpty() }?.let { add(stringResource(R.string.agclio_dsh_native_bonus_balance, it)) }
    }
    return parts.joinToString(" · ").takeIf { it.isNotEmpty() }
}
