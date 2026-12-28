package com.agclio.data.webpreview

import kotlinx.coroutines.CancellationException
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
)

// An explicit wait supplies the next condition. A caller-specified settle always wins.
private fun WebPreviewActionStep?.isExplicitWait() =
    this?.action == "wait_idle" || this?.action == "wait_text" || this?.action == "wait_selector"

internal suspend fun runPreviewSteps(steps: List<WebPreviewActionStep>, maxElements: Int): JSONObject {
    val results = JSONArray()
    var completed = 0
    var failedAt = -1
    var failureError: String? = null
    for ((index, step) in steps.withIndex()) {
        val stepRes = WebPreviewBridge.act(
            op = step.action,
            ref = step.ref,
            value = step.value,
            deltaY = step.deltaY,
            settle = step.settle ?: !steps.getOrNull(index + 1).isExplicitWait(),
            timeoutMs = step.timeoutMs,
            includeSnapshot = false,
            maxElements = maxElements,
        )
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

internal suspend fun WebPreviewBridge.attachAutoSnapshot(target: JSONObject, maxElements: Int) {
    val snap = try {
        snapshot(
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

internal object WebPreviewWait {
    private val changes = MutableStateFlow(0L)

    fun signal() {
        changes.update { it + 1 }
    }

    suspend fun await(host: WebPreviewHost, kind: String, target: String?, timeoutMs: Int): JSONObject {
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
                last = host.evaluateJson(script)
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
