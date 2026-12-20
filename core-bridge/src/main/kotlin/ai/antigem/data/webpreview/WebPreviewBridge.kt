package ai.antigem.data.webpreview

import java.net.URI
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

enum class WebPreviewViewport { MOBILE, DESKTOP }

data class PickedElementInfo(
    val url: String,
    val tag: String,
    val selector: String,
    val text: String,
    val rectSummary: String,
    val stylesSummary: String,
    val reactComponent: String? = null,
    val reactSource: String? = null,
) {
    fun toChatPrompt(): String = buildString {
        appendLine("Web Preview selected element:")
        if (url.isNotBlank()) appendLine("- URL: $url")
        appendLine("- Selector: `$selector` (`<$tag>`)")
        if (!reactComponent.isNullOrBlank()) {
            val src = reactSource?.let { " ($it)" }.orEmpty()
            appendLine("- React: `$reactComponent`$src")
        }
        if (text.isNotBlank()) appendLine("- Text: \"$text\"")
        if (rectSummary.isNotBlank()) appendLine("- Box: $rectSummary")
        if (stylesSummary.isNotBlank()) appendLine("- Styles: $stylesSummary")
    }.trimEnd()
}

data class WebPreviewState(
    val url: String = "",
    val title: String = "",
    val loading: Boolean = false,
    val viewport: WebPreviewViewport = WebPreviewViewport.MOBILE,
    val erudaEnabled: Boolean = false,
    val pickerActive: Boolean = false,
    val consoleErrors: Int = 0,
    val networkErrors: Int = 0,
    val attached: Boolean = false,
    val lastPicked: PickedElementInfo? = null,
)

/** Live WebView host attached while the Run screen's Preview tab is active. */
interface WebPreviewHost {
    suspend fun navigate(url: String): JSONObject
    suspend fun evaluateJson(script: String): JSONObject
    suspend fun captureScreenshot(savePath: String?): JSONObject
}

/**
 * Process-wide coordinator bridging the Run screen's Dev Preview WebView and
 * [WebPreviewMcp] (`/web-preview` on [ai.antigem.data.remote.AndroidLocalBridgeServer]).
 */
object WebPreviewBridge {
    private val ANSI_ESCAPE = Regex("""\u001B\[[0-9;?]*[A-Za-z]""")
    private val DEV_URL_REGEX = Regex(
        """https?://(?:localhost|127\.0\.0\.1|0\.0\.0\.0|\[::1\]):(\d{2,5})(?:/[^\s"'<>)\]]*)?""",
        RegexOption.IGNORE_CASE
    )

    private val _state = MutableStateFlow(WebPreviewState())
    val state: StateFlow<WebPreviewState> = _state.asStateFlow()

    /** Requests RunScreen to switch to the Preview tab and optionally load a URL. */
    private val _openRequests = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val openRequests: SharedFlow<String> = _openRequests.asSharedFlow()

    @Volatile
    private var activeHost: WebPreviewHost? = null

    fun attachHost(host: WebPreviewHost) {
        activeHost = host
        _state.update { it.copy(attached = true) }
    }

    fun detachHost(host: WebPreviewHost) {
        if (activeHost === host) {
            activeHost = null
            _state.update { it.copy(attached = false, loading = false, pickerActive = false) }
        }
    }

    fun updateState(transform: (WebPreviewState) -> WebPreviewState) {
        _state.update(transform)
    }

    fun requestOpen(url: String) {
        val normalized = normalizeUrl(url)
        if (normalized.isNotBlank()) {
            _state.update { it.copy(url = normalized) }
            _openRequests.tryEmit(normalized)
        }
    }

    fun handleBridgeMessage(rawJson: String) {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "stats" -> {
                _state.update {
                    it.copy(
                        consoleErrors = obj.optInt("consoleErrors", it.consoleErrors),
                        networkErrors = obj.optInt("networkErrors", it.networkErrors),
                    )
                }
            }
            "picked" -> {
                val rect = obj.optJSONObject("rect")
                val rectStr = if (rect != null) {
                    "${rect.optInt("w")}×${rect.optInt("h")} @ (${rect.optInt("x")}, ${rect.optInt("y")})"
                } else ""
                val styles = obj.optJSONObject("styles")
                val stylesStr = if (styles != null) {
                    listOf("display", "fontSize", "color", "backgroundColor", "padding", "margin")
                        .mapNotNull { k -> styles.optString(k).takeIf { it.isNotBlank() }?.let { "$k: $it" } }
                        .joinToString("; ")
                } else ""
                val react = obj.optJSONObject("react")
                val picked = PickedElementInfo(
                    url = obj.optString("url"),
                    tag = obj.optString("tag"),
                    selector = obj.optString("selector"),
                    text = obj.optString("text"),
                    rectSummary = rectStr,
                    stylesSummary = stylesStr,
                    reactComponent = react?.optString("component")?.ifBlank { null },
                    reactSource = react?.optString("source")?.ifBlank { null },
                )
                _state.update { it.copy(pickerActive = false, lastPicked = picked) }
            }
        }
    }

    fun statusJson(): JSONObject {
        val s = _state.value
        return JSONObject().apply {
            put("attached", s.attached)
            put("url", s.url)
            put("title", s.title)
            put("loading", s.loading)
            put("viewport", s.viewport.name.lowercase())
            put("erudaEnabled", s.erudaEnabled)
            put("consoleErrors", s.consoleErrors)
            put("networkErrors", s.networkErrors)
        }
    }

    suspend fun navigate(url: String): JSONObject {
        val normalized = normalizeUrl(url)
        if (normalized.isBlank()) return errorJson("Invalid or empty URL")
        _state.update { it.copy(url = normalized) }
        _openRequests.tryEmit(normalized)
        val host = activeHost ?: return JSONObject().apply {
            put("ok", true)
            put("url", normalized)
            put("note", "Preview tab is not mounted yet; queued URL for when the user opens Run -> Preview.")
        }
        return host.navigate(normalized)
    }

    suspend fun getConsole(level: String?, limit: Int): JSONObject {
        val host = activeHost ?: return notAttachedJson()
        val levelArg = if (level.isNullOrBlank()) "null" else JSONObject.quote(level)
        return host.evaluateJson(
            "JSON.stringify({ok:true,logs:(window.__agclioPreview?window.__agclioPreview.getConsole($levelArg,$limit):[])})"
        )
    }

    suspend fun getNetwork(failedOnly: Boolean, limit: Int): JSONObject {
        val host = activeHost ?: return notAttachedJson()
        return host.evaluateJson(
            "JSON.stringify({ok:true,requests:(window.__agclioPreview?window.__agclioPreview.getNetwork($failedOnly,$limit):[])})"
        )
    }

    suspend fun snapshot(inViewportOnly: Boolean, maxElements: Int): JSONObject {
        val host = activeHost ?: return notAttachedJson()
        return host.evaluateJson(
            "JSON.stringify(window.__agclioPreview?window.__agclioPreview.snapshot({inViewportOnly:$inViewportOnly,maxElements:$maxElements}):{ok:false,error:'Probe not injected'})"
        )
    }

    suspend fun act(op: String, ref: String?, value: String?, deltaY: Int?): JSONObject {
        val host = activeHost ?: return notAttachedJson()
        val refArg = if (ref == null) "null" else JSONObject.quote(ref)
        val valArg = if (value == null) "null" else JSONObject.quote(value)
        val dyArg = deltaY?.toString() ?: "null"
        return host.evaluateJson(
            "JSON.stringify(window.__agclioPreview?window.__agclioPreview.act(${JSONObject.quote(op)},$refArg,$valArg,$dyArg):{ok:false,error:'Probe not injected'})"
        )
    }

    suspend fun evalExpr(expression: String): JSONObject {
        val host = activeHost ?: return notAttachedJson()
        return host.evaluateJson(
            "JSON.stringify(window.__agclioPreview?window.__agclioPreview.evalExpr(${JSONObject.quote(expression)}):{ok:false,error:'Probe not injected'})"
        )
    }

    suspend fun screenshot(savePath: String?): JSONObject {
        val host = activeHost ?: return notAttachedJson()
        return host.captureScreenshot(savePath)
    }

    /**
     * Extracts unique local dev-server URLs from terminal output (normalizing `0.0.0.0` and `[::1]`
     * to `localhost` so Android WebView can connect directly).
     */
    fun extractDevUrls(transcript: String): List<String> {
        if (transcript.isBlank()) return emptyList()
        val clean = ANSI_ESCAPE.replace(transcript, "")
        val seen = LinkedHashSet<String>()
        DEV_URL_REGEX.findAll(clean).forEach { m ->
            val raw = m.value.trimEnd('.', ',', ';', ')')
            val port = m.groupValues[1].toIntOrNull() ?: return@forEach
            if (port in 1024..65535) {
                val normalized = raw
                    .replace("://0.0.0.0:", "://localhost:", ignoreCase = true)
                    .replace("://[::1]:", "://localhost:", ignoreCase = true)
                seen.add(normalized)
            }
        }
        return seen.toList()
    }

    /**
     * Normalizes user-typed dev preview addresses:
     * - `:5173` or `5173` -> `http://localhost:5173`
     * - `localhost:3000` -> `http://localhost:3000`
     * - `http://0.0.0.0:8080` -> `http://localhost:8080`
     */
    fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        val withScheme = when {
            trimmed.matches(Regex("""^:?\d{2,5}(/.*)?$""")) -> "http://localhost:${trimmed.removePrefix(":")}"
            trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            else -> "http://$trimmed"
        }
        return withScheme
            .replace("://0.0.0.0:", "://localhost:", ignoreCase = true)
            .replace("://[::1]:", "://localhost:", ignoreCase = true)
    }

    /**
     * Builds exact scheme+host+port origin allowlist rules for `WebViewCompat.addWebMessageListener`.
     * Wildcard ports (`:*`) are rejected by Chromium's `OriginMatcher`, so explicit loopback origins
     * with exact port are returned whenever a port is present.
     */
    fun allowedOriginRulesFor(url: String): Set<String> {
        val normalized = normalizeUrl(url)
        val uri = runCatching { URI(normalized) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        val host = uri?.host?.lowercase()
        val port = uri?.port ?: -1
        if (scheme !in setOf("http", "https") || host.isNullOrBlank()) return emptySet()
        val portSuffix = if (port > 0) ":$port" else ""
        return if (host == "localhost" || host == "127.0.0.1") {
            setOf("$scheme://localhost$portSuffix", "$scheme://127.0.0.1$portSuffix")
        } else {
            setOf("$scheme://$host$portSuffix")
        }
    }

    private fun notAttachedJson(): JSONObject = errorJson(
        "Web Preview is not currently open. Open Run -> Preview in Agclio (or call web_preview_navigate first)."
    )

    private fun errorJson(msg: String): JSONObject = JSONObject().apply {
        put("ok", false)
        put("error", msg)
    }

    fun formatConsoleForChat(logs: JSONArray, url: String): String = buildString {
        appendLine("Web Preview console errors ($url):")
        for (i in 0 until logs.length()) {
            val item = logs.optJSONObject(i) ?: continue
            appendLine("- [${item.optString("level", "log")}] ${item.optString("text")}")
        }
    }.trimEnd()
}
