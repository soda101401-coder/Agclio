package ai.antigem.data.session

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock

enum class ArtifactDeliveryRoute {
    NATIVE_RESOURCE, LOCAL_WORKSPACE, AGY_CLOUD_REFERENCE, AGY_REMOTE_REFERENCE,
}

/** A presentation receipt identifies a file, not proof the current host can read its bytes. */
internal fun presentedDeliveryRoute(
    provider: ProviderId,
    delivery: StructuredBlock.ArtifactDelivery,
    nativeCloud: Boolean,
    localHost: Boolean,
): ArtifactDeliveryRoute? = when {
    delivery.nativeAttachment != null -> ArtifactDeliveryRoute.NATIVE_RESOURCE
    !delivery.requiresWorkspaceVerification -> null
    provider == ProviderId.AGY && (delivery.agyCloudPresentation || nativeCloud) -> ArtifactDeliveryRoute.AGY_CLOUD_REFERENCE
    localHost -> ArtifactDeliveryRoute.LOCAL_WORKSPACE
    provider == ProviderId.AGY -> ArtifactDeliveryRoute.AGY_REMOTE_REFERENCE
    else -> null
}

class SessionArtifactDeliveryScope internal constructor(
    val ownerToken: Any,
    val route: ArtifactDeliveryRoute,
    val isCurrent: () -> Boolean,
    val currentNativeAttachment: () -> ChatAttachment?,
)

/** Bind opens/public saves to this exact transcript and host/profile/provider generation. */
fun RustAgentChatBackend.artifactDeliveryScope(
    messageId: String,
    delivery: StructuredBlock.ArtifactDelivery,
): SessionArtifactDeliveryScope? {
    val owner = focus?.takeIf(::isCurrentFocus) ?: return null
    val expected = delivery.nativeAttachment

    fun currentMessage() = if (!isCurrentFocus(owner)) null else messages.value.singleOrNull {
        it.id == messageId && it.conversationId == owner.key.conversationId && it.role == MessageRole.ASSISTANT
    }

    // A feed-cache row can survive an equal-value snapshot rebuild. Resolve the
    // live canonical object in the same message, then the existing preview call
    // still requires that exact object and Rust authorizes its opaque receipt.
    fun currentAttachment(): ChatAttachment? = expected?.takeIf { it.rustResourceId != null }?.let { native ->
        currentMessage()?.attachments?.firstOrNull { it == native }
    }

    fun route() = presentedDeliveryRoute(
        owner.key.provider, delivery,
        nativeCloud = nativeExt.value.agyCloudProjectId() != null ||
            currentConversation.value?.let { it.id == owner.key.conversationId && it.isCloud } == true,
        localHost = !AuthPreferences.isRemoteEndpoint() && owner.route.scope == RustPublicServices.sharedBridgeScope(),
    )
    val selectedRoute = route() ?: return null

    fun current(): Boolean = route() == selectedRoute && if (expected != null) {
        currentAttachment() != null
    } else {
        currentMessage()?.structuredBlocks?.any { it == delivery } == true
    }

    return if (current()) SessionArtifactDeliveryScope(owner, selectedRoute, ::current, ::currentAttachment) else null
}
