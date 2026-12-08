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

    suspend fun getLocalUserInfo(hubUrl: String = AuthPreferences.currentHubUrl): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        val req = GetLocalUserInfoRequest()
        withAgyHubAccount(hubUrl) {
            it.GetLocalUserInfo().execute(req).let { res -> res.username to res.home_dir_uri }
        }
    }

    suspend fun fetchDetailedAuthInfo(
        hubUrl: String = AuthPreferences.currentHubUrl,
        refreshAuth: Boolean = true,
        onAuthConfirmed: ((Boolean) -> Unit)? = null,
    ): Result<AgyAuthInfo> = withAgyHubAccount(hubUrl) { client ->
            // Automatic UI refresh consumes the native result pinned to this Hub.
            // Explicit checks and remote endpoints still read the native RPC.
            val observed = if (!refreshAuth)
                kotlinx.coroutines.currentCoroutineContext()[AgyHubPinnedOperation]?.binding
            else null
            check(observed == null || observed.loggedIn != null) { "Hub authentication not confirmed" }
            val authResult = if (observed == null)
                checkNotNull(client.GetAuthStatus().execute(GetAuthStatusRequest()).auth_result) {
                    "Hub authentication not confirmed"
                }
            else null
            if ((observed?.loggedIn ?: authResult?.has_valid_auth) != true) {
                onAuthConfirmed?.invoke(false)
                return@withAgyHubAccount AgyAuthInfo(
                    status = AgyAuthStatus.UNAUTHENTICATED,
                    isLoggedIn = false
                )
            }
            onAuthConfirmed?.invoke(true)

            val scopesList = authResult?.granted_scopes ?: observed?.grantedScopes.orEmpty()

            var fullName = ""
            var email = ""
            var userTier = ""
            var userTierId = ""
            var userTierDesc = ""
            var planName = ""
            var teamsTier = ""
            var availablePromptCredits: Long? = null
            var availableFlowCredits: Long? = null
            var monthlyPromptCredits: Long? = null
            var monthlyFlowCredits: Long? = null
            var upgradeUri = ""
            var upgradeText = ""
            var profilePic: String? = null

            val (userStatus, localInfo) = coroutineScope {
                val userStatusDeferred = async(Dispatchers.IO) {
                    try {
                        client.GetUserStatus().execute(GetUserStatusRequest(metadata = Metadata())).user_status
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Log.w(TAG, "GetUserStatus error: ${e.javaClass.simpleName}")
                        null
                    }
                }
                val localInfoDeferred = async(Dispatchers.IO) {
                    try {
                        client.GetLocalUserInfo().execute(GetLocalUserInfoRequest())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                }
                userStatusDeferred.await() to localInfoDeferred.await()
            }

            if (userStatus != null) {
                val nameFromStatus = userStatus.name.takeIf { it.isNotBlank() && it != "null" }
                val emailFromStatus = userStatus.email.takeIf { it.isNotBlank() && it != "null" }
                val picFromStatus = userStatus.profile_picture_url.takeIf { it.isNotBlank() && it != "null" }
                if (!nameFromStatus.isNullOrBlank()) fullName = nameFromStatus
                if (!emailFromStatus.isNullOrBlank()) email = emailFromStatus
                if (!picFromStatus.isNullOrBlank()) profilePic = picFromStatus

                val tierObj = userStatus.user_tier
                if (tierObj != null) {
                    userTier = tierObj.name.ifBlank { tierObj.description }
                    userTierId = tierObj.id
                    userTierDesc = tierObj.description
                    upgradeUri = tierObj.upgrade_subscription_uri
                    upgradeText = tierObj.upgrade_subscription_text
                }

                val planStatus = userStatus.plan_status
                if (planStatus != null) {
                    availablePromptCredits = planStatus.available_prompt_credits.toLong()
                    availableFlowCredits = planStatus.available_flow_credits.toLong()

                    val planInfo = planStatus.plan_info ?: userStatus.plan_info
                    if (planInfo != null) {
                        planName = planInfo.plan_name
                        teamsTier = planInfo.teams_tier.name
                    }
                }
            }

            val localUsername = localInfo?.username.orEmpty()
            val localHomeDir = localInfo?.home_dir_uri.orEmpty()

                AgyAuthInfo(
                    status = AgyAuthStatus.AUTHENTICATED,
                    isLoggedIn = true,
                    fullName = fullName,
                    email = email,
                    username = localUsername,
                    homeDir = localHomeDir,
                    userTier = userTier,
                    userTierId = userTierId,
                    userTierDescription = userTierDesc,
                    planName = planName,
                    teamsTier = teamsTier,
                    availablePromptCredits = availablePromptCredits,
                    availableFlowCredits = availableFlowCredits,
                    monthlyPromptCredits = monthlyPromptCredits,
                    monthlyFlowCredits = monthlyFlowCredits,
                    upgradeSubscriptionUri = upgradeUri,
                    upgradeSubscriptionText = upgradeText,
                    profilePictureUrl = profilePic,
                    grantedScopes = scopesList,
                    isOffline = false
                )
    }
}
