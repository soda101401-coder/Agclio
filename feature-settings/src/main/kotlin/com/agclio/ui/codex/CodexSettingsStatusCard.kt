package com.agclio.ui.codex

import com.agclio.data.agent.codex.CodexAccount
import com.agclio.data.agent.codex.CodexStatus
import com.agclio.domain.model.AgentKind
import com.agclio.ui.agents.ProviderAccountHeroCard
import com.agclio.ui.agents.ProviderAccountHeroState
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Account state only; native daemon/version rightfully live in the service row. */
@Composable
internal fun CodexSettingsStatusCard(
    account: CodexAccount?,
    status: CodexStatus?,
    state: ProviderAccountHeroState,
    cardBg: Color,
    onAction: () -> Unit,
) {
    val authDiag = com.agclio.ui.agents.classifyAuthErrorDiagnostic(rawError = status?.error)
    val errorSummary = authDiag?.let { com.agclio.ui.agents.authErrorDiagnosticText(it) }
        ?: status?.error?.takeIf { it.isNotBlank() && state == ProviderAccountHeroState.UNAVAILABLE }
    ProviderAccountHeroCard(
        agent = AgentKind.CODEX,
        brand = "Codex",
        state = state,
        cardBg = cardBg,
        detail = account?.plan?.takeIf { state.signedIn && it.isNotBlank() }?.replaceFirstChar { it.uppercase() }
            ?: status?.version,
        avatarEmail = account?.email.orEmpty(),
        errorSummary = errorSummary,
        onAction = onAction,
    )
}
