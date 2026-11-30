package ai.antigem.data.remote.services

import android.util.Log
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.remote.AgyBridgeService
import kotlinx.coroutines.CancellationException
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient.AgyAuthInfo
import ai.antigem.data.remote.AgyHubClient.AgyAuthStatus
import exa.language_server_pb.AuthLogoutRequest
import exa.language_server_pb.AuthResult
import exa.language_server_pb.GetAuthStatusRequest
import exa.language_server_pb.GetLocalUserInfoRequest
import exa.language_server_pb.GetUserStatusRequest
import exa.language_server_pb.LoginRequest
import exa.language_server_pb.Metadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Dedicated RPC service for authentication, OAuth status, and detailed user profile queries.
 * Uses typed Square Wire AgyLanguageService gRPC client.
 */
class AgyAuthService {
    companion object {
        private const val TAG = "AgyAuthService"
        val instance by lazy { AgyAuthService() }
    }

    suspend fun login(hubUrl: String = AuthPreferences.currentHubUrl): Result<AuthResult?> = withContext(Dispatchers.IO) {
        val req = LoginRequest(is_gcp_tos = false)
        if (!LocalServerManager.ownsAgyHub()) return@withContext AgyLanguageService.Login().executeSafely(req).map { it.auth_result }
        try {
            AgyBridgeService.instance.beginNativeLoginFeedback()
            // Login can wait on the browser; preserve native streaming client's
            // existing timeout instead of the short unary management deadline.
            withAgyHubTimeout(hubUrl, 120) { it.Login().execute(req).auth_result }.also {
                if (it.isFailure || it.getOrNull()?.has_valid_auth == true)
                    AgyBridgeService.instance.clearNativeLoginFeedback()
            }
        } catch (cancelled: CancellationException) {
            AgyBridgeService.instance.clearNativeLoginFeedback()
            throw cancelled
        } catch (failure: Exception) {
            AgyBridgeService.instance.clearNativeLoginFeedback()
            Result.failure(failure)
        }
    }

    suspend fun authLogout(hubUrl: String = AuthPreferences.currentHubUrl): Result<Unit> = withContext(Dispatchers.IO) {
        val req = AuthLogoutRequest()
        if (LocalServerManager.ownsAgyHub()) {
            AgyBridgeService.instance.clearNativeLoginFeedback()
            withAgyHub(hubUrl) { it.AuthLogout().execute(req); Unit }
        } else AgyLanguageService.AuthLogout().executeSafely(req).map { }
    }

    suspend fun getAuthStatus(hubUrl: String = AuthPreferences.currentHubUrl): Result<Boolean> = withContext(Dispatchers.IO) {
        val req = GetAuthStatusRequest()
        if (LocalServerManager.ownsAgyHub()) withAgyHub(hubUrl) {
            checkNotNull(it.GetAuthStatus().execute(req).auth_result).has_valid_auth
        } else AgyLanguageService.GetAuthStatus().executeSafely(req).map { res ->
            res.auth_result?.has_valid_auth == true
        }
    }

    suspend fun getLocalUserInfo(hubUrl: String = AuthPreferences.currentHubUrl): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        val req = GetLocalUserInfoRequest()
        if (LocalServerManager.ownsAgyHub()) withAgyHub(hubUrl) {
            it.GetLocalUserInfo().execute(req).let { res -> res.username to res.home_dir_uri }
        } else AgyLanguageService.GetLocalUserInfo().executeSafely(req).map { res ->
            res.username to res.home_dir_uri
        }
    }

    suspend fun fetchDetailedAuthInfo(
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<AgyAuthInfo> = withContext(Dispatchers.IO) {
        try {
            val rustOwned = LocalServerManager.ownsAgyHub()
            val binding = if (rustOwned) checkNotNull(LocalServerManager.currentAgyHubRpcBinding()) else null
            fun verifyBinding() {
                check(LocalServerManager.ownsAgyHub() == rustOwned &&
                    (binding == null || LocalServerManager.isCurrentAgyHubRpcBinding(binding))) {
                    "Hub authentication binding changed"
                }
            }
            val authStatusRes = if (rustOwned) withAgyHub(hubUrl) { it.GetAuthStatus().execute(GetAuthStatusRequest()) }
                else AgyLanguageService.GetAuthStatus().executeSafely(GetAuthStatusRequest())
            if (authStatusRes.isFailure) {
                return@withContext Result.failure(authStatusRes.exceptionOrNull() ?: Exception("Failed to query GetAuthStatus"))
            }

            val authResult = authStatusRes.getOrThrow().auth_result
            verifyBinding()
            if (rustOwned) checkNotNull(authResult) { "Hub authentication not confirmed" }
            val hasValidAuth = authResult?.has_valid_auth == true

            if (!hasValidAuth) {
                return@withContext Result.success(
                    AgyAuthInfo(
                        status = AgyAuthStatus.UNAUTHENTICATED,
                        isLoggedIn = false
                    )
                )
            }

            val scopesList = authResult.granted_scopes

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

            try {
                val request = GetUserStatusRequest(metadata = Metadata())
                val userStatusRes = if (rustOwned) withAgyHub(hubUrl) { it.GetUserStatus().execute(request) }
                    else AgyLanguageService.GetUserStatus().executeSafely(request)
                val userStatus = userStatusRes.getOrNull()?.user_status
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
            } catch (e: Exception) {
                Log.w(TAG, "GetUserStatus error: ${e.message}")
            }

            var localUsername = ""
            var localHomeDir = ""
            try {
                val localInfo = getLocalUserInfo(hubUrl).getOrNull()
                if (localInfo != null) {
                    localUsername = localInfo.first
                    localHomeDir = localInfo.second
                }
            } catch (_: Exception) {}

            verifyBinding()
            Result.success(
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
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e(TAG, "fetchDetailedAuthInfo error: ${e.javaClass.simpleName}")
            Result.failure(e)
        }
    }
}
