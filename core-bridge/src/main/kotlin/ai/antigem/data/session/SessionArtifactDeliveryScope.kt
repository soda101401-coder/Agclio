package ai.antigem.data.session

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock

class SessionArtifactDeliveryScope internal constructor(
    val ownerToken: Any,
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

    fun current(): Boolean = if (expected != null) {
        currentAttachment() != null
    } else {
        !AuthPreferences.isRemoteEndpoint() && owner.route.scope == RustPublicServices.sharedBridgeScope() &&
            delivery.requiresWorkspaceVerification && currentMessage()?.structuredBlocks?.any { it == delivery } == true
    }

    return if (current()) SessionArtifactDeliveryScope(owner, ::current, ::currentAttachment) else null
}
