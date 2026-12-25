package ai.antigem.ui.chat

import ai.antigem.core.voice.ClaudeVoiceAccess
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.local.captureRustClaudeVoiceRoute
import ai.antigem.data.session.AgclioV2ServicesClient
import ai.antigem.data.session.ProviderId
import android.content.Context
import kotlinx.coroutines.CancellationException
import java.net.Proxy
import java.util.concurrent.TimeUnit

private val voiceBridgeHttp by lazy {
    SharedHttpClient.root.newBuilder().proxy(Proxy.NO_PROXY)
        .callTimeout(40, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()
}

internal suspend fun resolveClaudeVoiceAccess(context: Context): Result<ClaudeVoiceAccess> = runCatching {
    val route = captureRustClaudeVoiceRoute(context)
    val client = AgclioV2ServicesClient(
        baseUrlProvider = { route.baseUrl }, requestAuthorizer = route.authorize, httpClient = voiceBridgeHttp,
    )
    fun checkOwner() = check(route.isCurrent()) { "Claude voice connection changed." }

    checkOwner()
    val initial = client.claudeVoiceToken().getOrThrow()
    checkOwner()
    val token = if (initial.needsRefresh || initial.status == "expired") {
        // The native status probe is not proof of refresh. Always read back the same login.
        val probe = runCatching {
            client.probeProviderAuth(
                ProviderId.CLAUDE, profile = route.profile, runtimeId = route.runtimeId,
                mayDispatch = route.isCurrent,
            ).getOrThrow()
        }
        probe.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        checkOwner()
        client.claudeVoiceToken().getOrThrow().also { checkOwner() }
    } else initial
    val accessToken = token.accessToken?.takeIf { token.available && it.isNotBlank() }
        ?: error("Claude voice credentials are unavailable.")
    ClaudeVoiceAccess(accessToken, route.isCurrent)
}.onFailure { if (it is CancellationException) throw it }
