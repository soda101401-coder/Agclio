package com.agclio.data.webpreview

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

data class WebPreviewActionStep(
    val action: String,
    val ref: String? = null,
    val value: String? = null,
    val deltaY: Int? = null,
    val settle: Boolean? = null,
    val timeoutMs: Int = 3000,
    val submit: Boolean = false,
)

// An explicit wait supplies the next condition. A caller-specified settle always wins.
private fun WebPreviewActionStep?.isExplicitWait() =
    this?.action == "wait_idle" || this?.action == "wait_text" || this?.action == "wait_selector"

fun previewOwnerChanged(): JSONObject =
    JSONObject().put("ok", false).put("error", "Browser tab or document changed. Inspect the current page before continuing.")

internal fun browserUnderHumanControl() = JSONObject()
    .put("ok", false).put("error", "Browser is under human control. Wait for the user to resume.")

internal suspend fun WebPreviewSession.whileAgentHasControl(call: suspend () -> JSONObject): JSONObject = coroutineScope {
    val start = state.value
    if (start.agentPaused) return@coroutineScope browserUnderHumanControl()
    val reply = async(start = CoroutineStart.LAZY) { call() }
    fun revoked() = state.value.let { it.agentPaused || it.agentControlEpoch != start.agentControlEpoch }
    val watch = launch(start = CoroutineStart.UNDISPATCHED) {
        state.first { it.agentPaused || it.agentControlEpoch != start.agentControlEpoch }
        reply.cancel()
    }
    try {
        val result = reply.await()
        if (revoked()) browserUnderHumanControl() else result
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (revoked()) browserUnderHumanControl() else throw cancelled
    } finally {
        watch.cancel()
    }
}

internal data class PreviewActionOwner(
    val session: WebPreviewSession,
    val host: WebPreviewHost,
    val tabId: String,
    val documentEpoch: Int,
    val controlEpoch: Long = session.state.value.agentControlEpoch,
) {
    fun current(document: Boolean = false): Boolean {
        val state = session.state.value
        return session.isActiveHost(host) && state.activeTabId == tabId &&
            !state.agentPaused && state.agentControlEpoch == controlEpoch &&
            (!document || session.currentDocumentEpoch() == documentEpoch)
    }
}

internal suspend fun runPreviewSteps(
    steps: List<WebPreviewActionStep>,
    execute: suspend (WebPreviewActionStep, Boolean) -> JSONObject,
): JSONObject {
    val results = JSONArray()
    var completed = 0
    var failedAt = -1
    var failureError: String? = null
    for ((index, step) in steps.withIndex()) {
        val nextStep = steps.getOrNull(index + 1)
        val defaultSettle = when {
            nextStep.isExplicitWait() -> false
            step.action == "type" && !step.submit && nextStep != null -> false
            else -> true
        }
        val stepRes = execute(step, step.settle ?: defaultSettle)
        stepRes.put("stepIndex", index)
        stepRes.put("action", step.action)
        results.put(stepRes)
        if (!stepRes.optBoolean("ok", false)) {
            failedAt = index
            failureError = stepRes.optString("error").ifBlank { "Step $index (${step.action}) failed." }
            break
        }
        completed++
    }
    return JSONObject().apply {
        put("ok", failedAt < 0)
        put("completedSteps", completed)
        put("totalSteps", steps.size)
        put("results", results)
        if (failedAt >= 0) {
            put("failedAtIndex", failedAt)
            put("error", failureError)
        }
    }
}

internal suspend fun WebPreviewSession.attachAutoSnapshot(
    target: JSONObject, maxElements: Int, owner: PreviewActionOwner,
) {
    if (!owner.current()) return
    val snap = try {
        snapshotForOwner(owner.copy(documentEpoch = currentDocumentEpoch()),
            inViewportOnly = false,
            maxElements = maxElements.coerceIn(10, 250),
            diff = true,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return
    }
    if (snap.optBoolean("ok", true)) {
        target.put("snapshot", snap)
    }
}

internal class WebPreviewWait {
    private val changes = MutableStateFlow(0L)

    fun signal() {
        changes.update { it + 1 }
    }

    suspend fun await(host: WebPreviewHost, kind: String, target: String?, timeoutMs: Int,
                      isCurrent: () -> Boolean = { true }): JSONObject {
        val idle = kind == "wait_idle"
        val arg = target?.let { JSONObject.quote(it) } ?: "null"
        val script = "JSON.stringify(window.__agclioPreview?window.__agclioPreview.checkWait(${JSONObject.quote(kind)},$arg)" +
            ":{ok:false,error:'Probe not injected'})"
        val start = System.nanoTime()
        fun elapsed() = (System.nanoTime() - start) / 1_000_000
        var last = JSONObject()
        val result = withTimeoutOrNull(timeoutMs.toLong()) {
            while (true) {
                // Record the sequence before evaluating so an event during the WebView callback counts.
                val seen = changes.value
                last = host.evaluateJson(script, isCurrent)
                if (!last.optBoolean("ok") || last.optBoolean(if (idle) "settled" else "matched")) break

                // Silence itself has no event. Recheck at the quiet boundary, with a fallback
                // for page transitions, CSS visibility changes and missing bridge notifications.
                val quiet = if (idle) 200L - last.optLong("quietForMs") else 0L
                val fallback = if (quiet > 0) quiet else 250L
                val recheckMs = minOf(fallback, timeoutMs / 2L)
                withTimeoutOrNull(recheckMs) { changes.first { it != seen } }
            }
            last
        }
        return (result ?: last.put("ok", false).put("timedOut", true)
            .put("error", "$kind timed out after ${timeoutMs}ms")).put("waitedMs", elapsed())
    }
}

internal suspend fun performPreviewAction(
    target: PreviewActionOwner, op: String, ref: String?, value: String?, deltaY: Int?,
    settle: Boolean, timeoutMs: Int, submit: Boolean = false, beforeAction: () -> Unit,
): JSONObject {
    val host = target.host
    if (target.session.state.value.agentPaused) return browserUnderHumanControl()
    if (!target.current(document = ref != null)) return previewOwnerChanged()
    val boundedTimeout = timeoutMs.coerceIn(200, 8000)
    val res = when (op) {
        "reload" -> host.reload { target.current() }
        "back" -> host.goBack().also {
            if (settle && it.optBoolean("ok", false)) {
                val settleRes = target.session.waits.await(host, "wait_idle", null, boundedTimeout.coerceAtMost(2000)) { target.current() }
                it.put("settled", settleRes.optBoolean("settled", false)).put("waitedMs", settleRes.optLong("waitedMs", 0L))
            }
        }
        "forward" -> host.goForward().also {
            if (settle && it.optBoolean("ok", false)) {
                val settleRes = target.session.waits.await(host, "wait_idle", null, boundedTimeout.coerceAtMost(2000)) { target.current() }
                it.put("settled", settleRes.optBoolean("settled", false)).put("waitedMs", settleRes.optLong("waitedMs", 0L))
            }
        }
        "wait_idle", "wait_text", "wait_selector" ->
            target.session.waits.await(host, op, value, boundedTimeout) { target.current() }
        else -> {
            if (op == "click" || op == "type" || op == "press_key") {
                beforeAction()
            }
            val refArg = if (ref == null) "null" else JSONObject.quote(ref)
            val valArg = if (value == null) "null" else JSONObject.quote(value)
            val dyArg = deltaY?.toString() ?: "null"
            val execRes = host.evaluateJson(
                "JSON.stringify(window.__agclioPreview?window.__agclioPreview.act(${JSONObject.quote(op)},$refArg,$valArg,$dyArg,$submit):{ok:false,error:'Probe not injected'})"
            ) { target.current(document = ref != null) }
            if (settle && execRes.optBoolean("ok", false) && (op == "click" || op == "type" || op == "press_key")) {
                val settleRes = target.session.waits.await(host, "wait_idle", null, boundedTimeout.coerceAtMost(2000)) { target.current() }
                execRes.put("settled", settleRes.optBoolean("settled", false))
                execRes.put("waitedMs", settleRes.optLong("waitedMs", 0L))
                if (settleRes.optBoolean("timedOut")) execRes.put("settleTimedOut", true)
                if (settleRes.has("pending")) execRes.put("pending", settleRes.optJSONArray("pending"))
                execRes.put("consoleErrors", settleRes.optInt("consoleErrors", target.session.state.value.consoleErrors))
                execRes.put("networkErrors", settleRes.optInt("networkErrors", target.session.state.value.networkErrors))
            }
            execRes
        }
    }
    return res
}
