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
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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

/** The tools and native requests shown for one member turn, not another state owner. */
internal class DotExecutionProjection(
    private val owner: TeamNativeOwner,
    private val initial: SessionSnapshot,
    private val current: () -> Boolean,
    private val onUpdate: suspend (DotGroupExecutionUpdate) -> Unit,
    private val confirm: suspend () -> Result<SessionSnapshot>,
    private val respond: suspend (String, JsonElement?, JsonElement?, () -> Boolean) -> Result<JsonElement>,
) {
    private class Frame(
        val revision: Long,
        val requests: Map<String, DotGroupNativeRequest>,
        val connected: () -> Boolean,
    )

    private val authority = AtomicReference<Frame?>(null)
    private val baseline = initial.messages.flatMap { it.toolCalls }.associateBy { it.id }
    private val tools = LinkedHashMap<String, ToolRecord>()
    private var revision = initial.revision
    private var lastUpdate: DotGroupExecutionUpdate? = null

    private fun belongs(snapshot: SessionSnapshot, minimumRevision: Long) =
        owner.dotSnapshotBelongs(snapshot) && snapshot.bridgeEpoch == initial.bridgeEpoch &&
            snapshot.revision >= minimumRevision

    suspend fun accept(
        snapshot: SessionSnapshot?,
        connected: () -> Boolean = { true },
    ) {
        if (!current() || snapshot == null || !belongs(snapshot, revision)) {
            revoke()
            return
        }
        revision = snapshot.revision
        snapshot.messages.flatMap { it.toolCalls }.forEach { tool ->
            if (baseline[tool.id] != tool) tools[tool.id] = tool
        }
        val previous = authority.get()?.requests.orEmpty()
        val requests = if (!connected()) emptyMap() else
            snapshot.projectInteractionRequests().groupBy { it.requestId }.values.mapNotNull { it.singleOrNull() }
                .associate { item ->
                    item.requestId to (previous[item.requestId]?.takeIf { it.item == item } ?: request(item))
                }
        authority.set(Frame(revision, requests, connected))
        publish()
    }

    suspend fun revoke() {
        authority.set(null)
        if (lastUpdate?.requests?.isNotEmpty() == true) publish()
    }

    suspend fun reconcile() {
        if (!current()) return
        val result = confirm()
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        accept(result.getOrNull(), connected = { false })
    }

    private suspend fun publish() {
        if (!current()) return
        val update = DotGroupExecutionUpdate(tools.values.toList(), authority.get()?.requests?.values.orEmpty().toList())
        if (update == lastUpdate) return
        try {
            onUpdate(update)
            lastUpdate = update
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            authority.set(null) // A projection callback cannot decide or replay the native turn.
        }
    }

    private fun request(item: ApprovalItem): DotGroupNativeRequest {
        lateinit var publication: DotGroupNativeRequest
        publication = DotGroupNativeRequest(item, initial.key.provider) { result, error ->
            fun ownedFrame(): Frame? = authority.get()?.takeIf {
                current() && it.connected() && it.requests[item.requestId] === publication
            }
            val displayed = ownedFrame()
            if (displayed == null) {
                Result.failure(IllegalStateException("The member request changed"))
            } else {
                val confirmed = confirm()
                confirmed.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                val fresh = confirmed.getOrNull()
                if (fresh == null || ownedFrame() == null || !belongs(fresh, displayed.revision) ||
                    fresh.projectInteractionRequests().singleOrNull { it.requestId == item.requestId } != item) {
                    Result.failure(IllegalStateException("The native request is no longer current"))
                } else {
                    respond(item.requestId, result, error) { ownedFrame() != null }
                }
            }
        }
        return publication
    }
}

internal interface DotTurnObserver {
    val turnObservation: TeamTurnObservation
}

internal class DotExecutionBinding(
    val observer: TeamTurnObservation,
    val initial: SessionSnapshot,
    val projection: DotExecutionProjection,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<DotExecutionBinding>
}

internal fun AgclioSessionClient.dotExecutionProjection(
    owner: TeamNativeOwner,
    initial: SessionSnapshot,
    headers: Map<String, String>,
    current: () -> Boolean,
    onUpdate: suspend (DotGroupExecutionUpdate) -> Unit,
) = DotExecutionProjection(
    owner, initial, current, onUpdate,
    confirm = { snapshot(initial.key, headers) },
    respond = { id, result, error, mayDispatch ->
        respondApproval(initial.key, id, result, error, headers, mayDispatch)
    },
)

/** The child remains the sole turn owner. Non-adopters keep their original independent observer. */
internal suspend fun <T> NativeTeamChild.observeDotExecution(
    ownsMember: () -> Boolean,
    onUpdate: (suspend (DotGroupExecutionUpdate) -> Unit)?,
    run: suspend () -> T,
): T = coroutineScope {
    if (onUpdate == null) return@coroutineScope run()
    val owner = nativeOwner ?: return@coroutineScope run()
    val host = RustPublicServices.localTeamHosts.value ?: return@coroutineScope run()
    val active = AtomicBoolean(true)
    fun current() = active.get() && ownsMember() && nativeOwner == owner &&
        host.isAlive && RustPublicServices.localTeamHosts.value === host
    (this@observeDotExecution as? DotTurnObserver)?.turnObservation?.let { observer ->
        return@coroutineScope try {
            observer.withDotExecution(owner, ::current, onUpdate, run)
        } finally {
            active.set(false)
        }
    }

    val provider = ProviderId.entries.firstOrNull { it.wire == owner.provider } ?: return@coroutineScope run()
    val key = SessionKey(owner.profile, provider, owner.conversationId)
    val headers = owner.dotHeaders()
    val client = AgclioSessionClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") })
    val initialResult = client.snapshot(key, headers)
    initialResult.exceptionOrNull()?.let { if (it is CancellationException) throw it }
    val initial = initialResult.getOrNull()
        ?.takeIf { current() && owner.dotSnapshotBelongs(it) }
        ?: return@coroutineScope run()
    val projection = client.dotExecutionProjection(owner, initial, headers, ::current, onUpdate)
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
                .collect { (snapshot, _) -> projection.accept(snapshot) { stream.disconnect.value == null } }
        } finally {
            projection.revoke()
        }
    }
    try {
        val result = run()
        observer.cancelAndJoin()
        projection.reconcile()
        result
    } finally {
        active.set(false)
        stream.close()
        observer.cancelAndJoin()
    }
}
