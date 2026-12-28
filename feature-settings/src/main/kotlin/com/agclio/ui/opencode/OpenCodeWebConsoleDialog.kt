package com.agclio.ui.opencode

import com.agclio.core.resources.R
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustOpenCodeRuntime
import com.agclio.data.preferences.AuthPreferences
import com.agclio.ui.settings.AgentWebConsoleDialog
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class OpenCodeWebConsoleSession(val baseUrl: String, val isCurrent: () -> Boolean)

/** Resolve only the active local generation. Do not bind, launch, or read the terminal environment. */
internal suspend fun localOpenCodeConsole(context: Context, runtimeId: String): OpenCodeWebConsoleSession? {
    if (AuthPreferences.isRemoteEndpoint()) return null
    try {
        val active = RustOpenCodeRuntime.activeConnection(context, runtimeId) ?: return null
        val endpoint = RustOpenCodeRuntime.terminalTarget(context, runtimeId, active.generation)
            .serverUrl.toHttpUrlOrNull() ?: return null
        if (endpoint.scheme != "http" || endpoint.host != "127.0.0.1" || endpoint.port <= 0 ||
            endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty() ||
            endpoint.encodedPath != "/" || endpoint.query != null || endpoint.fragment != null) return null
        fun current() = !AuthPreferences.isRemoteEndpoint() && RuntimeEnvironments.current(context).id == runtimeId &&
            active in RustOpenCodeRuntime.activeConnections(context)
        return OpenCodeWebConsoleSession(endpoint.toString().removeSuffix("/"), ::current).takeIf { current() }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        return null
    }
}

/** Never share the app WebView profile or transfer a native OpenCode credential into a browser. */
@Composable
internal fun OpenCodeWebConsoleDialog(
    session: OpenCodeWebConsoleSession,
    onDismiss: () -> Unit,
) {
    AgentWebConsoleDialog(
        sessionKey = session,
        baseUrl = session.baseUrl,
        isCurrentSession = session.isCurrent,
        profilePrefix = "agclio-opencode-",
        title = stringResource(R.string.agclio_opencode_ui_web_console_title),
        backLabel = stringResource(R.string.agclio_opencode_ui_web_console_back),
        refreshLabel = stringResource(R.string.agclio_opencode_ui_web_console_refresh),
        loadFailedTitle = stringResource(R.string.agclio_opencode_ui_web_console_load_failed),
        unavailableMessage = stringResource(R.string.agclio_opencode_ui_web_console_unavailable),
        authRequiredMessage = stringResource(R.string.agclio_opencode_ui_web_console_auth_required),
        handleHttpAuth = true,
        hideWebViewOnFailure = true,
        onDismiss = onDismiss,
    )
}
