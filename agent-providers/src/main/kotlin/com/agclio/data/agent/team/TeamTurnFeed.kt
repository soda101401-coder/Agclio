package com.agclio.data.agent.team

import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.StreamDisconnect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal interface DotTurnObserver {
    val turnFeed: TeamTurnFeed?
}

/** One v2 feed for a native turn. Provider adapters still own dispatch and the meaning of every receipt. */
internal class TeamTurnFeed(
    private val client: AgclioSessionClient,
    private val key: SessionKey,
    private val live: () -> Boolean,
    private val headers: Map<String, String> = emptyMap(),
    private val streamHeaders: Map<String, String> = headers,
    private val reconcileTerminal: Boolean = false,
) {
    sealed interface Decision {
        data object Await : Decision
        data object Reconnect : Decision
        data class Settled(val outcome: NativeTeamOutcome) : Decision
    }

    class Frame(
        val snapshot: SessionSnapshot?,
        val disconnected: StreamDisconnect?,
        val gap: Boolean,
        private val binding: DotExecutionBinding?,
        private val healthy: () -> Boolean,
    ) {
        suspend fun project(terminal: Boolean = false) {
            val dot = binding ?: return
            dot.projection.accept(snapshot) { !terminal && disconnected == null && !gap && healthy() }
            if (terminal) dot.terminalProjected = true
        }
    }

    class DotExecutionBinding(
        val feed: TeamTurnFeed,
        val initial: SessionSnapshot,
        val projection: DotExecutionProjection,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<DotExecutionBinding>
        @Volatile var terminalProjected = false
    }

    private suspend fun dotExecution() = currentCoroutineContext()[DotExecutionBinding]?.takeIf { it.feed === this }
    suspend fun initialSnapshot(): SessionSnapshot =
        dotExecution()?.initial ?: client.snapshot(key, headers).getOrThrow()

    suspend fun <T> withDotExecution(
        owner: TeamNativeOwner,
        current: () -> Boolean,
        onUpdate: suspend (DotGroupExecutionUpdate) -> Unit,
        run: suspend () -> T,
    ): T {
        if (!live()) return run()
        // A queued send can run alongside awaitNextTurn. Capture the display baseline before
        // dispatch and hand the same snapshot to native observation rather than making a second GET.
        val result = client.snapshot(key, headers)
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val initial = result.getOrNull()?.takeIf { current() && live() && owner.dotSnapshotBelongs(it) }
            ?: return run()
        val projection = client.dotExecutionProjection(owner, initial, owner.dotHeaders(), { current() && live() }, onUpdate)
        val dot = DotExecutionBinding(this, initial, projection)
        return withContext(dot) {
            val outcome = run()
            if (!dot.terminalProjected || reconcileTerminal) projection.reconcile()
            outcome
        }
    }

    suspend fun observe(
        begin: (suspend () -> NativeTeamOutcome?)? = null,
        consume: suspend (Frame) -> Decision,
    ): NativeTeamOutcome? = coroutineScope {
        val binding = dotExecution()
        repeat(4) { attempt ->
            if (attempt > 0) delay(150L * attempt)
            client.openStream(key, extraHeaders = streamHeaders).use { stream ->
                val resync = MutableStateFlow(false)
                val watch = launch(start = CoroutineStart.UNDISPATCHED) {
                    stream.resyncRequests.collect { resync.value = true }
                }
                try {
                    // Restart reads only. Native sends can have happened even if no result reaches us.
                    if (attempt == 0) begin?.invoke()?.let { return@coroutineScope it }
                    var decision: Decision = Decision.Await
                    combine(stream.snapshot, stream.disconnect, resync) { snapshot, disconnected, gap ->
                        Frame(snapshot, disconnected, gap, binding) { stream.disconnect.value == null && !resync.value }
                    }.first { frame ->
                        decision = consume(frame)
                        decision != Decision.Await
                    }
                    (decision as? Decision.Settled)?.let { return@coroutineScope it.outcome }
                } finally {
                    watch.cancel()
                    binding?.projection?.revoke()
                }
            }
        }
        null
    }
}
