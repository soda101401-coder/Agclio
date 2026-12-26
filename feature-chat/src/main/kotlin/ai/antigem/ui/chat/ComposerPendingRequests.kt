package ai.antigem.ui.chat

import ai.antigem.data.session.ApprovalItem
import ai.antigem.data.session.SessionKey
import ai.antigem.data.session.blocksComposer
import ai.antigem.domain.model.AgentRunPhase
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One publication of the Rust pending requests in the selected conversation. */
internal class ComposerPendingRequests(
    val key: SessionKey,
    val items: List<ApprovalItem>,
) {
    fun samePublication(other: ComposerPendingRequests?): Boolean =
        other != null && key == other.key && items.size == other.items.size &&
            items.indices.all { items[it] === other.items[it] }
}

/** A native presentation never owns a request: it may enrich exactly one published item. */
internal fun <T> Map<String, ApprovalItem>.onlyPublished(cards: List<T>, id: (T) -> String): List<T> =
    cards.filter { id(it) in this }

/** Use Rust request metadata, not visible cards or transcript leftovers, for blocking UI state. */
internal fun composerRequestPhase(
    requests: Collection<ApprovalItem>,
    isPermission: (ApprovalItem) -> Boolean,
): AgentRunPhase? = when {
    requests.any { isPermission(it) && it.blocksComposer() } -> AgentRunPhase.WAITING_APPROVAL
    requests.any { it.blocksComposer() } -> AgentRunPhase.WAITING_INPUT
    else -> null
}

internal fun agyComposerApprovalReply(allow: Boolean, scope: String?, reason: String?): JsonObject =
    buildJsonObject {
        put("allow", allow)
        if (allow) put("scope", scope ?: "PERMISSION_SCOPE_ONCE")
        else reason?.takeIf { it.isNotBlank() }?.let { put("userDenyInstruction", it) }
    }
