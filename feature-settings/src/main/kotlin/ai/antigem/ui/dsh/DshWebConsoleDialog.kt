package ai.antigem.ui.dsh

import ai.antigem.core.resources.R
import ai.antigem.data.agent.dsh.DshWebConsoleSession
import ai.antigem.ui.components.openAgentSignInBrowser
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import ai.antigem.ui.settings.AgentWebConsoleDialog
import ai.antigem.ui.settings.agentConsoleProfileSupported
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

internal fun dshConsoleProfileSupported(): Boolean = agentConsoleProfileSupported()

/** Never share the app WebView profile or transfer a native DSH credential into a browser. */
@Composable
internal fun DshWebConsoleDialog(
    session: DshWebConsoleSession,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val initialUrl = session.baseUrl + "/"
    AgentWebConsoleDialog(
        sessionKey = session,
        baseUrl = session.baseUrl,
        isCurrentSession = session.isCurrent,
        profilePrefix = "agclio-dsh-",
        title = stringResource(R.string.agclio_dsh_ui_web_console_title),
        backLabel = stringResource(R.string.agclio_dsh_ui_web_console_back),
        refreshLabel = stringResource(R.string.agclio_dsh_native_refresh_engine),
        loadFailedTitle = stringResource(R.string.agclio_dsh_ui_web_console_load_failed),
        unavailableMessage = stringResource(R.string.agclio_dsh_ui_web_console_unavailable),
        externalAction = DsTopBarCapsuleAction(
            DsRoundedIcons.External,
            stringResource(R.string.agclio_dsh_ui_web_console_external),
            onClick = { if (session.isCurrent()) openAgentSignInBrowser(context, initialUrl) }
        ),
        onDismiss = onDismiss,
    )
}
