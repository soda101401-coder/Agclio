package ai.antigem.data.remote.services

import android.util.Log
import ai.antigem.data.remote.AgyBridgeService
import kotlinx.coroutines.CancellationException
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient.AgyLoginResult
import ai.antigem.data.remote.RemoteServerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Dedicated RPC service for authentication, OAuth status, and detailed user profile queries.
 * Prefers Rust managed auth RPC and falls back to framed gRPC-Web JSON for legacy remote hubs.
 */
class AgyAuthService {
    companion object {
        private const val TAG = "AgyAuthService"
        val instance by lazy { AgyAuthService() }
    }

    suspend fun login(hubUrl: String = AuthPreferences.currentHubUrl, profile: String? = null): Result<AgyLoginResult?> = withContext(Dispatchers.IO) {
        val bridge = AgyBridgeService.instance
        val pinned = kotlinx.coroutines.currentCoroutineContext()[AgyHubPinnedOperation]
        try {
            pinned?.verify()
            val managed = bridge.managedAuthRpc(pinned?.binding, login = true, profile = profile)
            if (managed != null) return@withContext Result.success(projectLogin(
                managed.optJSONObject("response")?.optJSONObject("authResult"),
                managed.opt("loginConfirmed") as? Boolean))
            if (RemoteServerManager.usesManagedRustAgy()) {
                try {
                    bridge.beginLegacyRemoteLoginFeedback()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "Login URL feedback unavailable: " + failure.javaClass.simpleName)
                }
            }
            withAgyHubJsonTimeout(hubUrl, 120) { client ->
                val res = client.unary("Login", JSONObject().put("isGcpTos", false))
                projectLogin(res.optJSONObject("authResult"), confirmed = null)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        } finally {
            bridge.clearNativeLoginFeedback()
        }
    }

    suspend fun authLogout(hubUrl: String = AuthPreferences.currentHubUrl, profile: String? = null): Result<Unit> = withContext(Dispatchers.IO) {
        val pinned = kotlinx.coroutines.currentCoroutineContext()[AgyHubPinnedOperation]
        try {
            pinned?.verify()
            val managed = AgyBridgeService.instance.managedAuthRpc(pinned?.binding, login = false, profile = profile)
            if (managed != null) Result.success(Unit)
            else withAgyHubJson(hubUrl) { it.unary("AuthLogout"); Unit }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

    private fun projectLogin(native: JSONObject?, confirmed: Boolean?): AgyLoginResult? {
        if (native == null && confirmed == null) return null
        fun JSONObject?.text(key: String): String? = this?.opt(key) as? String
        return AgyLoginResult(
            confirmed ?: (native?.optBoolean("hasValidAuth") == true),
            firstPresent(native.text("uiMessage"), native?.optJSONObject("ineligible").text("reason"),
                native?.optJSONObject("generalError").text("reason"), native?.optJSONObject("tosViolation").text("message")),
            firstPresent(native?.optJSONObject("ineligible").text("verificationUrl"),
                native?.optJSONObject("verificationRequired").text("verificationUrl")),
            confirmationComplete = confirmed != null
        )
    }

    private fun firstPresent(vararg values: String?): String? = values.firstOrNull { !it.isNullOrBlank() }

}
