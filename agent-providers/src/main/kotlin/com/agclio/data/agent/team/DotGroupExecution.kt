package com.agclio.data.agent.team

import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.localTeamHosts
import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.ApprovalItem
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.ToolRecord
import com.agclio.data.session.projectInteractionRequests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** An ephemeral projection of one actual member's native execution. Never a second request owner. */
data class DotGroupExecutionUpdate(
    val tools: List<ToolRecord>,
    val requests: List<DotGroupNativeRequest>,
)

class DotGroupNativeRequest internal constructor(
    val item: ApprovalItem,
    val provider: ProviderId,
    private val answer: suspend (JsonElement?, JsonElement?) -> Result<JsonElement>,
) {
    private val submitted = AtomicBoolean(false)
    suspend fun respond(result: JsonElement?, error: JsonElement?): Result<JsonElement> =
        if (submitted.compareAndSet(false, true)) answer(result, error)
        else Result.failure(IllegalStateException("The native request already has a response attempt"))
}

private fun JsonObject?.scalar(key: String): String? =
    (this?.get(key) as? JsonPrimitive)?.contentOrNull

internal fun TeamNativeOwner.dotSnapshotBelongs(snapshot: SessionSnapshot): Boolean {
    if (snapshot.key.profile != profile || snapshot.key.provider.wire != provider ||
        snapshot.key.conversationId != conversationId || snapshot.bridgeEpoch <= 0L) return false
    val ext = snapshot.nativeExt as? JsonObject
    if (provider == "acp") {
        return executionId != null && ext.scalar("executionId") == executionId &&
            ext.scalar("runtimeId") == runtimeId
    }
    if (runtimeId == null || (snapshot.canonicalMeta.runtimeId != null && snapshot.canonicalMeta.runtimeId != runtimeId)) return false
    val native = when (snapshot.key.provider) {
        ProviderId.CODEX -> ext?.get("codexOwner") as? JsonObject
        ProviderId.CLAUDE -> ext?.get("claudeOwner") as? JsonObject
        ProviderId.AGY -> ext?.get("agyHub") as? JsonObject
        ProviderId.DSH -> ext?.get("dshOwner") as? JsonObject
        else -> null // OpenCode transport generation is pinned by the native route.
    }
    return when (snapshot.key.provider) {
        ProviderId.CODEX, ProviderId.CLAUDE, ProviderId.AGY, ProviderId.DSH ->
            generation != null && native.scalar("runtimeId") == runtimeId &&
                native.scalar("generation") == generation
        else -> snapshot.canonicalMeta.runtimeId == runtimeId
    }
}

internal fun TeamNativeOwner.dotHeaders(): Map<String, String> = buildMap {
    (if (provider == "acp") executionId else runtimeId)?.let {
        put(AgclioSessionClient.INSTANCE_ID_HEADER, it)
    }
    generation?.let {
        when (provider) {
            "codex" -> put(AgclioSessionClient.CODEX_GENERATION_HEADER, it)
            "claude", "agy" -> put("x-agclio-team-generation", it)
            "opencode" -> put("x-agclio-opencode-generation", it)
            else -> Unit
        }
    }
}

private fun SessionSnapshot.uniqueDotRequest(id: String): ApprovalItem? =
    projectInteractionRequests().singleOrNull { it.requestId == id }

/** Read the same v2 event source as ordinary chat. The child remains the sole turn owner.
 * The observation is optional for ordinary IM/Solo, never blocks starting or retries native sends.
 */
internal suspend fun <T> NativeTeamChild.observeDotExecution(
    ownsMember: () -> Boolean,
    onUpdate: (suspend (DotGroupExecutionUpdate) -> Unit)?,
    run: suspend () -> T,
): T = coroutineScope {
    if (onUpdate == null) return@coroutineScope run()
    val owner = nativeOwner ?: return@coroutineScope run()
    val host = RustPublicServices.localTeamHosts.value ?: return@coroutineScope run()
    val provider = ProviderId.entries.firstOrNull { it.wire == owner.provider } ?: return@coroutineScope run()
    val key = SessionKey(owner.profile, provider, owner.conversationId)
    val headers = owner.dotHeaders()
    val client = AgclioSessionClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") })
    val active = AtomicBoolean(true)
    fun current() = active.get() && ownsMember() && nativeOwner == owner &&
        host.isAlive && RustPublicServices.localTeamHosts.value === host
    val initialResult = client.snapshot(key, headers)
    initialResult.exceptionOrNull()?.let { if (it is CancellationException) throw it }
    val initial = initialResult.getOrNull()
        ?.takeIf { current() && owner.dotSnapshotBelongs(it) }
        ?: return@coroutineScope run()
    val baseline = initial.messages.flatMap { it.toolCalls }.associateBy { it.id }
    val latest = AtomicReference<SessionSnapshot?>(initial)
    val authority = AtomicReference<Map<String, DotGroupNativeRequest>>(emptyMap())
    val tools = LinkedHashMap<String, ToolRecord>()
    val stream = try {
        client.openStream(key, initial, headers)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return@coroutineScope run()
    }
    val observer = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            combine(stream.snapshot, stream.disconnect) { snapshot, disconnect -> snapshot to disconnect }
                .takeWhile { (_, disconnect) -> disconnect == null && current() }
                .collect { (snapshot, _) ->
                    if (snapshot == null || !owner.dotSnapshotBelongs(snapshot) ||
                        snapshot.bridgeEpoch != initial.bridgeEpoch || snapshot.revision < initial.revision) {
                        latest.set(null)
                        authority.set(emptyMap())
                        onUpdate(DotGroupExecutionUpdate(tools.values.toList(), emptyList()))
                        return@collect
                    }
                    latest.set(snapshot)
                    snapshot.messages.flatMap { it.toolCalls }.forEach { tool ->
                        if (baseline[tool.id] != tool) tools[tool.id] = tool
                    }
                    val pending = snapshot.projectInteractionRequests().groupBy { it.requestId }
                        .values.mapNotNull { it.singleOrNull() }
                    val previous = authority.get()
                    val requests = pending.associate { item ->
                        val retained = previous[item.requestId]?.takeIf { it.item == item }
                        val request = retained ?: kotlin.run {
                            lateinit var publication: DotGroupNativeRequest
                            publication = DotGroupNativeRequest(item, provider) { result, error ->
                                // A request disappearing and reappearing with the same ID is not
                                // the same publication. Old UI callbacks cannot answer a new request.
                                fun ownsRequest(s: SessionSnapshot?) = current() && s != null &&
                                    authority.get()[item.requestId] === publication &&
                                    owner.dotSnapshotBelongs(s) && s.bridgeEpoch == initial.bridgeEpoch &&
                                    s.uniqueDotRequest(item.requestId) == item
                                if (!ownsRequest(latest.get())) {
                                    Result.failure(IllegalStateException("The member request changed"))
                                } else {
                                    val confirmed = client.snapshot(key, headers)
                                    confirmed.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                                    if (!ownsRequest(confirmed.getOrNull())) {
                                        Result.failure(IllegalStateException("The native request is no longer current"))
                                    } else {
                                        client.respondApproval(key, item.requestId, result, error, headers,
                                            mayDispatch = { ownsRequest(latest.get()) })
                                    }
                                }
                            }
                            publication
                        }
                        item.requestId to request
                    }
                    authority.set(requests)
                    onUpdate(DotGroupExecutionUpdate(tools.values.toList(), requests.values.toList()))
                }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            latest.set(null)
            onUpdate(DotGroupExecutionUpdate(tools.values.toList(), emptyList()))
        } finally {
            latest.set(null)
            authority.set(emptyMap())
            if (current()) onUpdate(DotGroupExecutionUpdate(tools.values.toList(), emptyList()))
        }
    }
    try {
        val result = run()
        observer.cancelAndJoin()
        // The native turn may finish before its last WS delta reaches the display. Reconcile
        // with the same owned snapshot, without starting or retrying the underlying CLI.
        if (current()) {
            val settled = client.snapshot(key, headers)
            settled.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            settled.getOrNull()?.takeIf { owner.dotSnapshotBelongs(it) && it.bridgeEpoch == initial.bridgeEpoch }
                ?.messages?.flatMap { it.toolCalls }?.forEach { tool ->
                    if (baseline[tool.id] != tool) tools[tool.id] = tool
                }
            if (current()) onUpdate(DotGroupExecutionUpdate(tools.values.toList(), emptyList()))
        }
        result
    } finally {
        active.set(false)
        latest.set(null)
        authority.set(emptyMap())
        stream.close()
        observer.cancelAndJoin()
    }
}

