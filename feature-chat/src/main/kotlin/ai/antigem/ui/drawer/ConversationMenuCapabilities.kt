package ai.antigem.ui.drawer

import ai.antigem.data.session.ProviderCapabilities
import ai.antigem.data.session.toProviderId
import ai.antigem.domain.model.Conversation

/**
 * Effective row-menu action availability for a single [Conversation], driven by live
 * Rust [ProviderCapabilities] without hardcoding per-agent branches in UI composables.
 *
 * When live [ProviderCapabilities] have been observed for the owning provider, lifecycle
 * actions the provider marks unsupported are hidden (`supportsFork`, `supportsRename`,
 * `supportsArchive`, `supportsDelete`). When capabilities have not yet been observed
 * (`null`), native sessions fail open while preserving explicit ACP fork readiness
 * ([canForkAcp]) and Paseo's non-forkable constraint.
 */
data class ConversationMenuCapabilities(
    val canFork: Boolean = true,
    val canRename: Boolean = true,
    val canArchive: Boolean = true,
    val canDelete: Boolean = true,
)

internal fun resolveConversationMenuCapabilities(
    conv: Conversation,
    capabilities: ProviderCapabilities?,
    canForkAcp: (String) -> Boolean,
): ConversationMenuCapabilities {
    val acpForkAllowed = conv.acpProvider == null || canForkAcp(conv.id)
    val scopedCapabilities = capabilities?.takeIf { it.provider == conv.toProviderId() }
    if (scopedCapabilities == null) {
        return ConversationMenuCapabilities(
            canFork = !conv.paseo && acpForkAllowed,
            canRename = true,
            canArchive = true,
            canDelete = true,
        )
    }
    return ConversationMenuCapabilities(
        canFork = scopedCapabilities.supportsFork && acpForkAllowed,
        canRename = scopedCapabilities.supportsRename,
        canArchive = scopedCapabilities.supportsArchive,
        canDelete = scopedCapabilities.supportsDelete,
    )
}
