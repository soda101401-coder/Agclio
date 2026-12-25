package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexAccount
import ai.antigem.data.agent.codex.CodexRateLimits
import ai.antigem.data.agent.codex.CodexState
import ai.antigem.data.agent.codex.CodexStatus
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.agents.codexStatusLabelRes
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsStatusPill
import ai.antigem.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Lightweight single-line Codex status strip; plan, usage, and version live in the rows below. */
@Composable
internal fun CodexSettingsStatusCard(
    account: CodexAccount?,
    limits: CodexRateLimits?,
    status: CodexStatus?,
    state: CodexState,
    cardBg: Color,
) {
    val codexTone = when {
        state == CodexState.NOT_INSTALLED || !status?.error.isNullOrBlank() -> DsStatusTone.DANGER
        status?.starting == true -> DsStatusTone.WARNING
        status?.running == true || state == CodexState.READY || state == CodexState.INACTIVE -> DsStatusTone.SUCCESS
        else -> DsStatusTone.NEUTRAL
    }
    val codexStatusBadge = when {
        status?.running == true -> stringResource(R.string.status_card_codex_running)
        state == CodexState.READY || state == CodexState.INACTIVE -> stringResource(codexStatusLabelRes(state))
        status?.installed == true -> stringResource(R.string.status_card_codex_stopped)
        else -> stringResource(codexStatusLabelRes(state))
    }
    val identityLabel = listOfNotNull(
        "Codex",
        account?.email?.takeIf { it.isNotBlank() },
        account?.plan?.takeIf { it.isNotBlank() }?.replaceFirstChar { it.uppercase() },
    ).joinToString(" · ")
    val authDiag = ai.antigem.ui.agents.classifyAuthErrorDiagnostic(rawError = status?.error)
    val errorSummary = authDiag?.let { ai.antigem.ui.agents.authErrorDiagnosticText(it) }
        ?: status?.error?.takeIf { it.isNotBlank() }
    val email = account?.email?.takeIf { it.isNotBlank() }.orEmpty()
    ai.antigem.ui.agents.ProviderAccountHeroCard(
        agent = AgentKind.CODEX,
        title = identityLabel,
        statusBadge = codexStatusBadge,
        statusTone = codexTone,
        cardBg = cardBg,
        signedIn = email.isNotBlank() && state != CodexState.SIGNED_OUT,
        showVerifiedBadge = state == CodexState.READY || (state == CodexState.INACTIVE && email.isNotBlank()),
        avatarEmail = email,
        avatarName = email.ifBlank { "Codex" },
        lifecycleDot = status?.running == true,
        errorSummary = errorSummary,
    )
}
