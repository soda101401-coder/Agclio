package com.agclio.data.session

import com.agclio.domain.model.AgentNativeTerminalReceipt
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

/** Immutable StateFlow map: only allocate when a native receipt actually changes a row.
 * All rows are still evaluated; no event is skipped because its payload is unchanged. */
internal inline fun <K,V> Map<K,V>.mapChangedValues(transform:(Map.Entry<K,V>)->V): Map<K,V> {
    var next: MutableMap<K,V>? = null
    for (entry in entries) {
        val changed = transform(entry)
        if (changed != entry.value) {
            val target = next ?: toMutableMap().also { next = it }
            target[entry.key] = changed
        }
    }
    return next ?: this
}

/** One in-memory visual row per local send intent; not a transcript, retry queue or receipt. */
internal class NativeSendDelivery(private val current: (RustAgentChatBackend.Route) -> Boolean) {
    internal data class Row(
        val route: RustAgentChatBackend.Route,
        val origin: Conversation,
        val message: ChatMessage,
        val nativeId: String? = null,
        val agyOwner: AgySupplementOwner? = null,
        // Presentation only: the existing delivery row owns startup until native activity or receipt settlement.
        val startup: Boolean = !message.isSupplement,
        val nativeRunSeen: Boolean = false,
        val baseline: StartupBoundary? = null,
    ) {
        fun hasOwner(conv: Conversation) = !conv.readOnly && conv.toProviderId() == origin.toProviderId() &&
            (conv.id == nativeId || (conv.id == origin.id && conv.workspaceUri == origin.workspaceUri &&
                conv.workingDirectory == origin.workingDirectory && conv.cloudProjectId == origin.cloudProjectId &&
                conv.acpProvider == origin.acpProvider))
    }

    internal data class StartupBoundary(
        val key: SessionKey,
        val epoch: Long?,
        val run: RunState?,
        val terminal: AgentNativeTerminalReceipt?,
    )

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
                    all + (txn to prior.copy(message = prior.message.copy(deliveryFeedback = MessageDeliveryFeedback.Pending),
                        startup = !isSupplement, nativeRunSeen = false, baseline = null))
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

    /** A previously observed native echo can be settled after focus returns to its exact owner. */
    fun hasConfirmedEcho(txn: String, conv: Conversation): Boolean =
        owner(txn, conv)?.let { row ->
            row.origin.acpProvider == conv.acpProvider && row.message.deliveryFeedback == MessageDeliveryFeedback.Echoed
        } == true

    fun bind(txn: String?, conv: Conversation?, id: String): String? {
        txn ?: return null
        conv ?: return null
        while (true) {
            val all = rows.value
            val row = all[txn]?.takeIf { current(it.route) && it.hasOwner(conv) &&
                it.origin.acpProvider == conv.acpProvider } ?: return null
            // A late create/retry cannot redirect this editor intent to another native thread.
            val bound = row.nativeId
            if (bound != null) return row.message.renderClientId.takeIf { bound == id }
            if (rows.compareAndSet(all, all + (txn to row.copy(nativeId = id)))) return row.message.renderClientId
        }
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
                startup = row.startup && feedback !is MessageDeliveryFeedback.NotSent && feedback != MessageDeliveryFeedback.Unconfirmed,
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

    /** Session setup/preview may advertise STARTING then IDLE before a user turn is submitted. */
    fun markNativeSend(txn: String?, key: SessionKey, snapshot: SessionSnapshot?) {
        txn ?: return
        val previous = snapshot?.takeIf { it.key == key }
        val baseline = StartupBoundary(key, previous?.bridgeEpoch, previous?.runState, previous?.nativeTerminalReceipt())
        rows.update { all -> all[txn]?.takeIf { it.startup && current(it.route) &&
            (it.nativeId ?: it.origin.id) == key.conversationId && it.origin.toProviderId() == key.provider &&
            it.route.profile.removePrefix("shared:") == key.profile.removePrefix("shared:") }
            ?.let { all + (txn to it.copy(baseline = baseline)) } ?: all }
    }

    /** Do not let the previous round's terminal snapshot swallow a new editor intent. */
    fun observeStartup(snapshot: SessionSnapshot, conversation: Conversation?) {
        if (conversation == null || conversation.id != snapshot.key.conversationId ||
            conversation.toProviderId() != snapshot.key.provider || rows.value.values.none { it.startup }) return
        rows.update { all -> all.mapChangedValues { (_, row) ->
            if (!row.startup || !current(row.route) || !row.hasOwner(conversation) ||
                row.route.profile.removePrefix("shared:") != snapshot.key.profile.removePrefix("shared:") ||
                row.origin.acpProvider != conversation.acpProvider) row
            else {
                val baseline = row.baseline?.takeIf { it.key == snapshot.key && (it.epoch == null || it.epoch == snapshot.bridgeEpoch) }
                    ?: return@mapChangedValues row
                val terminal = snapshot.nativeTerminalReceipt()
                val nativeRun = snapshot.runState.phase in setOf(RunPhase.STARTING, RunPhase.RUNNING,
                    RunPhase.WAITING_APPROVAL, RunPhase.CANCELLING)
                val newTerminal = (terminal != null && terminal != baseline.terminal && baseline.epoch != null) ||
                    (snapshot.runState.phase == RunPhase.ERROR && snapshot.runState != baseline.run && baseline.run != null)
                when {
                    newTerminal || (row.nativeRunSeen && !nativeRun) -> row.copy(startup = false)
                    nativeRun && !row.nativeRunSeen -> row.copy(nativeRunSeen = true)
                    // Keep the render fallback through the native publication frame.
                    // The actual run always wins in the UI; never remount on idle/terminal.
                    else -> row
                }
            }
        } }
    }

    /** The short accepted/echo handoff is visual only. No terminal or delivery outcome is inferred. */
    fun clearStartup(txn: String?) {
        txn ?: return
        rows.update { all -> all[txn]?.takeIf { it.startup && (it.message.deliveryFeedback == MessageDeliveryFeedback.Accepted ||
            it.message.deliveryFeedback == MessageDeliveryFeedback.Echoed) }?.let { all + (txn to it.copy(startup = false)) } ?: all }
    }

    fun startupMessage(source: Map<String, Row>, conv: Conversation?, id: String): ChatMessage? {
        if (conv == null || conv.id != id) return null
        return source.values.lastOrNull { !it.message.isSupplement && current(it.route) && it.hasOwner(conv) && it.origin.acpProvider == conv.acpProvider }
            ?.takeIf { it.startup }?.message?.let { if (it.conversationId == id) it else it.copy(conversationId = id) }
    }

    fun reconcileAgy(snapshot: SessionSnapshot, conversation: Conversation?) {
        if (conversation == null || conversation.id != snapshot.key.conversationId) return
        rows.update { all -> all.mapChangedValues { (_, row) ->
            val owner = row.agyOwner
            val id = row.message.renderClientId
            if (owner == null || id == null || !current(row.route) || !row.hasOwner(conversation) ||
                row.message.deliveryFeedback != MessageDeliveryFeedback.Accepted) row
            else {
                val next = snapshot.agySupplementDelivery(owner, id)
                if (next == row.message.supplementDelivery) row
                else row.copy(message = row.message.copy(supplementDelivery = next))
            }
        } }
    }

    /** The exact native prompt RPC, not the optimistic UI row, owns completion. */
    fun reconcileAgyAcp(snapshot: SessionSnapshot, conversation: Conversation?) {
        if (conversation?.acpProvider != "agy" || conversation.id != snapshot.key.conversationId ||
            snapshot.key.provider != ProviderId.ACP) return
        val canonicalReceipts = snapshot.canonicalMeta.chatChrome?.acpSteerReceipts ?: return
        if (canonicalReceipts.isEmpty()) return
        rows.update { all -> all.mapChangedValues { (txn, row) ->
            val reason = canonicalReceipts[txn]
            if (row.origin.acpProvider != "agy" || !row.message.isSupplement ||
                !current(row.route) || !row.hasOwner(conversation) ||
                row.route.profile.removePrefix("shared:") != snapshot.key.profile.removePrefix("shared:") ||
                row.message.deliveryFeedback != MessageDeliveryFeedback.Accepted ||
                reason == null) row
            else {
                val next = if (reason == "end_turn") null else com.agclio.domain.model.SupplementDelivery.UNCONFIRMED
                if (next == row.message.supplementDelivery) row
                else row.copy(message = row.message.copy(supplementDelivery = next))
            }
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
        val time = txn.substringBefore('-').toLongOrNull() ?: return txn
        val tail = txn.substringAfter('-', "").replace("-", "").take(14)
        if (tail.length != 14) return txn
        val hex = ((time * 0x1000) and 0xffffffffffff).toString(16).padStart(12, '0')
        "msg_$hex$tail"
    }
    else -> txn
}

internal fun JsonObject.withNativeDeliveryId(provider: ProviderId, echoId: String?, rustOwnedClientTxnId: String? = null): JsonObject {
    if (echoId == null) return this
    // The bundled Rust bridge binds all five native providers (AGY, Codex, DSH,
    // Claude UUID, OpenCode ordered msg_* ID) deterministically from clientTxnId
    // before native dispatch. Direct/old bridges retain explicit wire mapping.
    if (rustOwnedClientTxnId != null &&
        provider in setOf(ProviderId.AGY, ProviderId.CODEX, ProviderId.DSH, ProviderId.CLAUDE, ProviderId.OPENCODE) &&
        echoId == nativeDeliveryId(provider, rustOwnedClientTxnId)
    ) return this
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
