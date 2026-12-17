package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountWallet
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.designsystem.DsStatusHeroCard
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource

@Composable
internal fun DshSettingsStatusCard(
    balanceSummary: String?,
    phase: DshLocalRuntime.Phase,
    statusLabel: String,
    cardBg: Color,
) {
    val dshTone = when (phase) {
        DshLocalRuntime.Phase.RUNNING -> DsStatusTone.SUCCESS
        DshLocalRuntime.Phase.ERROR -> DsStatusTone.DANGER
        DshLocalRuntime.Phase.INSTALLING, DshLocalRuntime.Phase.STARTING -> DsStatusTone.WARNING
        DshLocalRuntime.Phase.STOPPED -> DsStatusTone.NEUTRAL
    }
    DsStatusHeroCard(
        title = "DeepSeek DSH",
        subtitle = balanceSummary?.let { stringResource(R.string.agclio_dsh_native_balance, it) },
        statusLabel = statusLabel,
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
    )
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
