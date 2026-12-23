package ai.antigem.data.remote.services

import android.util.Log
import ai.antigem.data.remote.AgyBridgeService
import kotlinx.coroutines.CancellationException
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient.AgyAuthInfo
import ai.antigem.data.remote.AgyHubClient.AgyAuthStatus
import ai.antigem.data.remote.AgyHubClient.AgyLoginResult
import ai.antigem.data.remote.RemoteServerManager
import exa.language_server_pb.AuthLogoutRequest
import exa.language_server_pb.GetAuthStatusRequest
import exa.language_server_pb.GetLocalUserInfoRequest
import exa.language_server_pb.GetUserStatusRequest
import exa.language_server_pb.LoginRequest
import exa.language_server_pb.Metadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Dedicated RPC service for authentication, OAuth status, and detailed user profile queries.
 * Uses typed Square Wire AgyLanguageService gRPC client.
 */
class AgyAuthService {
    companion object {
        private const val TAG = "AgyAuthService"
        val instance by lazy { AgyAuthService() }
    }

    suspend fun login(hubUrl: String = AuthPreferences.currentHubUrl): Result<AgyLoginResult?> = withContext(Dispatchers.IO) {
        val bridge = AgyBridgeService.instance
        val pinned = kotlinx.coroutines.currentCoroutineContext()[AgyHubPinnedOperation]
        try {
            pinned?.verify()
            val managed = bridge.managedAuthRpc(pinned?.binding, login = true)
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
            withAgyHubTimeout(hubUrl, 120) { client ->
                client.Login().execute(LoginRequest(is_gcp_tos = false)).auth_result?.let { native ->
                    AgyLoginResult(
                        native.has_valid_auth,
                        firstPresent(native.ui_message, native.ineligible?.reason,
                            native.general_error?.reason, native.tos_violation?.message),
                        firstPresent(native.ineligible?.verification_url, native.verification_required?.verification_url)
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        } finally {
            bridge.clearNativeLoginFeedback()
        }
    }

    suspend fun authLogout(hubUrl: String = AuthPreferences.currentHubUrl): Result<Unit> = withContext(Dispatchers.IO) {
        val pinned = kotlinx.coroutines.currentCoroutineContext()[AgyHubPinnedOperation]
        try {
            pinned?.verify()
            val managed = AgyBridgeService.instance.managedAuthRpc(pinned?.binding, login = false)
            if (managed != null) Result.success(Unit)
            else withAgyHub(hubUrl) { it.AuthLogout().execute(AuthLogoutRequest()); Unit }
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

    suspend fun getAuthStatus(hubUrl: String = AuthPreferences.currentHubUrl): Result<Boolean> = withContext(Dispatchers.IO) {
        val req = GetAuthStatusRequest()
        withAgyHub(hubUrl) {
            checkNotNull(it.GetAuthStatus().execute(req).auth_result) { "Hub authentication not confirmed" }.has_valid_auth
        }
    }

}
