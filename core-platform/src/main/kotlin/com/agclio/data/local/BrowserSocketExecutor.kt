package com.agclio.data.local

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** The link's coordinator owns this table. Child jobs execute separately, and
 * the same authenticated renderer owner is serialized without blocking others. */
internal class BrowserSocketExecutor(
    private val scope: CoroutineScope,
    private val execute: suspend (RuntimeBridgeHooks.BrowserSessionOwner, String, String, JSONObject, RuntimeBridgeHooks.BrowserDevLease?) -> JSONObject,
    private val onComplete: (Completion) -> Unit,
) {
    data class Completion(val command: BrowserSocketWire.Command, val result: JSONObject?)
    private class Gate(val lock: Mutex = Mutex(), var active: Int = 0)
    // Dev's renderer and the ordinary Agent browser are distinct owners in
    // the same native session. Dev revisions reuse their own serial queue
    // instead of racing a previous revision's in-flight renderer action.
    private data class RouteOwner(val native: RuntimeBridgeHooks.BrowserSessionOwner, val dev: Boolean)
    private data class Entry(val owner: RouteOwner, val gate: Gate, val job: Job)

    private val owners = mutableMapOf<RouteOwner, Gate>()
    private val jobs = mutableMapOf<Long, Entry>()

    fun start(command: BrowserSocketWire.Command) {
        check(command.id !in jobs)
        val route = RouteOwner(command.owner, command.devPreview != null)
        val gate = owners.getOrPut(route) { Gate() }.also { it.active++ }
        val result = AtomicReference<JSONObject?>()
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            gate.lock.withLock {
                // Enter the mutex queue in native arrival order before
                // yielding to the independent renderer execution.
                yield()
                currentCoroutineContext().ensureActive()
                result.set(try {
                    execute(command.owner, command.turnId, command.tool, command.args, command.devPreview)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    browserUnknownOutcome()
                })
            }
        }
        jobs[command.id] = Entry(route, gate, job)
        job.invokeOnCompletion { onComplete(Completion(command, result.get())) }
    }

    fun cancel(id: Long) { jobs[id]?.job?.cancel() }

    fun settle(id: Long) {
        val entry = jobs.remove(id) ?: return
        if (--entry.gate.active == 0) owners.remove(entry.owner)
    }

    fun cancelAll() { jobs.values.forEach { it.job.cancel() } }
}
