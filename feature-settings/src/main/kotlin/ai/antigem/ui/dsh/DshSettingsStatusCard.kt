package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountWallet
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsStatusHeroCard
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import java.math.BigDecimal
import java.math.RoundingMode

@Composable
internal fun DshSettingsStatusCard(
    balanceSummary: String?,
    phase: DshLocalRuntime.Phase,
    statusLabel: String?,
    cardBg: Color,
    onTopUp: (() -> Unit)? = null,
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
        statusLabel = if (onTopUp != null) null else statusLabel,
        tone = dshTone,
        lifecycleDot = onTopUp == null && phase == DshLocalRuntime.Phase.RUNNING,
        leading = {
            AgentBrandLogo(
                agent = AgentKind.DSH,
                size = BrandLogoSizes.Settings,
                tone = BrandLogoTone.BrandColor
            )
        },
        trailing = onTopUp?.let { click ->
            {
                DsButton(
                    text = stringResource(R.string.composer_panel_balance_top_up),
                    onClick = click,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT
                )
            }
        },
        containerColor = cardBg
    )
}

private fun DshAccountWallet.isPositiveAmount(): Boolean {
    val value = balance.trim().toBigDecimalOrNull() ?: return balance.isNotBlank()
    return value.compareTo(BigDecimal.ZERO) > 0
}

private fun formatDshWalletAmount(wallet: DshAccountWallet): String {
    val raw = wallet.balance.trim()
    val formatted = raw.toBigDecimalOrNull()
        ?.setScale(2, RoundingMode.HALF_UP)
        ?.toPlainString()
        ?: raw
    return when (wallet.currency.trim().uppercase()) {
        "CNY", "RMB" -> "¥$formatted"
        "USD" -> "$$formatted"
        "" -> formatted
        else -> "$formatted ${wallet.currency.trim()}"
    }
}

@Composable
internal fun formatDshBalance(balance: DshAccountBalance?): String? {
    if (balance == null) return null
    fun List<DshAccountWallet>.fmt(): String =
        filter { it.balance.isNotBlank() }.joinToString(" / ", transform = ::formatDshWalletAmount)

    val rechargeNonZero = balance.recharge.filter { it.isPositiveAmount() }
    val bonusNonZero = balance.bonus.filter { it.isPositiveAmount() }
    return when {
        rechargeNonZero.isNotEmpty() && bonusNonZero.isNotEmpty() -> {
            val r = stringResource(R.string.agclio_dsh_native_recharge_balance, rechargeNonZero.fmt())
            val b = stringResource(R.string.agclio_dsh_native_bonus_balance, bonusNonZero.fmt())
            "$r · $b"
        }
        rechargeNonZero.isNotEmpty() -> rechargeNonZero.fmt()
        bonusNonZero.isNotEmpty() -> stringResource(R.string.agclio_dsh_native_bonus_balance, bonusNonZero.fmt())
        balance.recharge.isNotEmpty() -> balance.recharge.fmt()
        balance.bonus.isNotEmpty() -> balance.bonus.fmt()
        else -> null
    }?.takeIf { it.isNotBlank() }
}
