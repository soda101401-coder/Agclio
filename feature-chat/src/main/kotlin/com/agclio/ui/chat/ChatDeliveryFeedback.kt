package com.agclio.ui.chat

import com.agclio.domain.model.ChatMessage
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionSnapshot
import com.agclio.domain.model.SupplementDelivery
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import com.agclio.domain.model.MessageDeliveryFeedback
import com.agclio.domain.model.MessageRole

/** Match exact user IDs in the same conversation, never equal prompt text. */
internal fun mergeLocalDeliveryMessages(
    canonical: List<ChatMessage>,
    localMessages: List<ChatMessage>,
    visibleQueue: NativeQueuePresentation? = null,
    onEcho: (String) -> Unit = {},
): List<ChatMessage> {
    if (localMessages.isEmpty()) return canonical
    val expected = HashMap<String, MutableSet<String>>()
    for (row in localMessages) {
        expected.getOrPut(row.conversationId) { hashSetOf() }.apply {
            add(row.id)
            row.renderClientId?.let { add(it) }
        }
    }
    val matches = HashMap<Pair<String, String>, Int>()
    canonical.forEachIndexed { i, row ->
        val ids = expected[row.conversationId]
        if (row.role == MessageRole.USER && ids != null) {
            fun index(id: String) {
                if (id !in ids) return
                val key = row.conversationId to id
                if (matches.putIfAbsent(key, i) != null) matches[key] = -1
            }
            index(row.id)
            row.renderClientId?.takeUnless { it == row.id }?.let(::index)
        }
    }
    var adjusted: MutableList<ChatMessage>? = null
    val pending = ArrayList<ChatMessage>()
    val staged = HashSet<Pair<String, String>>()
    for (local in localMessages.sortedBy { it.createdAt }) {
        val key = local.renderClientId ?: local.id
        val scopedKey = local.conversationId to key
        val at = matches[scopedKey] ?: matches[local.conversationId to local.id]
        if (at == null) {
            if (local.deliveryFeedback != MessageDeliveryFeedback.Echoed &&
                !local.hasVisibleNativeQueueRow(visibleQueue) && staged.add(scopedKey)) pending.add(local)
            continue
        }
        if (at >= 0 && local.deliveryFeedback != MessageDeliveryFeedback.Echoed) onEcho(local.id)
        if (at >= 0 && local.renderClientId != null && canonical[at].renderClientId == null) {
            // The canonical row keeps its own action ID and content; only the render key
            // is held steady through pending -> native, even when native uses its own ID.
            val rows = adjusted ?: canonical.toMutableList().also { adjusted = it }
            rows[at] = rows[at].copy(renderClientId = key)
        }
    }
    if (pending.isEmpty()) return adjusted ?: canonical
    return (adjusted ?: canonical.toMutableList()).apply {
        for (local in pending) add(indexOfLast { it.createdAt <= local.createdAt } + 1, local)
    }
}

/** Small immutable view of exactly the native rows the composer can display. */
internal data class NativeQueuePresentation(
    val conversationId: String,
    val provider: ProviderId,
    val clientIds: Set<String>,
)

internal fun SessionSnapshot?.nativeQueuePresentation(): NativeQueuePresentation? {
    if (this == null) return null
    val queueIds = canonicalMeta.queuedItems.mapTo(hashSetOf()) { it.id }
    val clientIds = if (key.provider == ProviderId.AGY) {
        // The native AGY slot ID is the queue action target, not the client ID.
        canonicalMeta.chatChrome?.let { chrome ->
            chrome.agyQueuedClientIds?.toSet() ?: return null
        } ?: run {
            val ext = nativeExt as? JsonObject ?: return null
            if ((ext["agyQueueObservedEpoch"] as? JsonPrimitive)?.longOrNull != bridgeEpoch) return null
            (ext["agyQueuedSlots"] as? JsonArray).orEmpty().mapNotNullTo(hashSetOf()) { value ->
                val slot = value as? JsonObject ?: return@mapNotNullTo null
                fun text(name: String) = (slot[name] as? JsonPrimitive)?.contentOrNull
                text("clientMessageId")?.takeIf { text("id") in queueIds }
            }
        }
    } else queueIds
    return NativeQueuePresentation(key.conversationId, key.provider, clientIds)
}

/** A real queue row already owns the visible content and native force/recall actions.
 * Never settle the intent or suppress a failed or unconfirmed submission on that basis.
 */
private fun ChatMessage.hasVisibleNativeQueueRow(queue: NativeQueuePresentation?): Boolean {
    if (!isSupplement || queue == null || queue.conversationId != conversationId ||
        (deliveryFeedback != MessageDeliveryFeedback.Accepted && deliveryFeedback != MessageDeliveryFeedback.Pending) ||
        supplementDelivery == SupplementDelivery.NOT_SENT || supplementDelivery == SupplementDelivery.UNCONFIRMED) return false
    if (queue.provider == ProviderId.AGY) {
        // The local QUEUED value itself requires the exact AGY owner/epoch receipt.
        return supplementDelivery == SupplementDelivery.QUEUED && renderClientId in queue.clientIds
    }
    return id in queue.clientIds || renderClientId in queue.clientIds
}
