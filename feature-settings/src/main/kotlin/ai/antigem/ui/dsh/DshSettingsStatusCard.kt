package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.domain.model.AgentKind
import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountWallet
import ai.antigem.ui.agents.ProviderAccountHeroCard
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.settings.ComponentTransferProgress
import ai.antigem.ui.settings.Hint
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.math.BigDecimal
import java.math.RoundingMode

@Composable
internal fun DshSettingsStatusCard(
    balanceSummary: String?,
    phase: DshLocalRuntime.Phase,
    statusLabel: String?,
    cardBg: Color,
    signedIn: Boolean = false,
    avatarEmail: String = "",
    avatarName: String = "",
    onTopUp: (() -> Unit)? = null,
) {
    val dshTone = when (phase) {
        DshLocalRuntime.Phase.RUNNING -> DsStatusTone.SUCCESS
        DshLocalRuntime.Phase.ERROR -> DsStatusTone.DANGER
        DshLocalRuntime.Phase.INSTALLING, DshLocalRuntime.Phase.STARTING -> DsStatusTone.WARNING
        DshLocalRuntime.Phase.STOPPED -> if (signedIn) DsStatusTone.SUCCESS else DsStatusTone.NEUTRAL
    }
    val heroTitle = if (signedIn) {
        listOfNotNull("DeepSeek DSH", avatarName.ifBlank { avatarEmail }.takeIf { it.isNotBlank() }).joinToString(" · ")
    } else "DeepSeek DSH"
    ProviderAccountHeroCard(
        agent = AgentKind.DSH,
        title = heroTitle,
        subtitle = balanceSummary?.let { stringResource(R.string.agclio_dsh_native_balance, it) },
        statusBadge = if (onTopUp != null) null else statusLabel,
        statusTone = dshTone,
        cardBg = cardBg,
        signedIn = signedIn,
        showVerifiedBadge = phase == DshLocalRuntime.Phase.RUNNING || signedIn,
        avatarEmail = avatarEmail,
        avatarName = avatarName.ifBlank { avatarEmail },
        lifecycleDot = onTopUp == null && phase == DshLocalRuntime.Phase.RUNNING,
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

@Composable
internal fun DshEngineWorkStatus(
    status: DshLocalRuntime.Status,
    busy: Boolean,
    showLocalVersion: Boolean,
) {
    val installing = status.phase == DshLocalRuntime.Phase.INSTALLING
    if (busy) {
        Spacer(Modifier.height(10.dp))
        if (installing) DshInstallTransfer(status)
        else DsLoadingRow(label = stringResource(R.string.agclio_dsh_native_starting))
    }
    if (status.installed && !installing && showLocalVersion) DshInstalledVersion(status)
}

@Composable
internal fun DshInstallTransfer(status: DshLocalRuntime.Status, modifier: Modifier = Modifier) {
    val progress by DshLocalRuntime.installProgress.collectAsStateWithLifecycle()
    val live = progress?.takeIf { it.runtimeId == status.runtimeId }
    val stage = when (live?.stage) {
        DshLocalRuntime.InstallStage.CACHE -> R.string.dsh_install_progress_cache
        DshLocalRuntime.InstallStage.DOWNLOAD -> R.string.dsh_install_progress_download
        DshLocalRuntime.InstallStage.ARCHIVE -> R.string.dsh_install_progress_archive
        DshLocalRuntime.InstallStage.IMPORT -> R.string.dsh_install_progress_import
        null -> null
    }
    Column(modifier = modifier) {
        ComponentTransferProgress(
            label = stringResource(R.string.component_transfer_dsh),
            processingLabel = stage?.let { stringResource(it) },
        )
        val version = live?.packageVersion
        Hint(
            if (version == null) stringResource(R.string.dsh_install_version_pending)
            else stringResource(R.string.dsh_install_package_version, version)
        )
    }
}

@Composable
private fun DshInstalledVersion(status: DshLocalRuntime.Status) {
    val context = LocalContext.current
    val progress by DshLocalRuntime.installProgress.collectAsStateWithLifecycle()
    val runtimeId = status.runtimeId ?: return
    val executable = status.binaryPath ?: return
    val installedPackage = progress?.takeIf { it.runtimeId == runtimeId }?.packageVersion
    val version = androidx.compose.runtime.key(runtimeId, executable, installedPackage) {
        val result by androidx.compose.runtime.produceState<String?>(null) {
            value = DshLocalRuntime.readInstalledVersion(context, runtimeId, executable)
        }
        result
    }
    Hint(
        if (version == null) stringResource(R.string.dsh_installed_version_unverified)
        else stringResource(R.string.dsh_installed_version, version)
    )
}
