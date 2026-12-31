package com.agclio.data.session

import com.agclio.domain.model.ChatAttachment
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.MessageDeliveryFeedback
import com.agclio.domain.model.MessageRole
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One in-memory visual row per local send intent; not a transcript, retry queue or receipt. */
internal class NativeSendDelivery(private val current: (RustAgentChatBackend.Route) -> Boolean) {
    internal data class Row(
        val route: RustAgentChatBackend.Route,
        val origin: Conversation,
        val message: ChatMessage,
        val nativeId: String? = null,
        val agyOwner: AgySupplementOwner? = null,
    ) {
        fun hasOwner(conv: Conversation) = !conv.readOnly && conv.toProviderId() == origin.toProviderId() &&
            (conv.id == nativeId || (conv.id == origin.id && conv.workspaceUri == origin.workspaceUri &&
                conv.workingDirectory == origin.workingDirectory && conv.cloudProjectId == origin.cloudProjectId &&
                conv.acpProvider == origin.acpProvider))
    }

    val rows = MutableStateFlow<Map<String, Row>>(emptyMap())

    fun stage(
        route: RustAgentChatBackend.Route,
        conv: Conversation,
        txn: String,
        text: String,
        files: List<ChatAttachment>,
        isSupplement: Boolean = false,
        agyOwner: AgySupplementOwner? = null,
    ) {
        val echoId = nativeDeliveryId(conv.toProviderId(), txn)
        val message = ChatMessage(
            id = txn, conversationId = conv.id, role = MessageRole.USER,
            content = text, createdAt = System.currentTimeMillis(),
            attachments = files.map { it.copy(base64 = null) },
            renderClientId = echoId,
            isSupplement = isSupplement,
            supplementDelivery = if (isSupplement) com.agclio.domain.model.SupplementDelivery.SENDING else null,
            deliveryFeedback = MessageDeliveryFeedback.Pending,
        )
        rows.update { all ->
            val prior = all[txn]
            if (prior != null) {
                if (current(prior.route) && prior.hasOwner(conv) &&
                    prior.message.deliveryFeedback is MessageDeliveryFeedback.NotSent) {
                    all + (txn to prior.copy(message = prior.message.copy(deliveryFeedback = MessageDeliveryFeedback.Pending)))
                } else all
            } else {
                // Bound memory only; eviction does not affect persisted editor text or Rust.
                val bounded = if (all.size < 64) all else all - all.keys.first()
                bounded + (txn to Row(route, conv, message, agyOwner = agyOwner))
            }
        }
    }

    fun owner(txn: String?, conv: Conversation?): Row? =
        txn?.let { rows.value[it] }?.takeIf { conv != null && it.hasOwner(conv) && current(it.route) }

    fun bind(txn: String?, conv: Conversation?, id: String): String? {
        txn ?: return null
        val row = owner(txn, conv) ?: return null
        rows.update { all -> all[txn]?.let { all + (txn to it.copy(nativeId = id)) } ?: all }
        return row.message.renderClientId
    }

    fun finish(txn: String?, feedback: MessageDeliveryFeedback, ifPending: Boolean = false) {
        txn ?: return
        rows.update { all ->
            val row = all[txn] ?: return@update all
            val before = row.message.deliveryFeedback
            if (before == feedback || before == MessageDeliveryFeedback.Echoed ||
                (before == MessageDeliveryFeedback.Accepted && feedback != MessageDeliveryFeedback.Echoed) ||
                (ifPending && before != MessageDeliveryFeedback.Pending) ||
                (before == MessageDeliveryFeedback.Unconfirmed && feedback is MessageDeliveryFeedback.NotSent)
            ) all else all + (txn to row.copy(
                message = row.message.copy(
                    deliveryFeedback = feedback,
                    supplementDelivery = if (!row.message.isSupplement) row.message.supplementDelivery else when (feedback) {
                        MessageDeliveryFeedback.Pending -> com.agclio.domain.model.SupplementDelivery.SENDING
                        MessageDeliveryFeedback.Accepted -> if (row.origin.toProviderId() == ProviderId.AGY || row.origin.acpProvider == "agy")
                            com.agclio.domain.model.SupplementDelivery.UNCONFIRMED
                        else com.agclio.domain.model.SupplementDelivery.WAITING_FOR_AGENT
                        MessageDeliveryFeedback.Echoed -> null
                        MessageDeliveryFeedback.Unconfirmed -> com.agclio.domain.model.SupplementDelivery.UNCONFIRMED
                        is MessageDeliveryFeedback.NotSent -> com.agclio.domain.model.SupplementDelivery.NOT_SENT
                    },
                )
            ))
        }
    }

    fun reconcileAgy(snapshot: SessionSnapshot, conversation: Conversation?) {
        if (conversation == null || conversation.id != snapshot.key.conversationId) return
        rows.update { all -> all.mapValues { (_, row) ->
            val owner = row.agyOwner
            val id = row.message.renderClientId
            if (owner == null || id == null || !current(row.route) || !row.hasOwner(conversation) ||
                row.message.deliveryFeedback != MessageDeliveryFeedback.Accepted) row
            else row.copy(message = row.message.copy(supplementDelivery =
                snapshot.agySupplementDelivery(owner, id)))
        } }
    }

    /** The exact native prompt RPC, not the optimistic UI row, owns completion. */
    fun reconcileAgyAcp(snapshot: SessionSnapshot, conversation: Conversation?) {
        if (conversation?.acpProvider != "agy" || conversation.id != snapshot.key.conversationId ||
            snapshot.key.provider != ProviderId.ACP) return
        val ext = snapshot.nativeExt as? JsonObject ?: return
        val execution = (ext["executionId"] as? JsonPrimitive)?.contentOrNull ?: return
        val receipts = ext["acpSteerReceipts"] as? JsonObject ?: return
        rows.update { all -> all.mapValues { (txn, row) ->
            val receipt = receipts[txn] as? JsonObject
            val reason = (receipt?.get("stopReason") as? JsonPrimitive)?.contentOrNull
            if (row.origin.acpProvider != "agy" || !row.message.isSupplement ||
                !current(row.route) || !row.hasOwner(conversation) ||
                row.route.profile.removePrefix("shared:") != snapshot.key.profile.removePrefix("shared:") ||
                row.message.deliveryFeedback != MessageDeliveryFeedback.Accepted ||
                (receipt?.get("executionId") as? JsonPrimitive)?.contentOrNull != execution || reason == null) row
            else row.copy(message = row.message.copy(supplementDelivery = if (reason == "end_turn") null
                else com.agclio.domain.model.SupplementDelivery.UNCONFIRMED))
        } }
    }

    fun messages(source: Map<String, Row>, conv: Conversation?, id: String): List<ChatMessage> {
        if (conv == null || conv.id != id) return emptyList()
        return source.values.mapNotNull { row ->
            row.takeIf { current(it.route) && it.hasOwner(conv) }?.let {
                if (it.message.conversationId == id) it.message else it.message.copy(conversationId = id)
            }
        }
    }
}

/** The drivers that accept a caller-chosen ID echo this exact value, not prompt text. */
internal fun nativeDeliveryId(provider: ProviderId, txn: String): String = when (provider) {
    ProviderId.CLAUDE -> txn.substringAfter('-') // editor transaction suffix is a UUID
    ProviderId.OPENCODE -> {
        val time = txn.substringBefore('-').toLong()
        val hex = ((time * 0x1000) and 0xffffffffffff).toString(16).padStart(12, '0')
        "msg_$hex${txn.substringAfter('-').replace("-", "").take(14)}"
    }
    else -> txn
}

internal fun JsonObject.withNativeDeliveryId(provider: ProviderId, echoId: String?): JsonObject {
    if (echoId == null) return this
    val key = when (provider) {
        ProviderId.AGY -> "clientMessageId"
        ProviderId.CLAUDE -> "uuid"
        ProviderId.CODEX -> "clientUserMessageId"
        ProviderId.DSH -> "requestId"
        ProviderId.OPENCODE -> "id"
        ProviderId.ACP -> return this // the existing bridge turn owner binds clientTxnId
        ProviderId.PASEO -> return this // retired owner: decode only
    }
    return JsonObject(this + (key to JsonPrimitive(echoId)))
}
