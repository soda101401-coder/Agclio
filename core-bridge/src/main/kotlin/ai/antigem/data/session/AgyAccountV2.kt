package ai.antigem.data.session

import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.QuotaSummaryResponse
import kotlinx.serialization.Serializable

@Serializable
data class AgyAccountV2(
    val isLoggedIn: Boolean,
    val fullName: String = "",
    val email: String = "",
    val username: String = "",
    val homeDir: String = "",
    val userTier: String = "",
    val userTierId: String = "",
    val userTierDescription: String = "",
    val planName: String = "",
    val teamsTier: String = "",
    val availablePromptCredits: Long? = null,
    val availableFlowCredits: Long? = null,
    val upgradeSubscriptionUri: String = "",
    val upgradeSubscriptionText: String = "",
    val profilePictureUrl: String? = null,
    val grantedScopes: List<String> = emptyList(),
)

@Serializable
data class AgyAccountV2Response(
    val success: Boolean,
    val account: AgyAccountV2,
    val models: List<AiModel>? = null,
    val quotaSummary: QuotaSummaryResponse? = null,
)
