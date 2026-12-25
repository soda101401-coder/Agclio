package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.settings.ComponentTransferProgress
import ai.antigem.ui.designsystem.DsLoadingRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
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
    DsStatusHeroCard(
        title = heroTitle,
        subtitle = balanceSummary?.let { stringResource(R.string.agclio_dsh_native_balance, it) },
        statusLabel = if (onTopUp != null) null else statusLabel,
        tone = dshTone,
        lifecycleDot = onTopUp == null && phase == DshLocalRuntime.Phase.RUNNING,
        leading = {
            if (signedIn && (avatarEmail.isNotBlank() || avatarName.isNotBlank())) {
                ai.antigem.ui.agents.AccountAvatar(
                    email = avatarEmail,
                    displayName = avatarName.ifBlank { avatarEmail },
                    size = BrandLogoSizes.Settings,
                    showVerifiedBadge = phase == DshLocalRuntime.Phase.RUNNING || signedIn,
                )
            } else {
                AgentBrandLogo(
                    agent = AgentKind.DSH,
                    size = BrandLogoSizes.Settings,
                    tone = BrandLogoTone.BrandColor
                )
            }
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
        DshVersionLabel(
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
    DshVersionLabel(
        if (version == null) stringResource(R.string.dsh_installed_version_unverified)
        else stringResource(R.string.dsh_installed_version, version)
    )
}

@Composable
private fun DshVersionLabel(label: String) {
    Text(label, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
