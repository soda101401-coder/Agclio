package ai.antigem.ui.components

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource

import ai.antigem.data.render.RenderBundle
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray

/**
 * Optional host callback for A2UI v1.0 `renderer_to_agent` / `userAction` payloads fired from [A2UiWebSurfaceCard].
 * Chat screens can provide this via `CompositionLocalProvider(LocalA2UiActionHandler provides { payload -> ... })`
 * to forward user button clicks / form submissions directly back to the active Agent session.
 */
val LocalA2UiActionHandler = compositionLocalOf<((String) -> Unit)?> { null }

private val WEB_ONLY_A2UI_COMPONENTS = setOf(
    "button",
    "textfield",
    "text_field",
    "input",
    "checkbox",
    "check_box",
    "choicepicker",
    "choice_picker",
    "multiplechoice",
    "multiple_choice",
    "select",
    "dropdown",
    "slider",
    "datetimeinput",
    "date_time_input",
    "datepicker",
    "switch",
    "toggle",
    "tabs",
    "tab",
    "modal",
    "dialog",
    "image",
    "video",
    "audioplayer",
    "audio_player",
    "icon",
    "list",
    "form"
)

/**
 * Decides whether an `a2ui` block should be routed to the WebUI A2UI v1.0 renderer instead of the
 * lightweight native Compose card renderer:
 * - Compact card JSON (`blocks`) stays on native Compose for 120fps scrolling & zero WebView overhead.
 * - Full A2UI v1.0/v0.9 protocol surfaces containing interactive or extended catalog components
 *   (Button, TextField, ChoicePicker, Slider, Tabs, Image, etc.) or `action`/`@call` bindings
 *   automatically route to the A2UI v1.0 WebUI renderer.
 */
internal fun requiresA2UiWebRenderer(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return false

    val objects = extractTopLevelObjects(trimmed)
    if (objects.isEmpty()) return false

    var hasProtocolEnvelope = false
    for (rawObj in objects) {
        val obj = (rawObj["agent_to_renderer"] as? JsonObject) ?: rawObj
        if (rawObj.containsKey("agent_to_renderer")) hasProtocolEnvelope = true
        if (obj.containsKey("callRendererFunction") || obj.containsKey("callAgentFunction")) {
            return true
        }
        val components = mutableListOf<JsonObject>()
        (obj["updateComponents"] as? JsonObject)?.let { upd ->
            hasProtocolEnvelope = true
            (upd["components"] as? JsonArray)?.forEach { el -> (el as? JsonObject)?.let { components += it } }
        }
        if (obj.containsKey("createSurface") || obj.containsKey("updateDataModel") || obj.containsKey("deleteSurface")) {
            hasProtocolEnvelope = true
        }
        if (obj["components"] is JsonArray) {
            hasProtocolEnvelope = true
            obj["components"]!!.jsonArray.forEach { el -> (el as? JsonObject)?.let { components += it } }
        }

        for (comp in components) {
            val kind = ((comp["component"] ?: comp["type"]) as? JsonPrimitive)?.contentOrNull?.lowercase().orEmpty()
            if (kind in WEB_ONLY_A2UI_COMPONENTS) return true
            if (comp.containsKey("action") || comp.containsKey("@call")) return true
        }
    }

    // If it's an official A2UI protocol payload that the lightweight native subset cannot render,
    // route to the full WebUI A2UI v1.0 renderer instead of falling back to raw code.
    return hasProtocolEnvelope && parseA2UiDocument(trimmed) == null
}

private fun extractTopLevelObjects(trimmed: String): List<JsonObject> {
    val single = runCatching {
        kotlinx.serialization.json.Json {
            ignoreUnknownKeys = true
            isLenient = true
        }.parseToJsonElement(trimmed)
    }.getOrNull()
    if (single is JsonObject) return listOf(single)
    if (single is JsonArray) return single.mapNotNull { it as? JsonObject }

    val parser = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    return trimmed.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("{") && it.endsWith("}") }
        .mapNotNull { line -> runCatching { parser.parseToJsonElement(line) as? JsonObject }.getOrNull() }
        .toList()
}

private fun extractA2UiSurfaceTitle(raw: String): String? {
    val objects = extractTopLevelObjects(raw.trim())
    for (rawObj in objects) {
        val obj = (rawObj["agent_to_renderer"] as? JsonObject) ?: rawObj
        val fromSurface = ((obj["createSurface"] as? JsonObject)?.get("title") as? JsonPrimitive)?.contentOrNull
        if (!fromSurface.isNullOrBlank()) return fromSurface
        val direct = (obj["title"] as? JsonPrimitive)?.contentOrNull
        if (!direct.isNullOrBlank()) return direct
    }
    return null
}

private class A2UiWebBridge {
    private val main = Handler(Looper.getMainLooper())
    var onHeight: ((Int) -> Unit)? = null
    var onAction: ((String) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    @JavascriptInterface
    fun height(px: Int) {
        main.post { onHeight?.invoke(px) }
    }

    @JavascriptInterface
    fun onAction(payloadJson: String) {
        main.post { onAction?.invoke(payloadJson) }
    }

    @JavascriptInterface
    fun onError(message: String) {
        main.post { onError?.invoke(message) }
    }
}

private class A2UiWebPageView(context: Context) : WebView(context) {
    val bridge = A2UiWebBridge()
}

/**
 * Native card shell hosting the A2UI v1.0 WebUI surface (inline [KeptWebView] + fullscreen modal + raw JSON toggle).
 * Uses the embedded offline renderer only. Model output is passed as data, not executable code.
 */
@Composable
internal fun A2UiWebSurfaceCard(
    json: String,
    modifier: Modifier = Modifier
) {
    val isDark = isAppInDarkTheme()
    val actionHandler = LocalA2UiActionHandler.current
    val title = remember(json) { extractA2UiSurfaceTitle(json) } ?: stringResource(R.string.a2ui_web_title)

    var showRaw by remember(json) { mutableStateOf(false) }
    var isFullscreen by remember(json) { mutableStateOf(false) }
    var reloadKey by remember(json) { mutableIntStateOf(0) }
    var lastActionSummary by remember(json) { mutableStateOf<String?>(null) }
    var renderError by remember(json) { mutableStateOf<String?>(null) }

    val handleAction: (String) -> Unit = { payloadJson ->
        lastActionSummary = payloadJson
        actionHandler?.invoke(payloadJson)
    }

    val html = remember(json, isDark) { buildA2UiV1WebHtml(json = json, isDark = isDark) }

    A2UiAppCard(modifier) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Compact native header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                    .padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = AppColors.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                    ) {
                        Text(
                            text = "A2UI v1.0 · WebUI",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    DsIconButton(
                        icon = if (showRaw) DsRoundedIcons.Eye else DsRoundedIcons.Code,
                        label = stringResource(if (showRaw) R.string.a2ui_view_surface else R.string.a2ui_view_json),
                        onClick = { showRaw = !showRaw },
                        modifier = Modifier.size(30.dp),
                        iconSize = 16.dp
                    )
                    DsIconButton(
                        icon = DsRoundedIcons.Refresh,
                        label = stringResource(R.string.a2ui_web_rerender),
                        onClick = {
                            renderError = null
                            reloadKey++
                        },
                        modifier = Modifier.size(30.dp),
                        iconSize = 15.dp
                    )
                    DsIconButton(
                        icon = DsRoundedIcons.Fullscreen,
                        label = stringResource(R.string.a2ui_web_fullscreen),
                        onClick = { isFullscreen = true },
                        modifier = Modifier.size(30.dp),
                        iconSize = 17.dp
                    )
                }
            }

            if (showRaw) {
                Box(modifier = Modifier.padding(AntiGemDesign.spacing.md)) {
                    CodeBlock(code = json, language = "json", modifier = Modifier.fillMaxWidth())
                }
            } else {
                renderError?.let { err ->
                    Text(
                        text = stringResource(R.string.a2ui_web_error, err),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.md, vertical = 4.dp)
                    )
                }
                A2UiWebCanvas(
                    html = html,
                    reloadKey = reloadKey,
                    fill = false,
                    keep = true,
                    onAction = handleAction,
                    onError = { renderError = it }
                )
                lastActionSummary?.let { summary ->
                    Text(
                        text = if (actionHandler != null) stringResource(R.string.a2ui_web_sent) else stringResource(R.string.a2ui_web_recent, summary.take(90)),
                        style = MaterialTheme.typography.labelSmall,
                        color = AppColors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AntiGemDesign.spacing.md, vertical = 6.dp)
                    )
                }
            }
        }
    }

    if (isFullscreen) {
        Dialog(
            onDismissRequest = { isFullscreen = false },
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnBackPress = true,
                dismissOnClickOutside = false
            )
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = AppColors.background
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(AppColors.card)
                            .padding(horizontal = AntiGemDesign.spacing.md, vertical = AntiGemDesign.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = AppColors.onBackground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "A2UI v1.0",
                                style = MaterialTheme.typography.labelSmall,
                                color = AppColors.textSecondary
                            )
                        }
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = stringResource(R.string.a2ui_web_close_fullscreen),
                            onClick = { isFullscreen = false },
                            modifier = Modifier.size(34.dp)
                        )
                    }
                    A2UiWebCanvas(
                        html = html,
                        reloadKey = reloadKey,
                        fill = true,
                        keep = false,
                        onAction = handleAction,
                        onError = { renderError = it },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
private fun A2UiWebCanvas(
    html: String,
    reloadKey: Int,
    fill: Boolean,
    keep: Boolean,
    onAction: (String) -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val kept = keep && !fill
    val cache = LocalChatWebViewCache.current
    val slot = if (kept) keptWebViewSlot("a2ui_web") else null
    var heightDp by remember(slot) { mutableIntStateOf(slot?.let { cache?.height(it) } ?: 220) }
    val onHeight: (Int) -> Unit = { px ->
        heightDp = px.coerceIn(72, 900)
        if (slot != null) cache?.setHeight(slot, heightDp)
    }

    KeptWebView(
        part = "a2ui_web",
        keep = kept,
        factory = { ctx ->
            A2UiWebPageView(ctx).apply {
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                isVerticalScrollBarEnabled = fill
                isHorizontalScrollBarEnabled = false
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = false
                settings.blockNetworkLoads = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = RenderBundle.webViewClient(allowNetwork = false)
                addJavascriptInterface(this.bridge, "A2UiHost")
                if (!fill) {
                    setOnTouchListener { v, ev ->
                        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        false
                    }
                }
            }
        },
        update = { wv ->
            (wv as? A2UiWebPageView)?.bridge?.let {
                it.onHeight = onHeight
                it.onAction = onAction
                it.onError = onError
            }
            val key = "$reloadKey:${html.hashCode()}:${html.length}"
            if (wv.tag != key) {
                wv.tag = key
                wv.loadDataWithBaseURL(RenderBundle.BASE_URL, html, "text/html", "UTF-8", null)
            } else {
                wv.evaluateJavascript("try{window.__a2uiReportHeight&&window.__a2uiReportHeight();}catch(e){}", null)
            }
        },
        modifier = if (fill) modifier.fillMaxSize() else modifier.fillMaxWidth().height(heightDp.dp)
    )
}

/** Builds an offline page whose only executable script is shipped with the app. */
internal fun buildA2UiV1WebHtml(json: String, isDark: Boolean): String {
    val payloadBase64 = java.util.Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))

    val bg = if (isDark) "#18181B" else "#FFFFFF"
    val surface = if (isDark) "#232328" else "#F4F5F7"
    val surfaceHover = if (isDark) "#2C2C33" else "#ECEEF2"
    val text = if (isDark) "#F4F4F5" else "#111827"
    val muted = if (isDark) "#A1A1AA" else "#6B7280"
    val border = if (isDark) "#32323A" else "#E5E7EB"
    val primary = if (isDark) "#F4F4F5" else "#111827"
    val primaryText = if (isDark) "#111827" else "#FFFFFF"
    val success = if (isDark) "#34D399" else "#10B981"
    val info = if (isDark) "#60A5FA" else "#2563EB"
    val warning = if (isDark) "#FBBF24" else "#D97706"
    val error = if (isDark) "#F87171" else "#E11D48"
    val chartPalette = if (isDark) {
        "['#60A5FA','#34D399','#A78BFA','#FBBF24','#F87171','#2DD4BF']"
    } else {
        "['#2563EB','#10B981','#7C3AED','#D97706','#E11D48','#0D9488']"
    }

    return """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-agclio-a2ui'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'; connect-src 'none'; frame-src 'none'; object-src 'none'" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
<style>
  :root {
    --bg: $bg;
    --surface: $surface;
    --surface-hover: $surfaceHover;
    --text: $text;
    --muted: $muted;
    --border: $border;
    --primary: $primary;
    --primary-text: $primaryText;
    --success: $success;
    --info: $info;
    --warning: $warning;
    --error: $error;
  }
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  html, body {
    margin: 0;
    padding: 0;
    background: var(--bg);
    color: var(--text);
    font-family: -apple-system, BlinkMacSystemFont, "SF Pro Text", "Segoe UI", Roboto, sans-serif;
    font-size: 14px;
    line-height: 1.5;
    -webkit-font-smoothing: antialiased;
  }
  #a2ui-root { padding: 14px; display: flex; flex-direction: column; gap: 12px; }
  .a2-col { display: flex; flex-direction: column; gap: 10px; }
  .a2-row { display: flex; flex-direction: row; flex-wrap: wrap; gap: 8px; align-items: center; }
  .a2-card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: 14px;
    padding: 13px;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }
  .a2-h1 { font-size: 18px; font-weight: 650; letter-spacing: -0.01em; margin: 0; }
  .a2-h2 { font-size: 16px; font-weight: 650; letter-spacing: -0.01em; margin: 0; }
  .a2-h3 { font-size: 14px; font-weight: 600; margin: 0; }
  .a2-caption { font-size: 12px; color: var(--muted); margin: 0; }
  .a2-body { font-size: 14px; margin: 0; white-space: pre-wrap; }
  .a2-divider { height: 1px; background: var(--border); border: 0; margin: 4px 0; opacity: 0.7; }
  .a2-field { display: flex; flex-direction: column; gap: 6px; width: 100%; }
  .a2-label { font-size: 12px; font-weight: 600; color: var(--text); }
  .a2-input, .a2-select, .a2-textarea {
    width: 100%;
    padding: 10px 12px;
    border-radius: 11px;
    border: 1px solid var(--border);
    background: var(--surface);
    color: var(--text);
    font-size: 14px;
    font-family: inherit;
    outline: none;
    transition: border-color 0.15s ease, background 0.15s ease;
  }
  .a2-input:focus, .a2-select:focus, .a2-textarea:focus { border-color: var(--primary); background: var(--bg); }
  .a2-btn {
    border: 1px solid var(--border);
    border-radius: 999px;
    padding: 8px 16px;
    min-height: 36px;
    font-size: 13px;
    font-weight: 600;
    cursor: pointer;
    background: var(--surface);
    color: var(--text);
    transition: transform 0.12s ease, opacity 0.15s ease;
  }
  .a2-btn:active { transform: scale(0.97); opacity: 0.85; }
  .a2-btn.primary { background: var(--primary); color: var(--primary-text); border-color: transparent; }
  .a2-btn.danger { background: var(--error); color: #FFFFFF; border-color: transparent; }
  .a2-btn.ghost { background: transparent; border-color: transparent; color: var(--muted); }
  .a2-switch-row {
    display: flex; align-items: center; justify-content: space-between;
    gap: 12px; padding: 4px 0; cursor: pointer; user-select: none;
  }
  .a2-switch-text { display: flex; flex-direction: column; gap: 2px; flex: 1; }
  .a2-switch-title { font-size: 14px; font-weight: 500; color: var(--text); }
  .a2-switch-desc { font-size: 12px; color: var(--muted); }
  .a2-switch { position: relative; width: 44px; height: 26px; flex-shrink: 0; }
  .a2-switch input { opacity: 0; width: 0; height: 0; position: absolute; }
  .a2-switch-track {
    position: absolute; inset: 0; border-radius: 999px;
    background: var(--border); transition: background 0.18s ease;
  }
  .a2-switch-track::after {
    content: ""; position: absolute; width: 20px; height: 20px; left: 3px; top: 3px;
    border-radius: 50%; background: var(--bg); box-shadow: 0 1px 3px rgba(0,0,0,0.22);
    transition: transform 0.18s ease;
  }
  .a2-switch input:checked + .a2-switch-track { background: var(--primary); }
  .a2-switch input:checked + .a2-switch-track::after { transform: translateX(18px); background: var(--primary-text); }
  .a2-check { display: flex; align-items: center; gap: 10px; cursor: pointer; user-select: none; padding: 3px 0; }
  .a2-check input {
    appearance: none; -webkit-appearance: none; width: 19px; height: 19px;
    border-radius: 6px; border: 1.5px solid var(--border); background: transparent;
    display: grid; place-content: center; flex-shrink: 0;
    transition: background 0.15s ease, border-color 0.15s ease;
  }
  .a2-check input:checked { background: var(--primary); border-color: var(--primary); }
  .a2-check input:checked::after {
    content: ""; width: 5px; height: 9px; border: solid var(--primary-text);
    border-width: 0 2px 2px 0; transform: rotate(45deg) translate(-1px, -1px);
  }
  .a2-slider-wrap { display: flex; flex-direction: column; gap: 6px; width: 100%; }
  .a2-slider-head { display: flex; justify-content: space-between; align-items: center; font-size: 13px; }
  .a2-slider-val {
    font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; font-weight: 600;
    background: var(--surface); padding: 2px 8px; border-radius: 999px;
  }
  .a2-slider {
    -webkit-appearance: none; appearance: none; width: 100%; height: 5px;
    border-radius: 999px; background: var(--border); outline: none;
  }
  .a2-slider::-webkit-slider-thumb {
    -webkit-appearance: none; appearance: none; width: 18px; height: 18px;
    border-radius: 50%; background: var(--primary); cursor: pointer; box-shadow: 0 1px 4px rgba(0,0,0,0.22);
  }
  .a2-chips { display: flex; flex-wrap: wrap; gap: 7px; }
  .a2-chip {
    border: 1px solid var(--border); background: transparent; color: var(--muted);
    border-radius: 999px; padding: 6px 13px; font-size: 12px; font-weight: 500;
    cursor: pointer; transition: all 0.15s ease;
  }
  .a2-chip.selected { background: var(--primary); color: var(--primary-text); border-color: transparent; font-weight: 600; }
  .a2-tabs-bar { display: flex; gap: 4px; background: var(--surface); padding: 3px; border-radius: 999px; overflow-x: auto; }
  .a2-tab-btn {
    border: 0; background: transparent; color: var(--muted); padding: 6px 12px;
    border-radius: 999px; font-size: 12px; font-weight: 500; cursor: pointer; white-space: nowrap;
  }
  .a2-tab-btn.active { background: var(--primary); color: var(--primary-text); font-weight: 600; }
  .a2-img { max-width: 100%; border-radius: 12px; display: block; border: 1px solid var(--border); }
  .a2-metric-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(96px, 1fr)); gap: 8px; }
  .a2-metric { background: var(--surface); border-radius: 12px; padding: 10px 12px; }
  .a2-metric-val { font-size: 19px; font-weight: 700; margin-top: 2px; font-variant-numeric: tabular-nums; }
  .a2-callout { border-left: 3px solid var(--info); background: var(--surface); border-radius: 10px; padding: 10px 12px; }
  .a2-icon-row { display: inline-flex; align-items: center; gap: 6px; }
  .a2-chart-box { display: flex; flex-direction: column; gap: 8px; }
  .a2-chart-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
  .a2-chart-tip {
    font-size: 11px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
    background: var(--surface); border: 1px solid var(--border); border-radius: 999px;
    padding: 3px 9px; display: none; align-items: center; gap: 6px;
  }
  .a2-chart-legend { display: flex; flex-wrap: wrap; gap: 12px; font-size: 12px; color: var(--muted); }
  .a2-legend-item { display: inline-flex; align-items: center; gap: 5px; }
  .a2-dot { width: 8px; height: 8px; border-radius: 50%; display: inline-block; flex-shrink: 0; }
  .a2-pie-wrap { display: flex; align-items: center; gap: 16px; flex-wrap: wrap; }
  .a2-pie-legend { flex: 1; min-width: 130px; display: flex; flex-direction: column; gap: 6px; }
  .a2-pie-row {
    display: flex; align-items: center; justify-content: space-between; gap: 8px;
    font-size: 12px; padding: 4px 6px; border-radius: 8px; cursor: pointer;
  }
  .a2-pie-row.active { background: var(--surface); font-weight: 600; }
</style>
</head>
<body>
<div id="a2ui-root"></div>
<script nonce="agclio-a2ui">
(function() {
  const RAW = new TextDecoder().decode(Uint8Array.from(atob("$payloadBase64"), c => c.charCodeAt(0)));
  const PALETTE = $chartPalette;
  const rootEl = document.getElementById('a2ui-root');

  function reportHeight() {
    const h = Math.ceil(document.documentElement.scrollHeight || rootEl.scrollHeight || 160);
    try { if (window.A2UiHost && window.A2UiHost.height) window.A2UiHost.height(h); } catch (e) {}
  }
  window.__a2uiReportHeight = reportHeight;

  function emitAction(surfaceId, actionName, contextObj, dataModel) {
    const payload = {
      renderer_to_agent: {
        userAction: {
          surfaceId: surfaceId || 'default',
          name: actionName || 'submit',
          context: contextObj || {},
          dataModel: dataModel
        }
      }
    };
    try {
      if (window.A2UiHost && window.A2UiHost.onAction) {
        window.A2UiHost.onAction(JSON.stringify(payload));
      }
    } catch (e) {}
  }

  function reportError(msg) {
    try { if (window.A2UiHost && window.A2UiHost.onError) window.A2UiHost.onError(String(msg)); } catch (e) {}
  }

  function parseMessages(raw) {
    const t = raw.trim();
    try {
      const parsed = JSON.parse(t);
      return Array.isArray(parsed) ? parsed : [parsed];
    } catch (_) {
      const out = [];
      for (const line of t.split(/\r?\n/)) {
        const s = line.trim();
        if (s.startsWith('{') && s.endsWith('}')) {
          try { out.push(JSON.parse(s)); } catch (_) {}
        }
      }
      if (out.length) return out;
      throw new Error('JSON 语法解析失败');
    }
  }

  const blockedPathKeys = new Set(['__proto__', 'prototype', 'constructor']);
  function getByPath(model, pathStr) {
    if (!pathStr) return model;
    const clean = String(pathStr).replace(/^\/+/, '');
    if (!clean) return model;
    let cur = model;
    for (const seg of clean.split('/')) {
      if (blockedPathKeys.has(seg) || cur == null || typeof cur !== 'object' || !Object.hasOwn(cur, seg)) return undefined;
      cur = cur[seg];
    }
    return cur;
  }

  function setByPath(model, pathStr, val) {
    const clean = String(pathStr || '').replace(/^\/+/, '');
    if (!clean) {
      if (val && typeof val === 'object') {
        for (const [key, entry] of Object.entries(val)) if (!blockedPathKeys.has(key)) model[key] = entry;
      }
      return;
    }
    const segs = clean.split('/');
    if (segs.some(seg => blockedPathKeys.has(seg))) return;
    let cur = model;
    for (let i = 0; i < segs.length - 1; i++) {
      if (typeof cur[segs[i]] !== 'object' || cur[segs[i]] == null) cur[segs[i]] = {};
      cur = cur[segs[i]];
    }
    cur[segs[segs.length - 1]] = val;
  }

  function resolveValue(val, model) {
    if (val == null) return '';
    if (typeof val === 'string') {
      return val.replace(/\$\{([^}]+)\}/g, (_, p) => {
        const v = getByPath(model, p.trim());
        return v == null ? '' : String(v);
      });
    }
    if (typeof val === 'number' || typeof val === 'boolean') return val;
    if (typeof val === 'object') {
      if ('@path' in val) return getByPath(model, val['@path']);
      if ('path' in val) return getByPath(model, val['path']);
      if ('literalString' in val) return val.literalString;
      if ('literalNumber' in val) return val.literalNumber;
      if ('literalBoolean' in val) return val.literalBoolean;
    }
    return val;
  }

  function extractBindPath(val) {
    if (val && typeof val === 'object') {
      if (typeof val['@path'] === 'string') return val['@path'];
      if (typeof val['path'] === 'string') return val['path'];
    }
    return null;
  }

  function extractChildIds(comp) {
    if (typeof comp.child === 'string') return [comp.child];
    if (Array.isArray(comp.children)) return comp.children.filter(x => typeof x === 'string');
    if (comp.children && Array.isArray(comp.children.explicitList)) {
      return comp.children.explicitList.filter(x => typeof x === 'string');
    }
    return [];
  }

  function fmtNum(n) {
    if (!Number.isFinite(n)) return '–';
    return Math.abs(n - Math.round(n)) < 1e-6 ? String(Math.round(n)) : n.toFixed(1);
  }

  function svgEl(tag, attrs) {
    const el = document.createElementNS('http://www.w3.org/2000/svg', tag);
    if (attrs) for (const [k, v] of Object.entries(attrs)) el.setAttribute(k, String(v));
    return el;
  }

  const ICON_PATHS = {
    check: 'M5 12L10 17L19 7',
    success: 'M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM7.5 12L10.5 15L16.5 9',
    close: 'M6 6L18 18M18 6L6 18',
    error: 'M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM12 7V13M12 17H12.01',
    warning: 'M12 4L21 20H3ZM12 9V14M12 17H12.01',
    info: 'M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM12 11V16M12 7.5H12.01',
    search: 'M16 10A6.5 6.5 0 1 1 3 10A6.5 6.5 0 1 1 16 10ZM14.5 15L20.5 21',
    settings: 'M12 8.5A3.5 3.5 0 1 0 12 15.5A3.5 3.5 0 1 0 12 8.5ZM4 12H6M18 12H20M12 4V6M12 18V20',
    home: 'M3.5 11L12 3.5L20.5 11V19.5H15V14H9V19.5H3.5Z',
    user: 'M16 7.5A4 4 0 1 1 8 7.5A4 4 0 1 1 16 7.5ZM4 20V18Q4 13.5 12 13.5Q20 13.5 20 18V20',
    code: 'M8 7L3.5 12L8 17M16 7L20.5 12L16 17M13.8 4.5L10.2 19.5',
    terminal: 'M5 5H19V19H5ZM7.5 9L10.5 12L7.5 15M13 15H17',
    folder: 'M3.5 6H10L12 8.5H20.5V19H3.5Z',
    file: 'M6 3.5H14L19 8.5V20.5H6Z',
    link: 'M10 8L13 5A4 4 0 0 1 19 11L16 14M8 10L5 13A4 4 0 0 0 11 19L14 16M8.5 15.5L15.5 8.5',
    lock: 'M7.5 10V7A4.5 4.5 0 0 1 16.5 7V10M5.5 10H18.5V20H5.5Z',
    play: 'M7 5L19 12L7 19Z',
    refresh: 'M20 10A8 8 0 1 0 19 17M20 4V10H14',
    sparkle: 'M12 3L14 10L21 12L14 14L12 21L10 14L3 12L10 10Z'
  };

  function makeIconSvg(rawName, sizePx, color) {
    const k = String(rawName || '').toLowerCase().replace(/[_\-\s]/g, '');
    const d = ICON_PATHS[k]
      || (k.includes('check') || k.includes('done') ? ICON_PATHS.success
      : k.includes('warn') || k.includes('alert') ? ICON_PATHS.warning
      : k.includes('err') || k.includes('fail') ? ICON_PATHS.error
      : k.includes('user') || k.includes('account') || k.includes('person') ? ICON_PATHS.user
      : k.includes('info') || k.includes('help') ? ICON_PATHS.info
      : ICON_PATHS.sparkle);
    const svg = svgEl('svg', { width: sizePx, height: sizePx, viewBox: '0 0 24 24', fill: 'none', stroke: color || 'currentColor', 'stroke-width': '1.9', 'stroke-linecap': 'round', 'stroke-linejoin': 'round' });
    svg.appendChild(svgEl('path', { d }));
    return svg;
  }

  function runBuiltInA2UiV1() {
    let msgs;
    try {
      msgs = parseMessages(RAW);
    } catch (e) {
      reportError(e.message);
      rootEl.textContent = '无法解析 A2UI JSON';
      reportHeight();
      return;
    }

    let surfaceId = 'default';
    const byId = new Map();
    const dataModel = Object.create(null);
    let firstId = null;

    for (const rawMsg of msgs) {
      const msg = (rawMsg && typeof rawMsg.agent_to_renderer === 'object') ? rawMsg.agent_to_renderer : rawMsg;
      if (!msg || typeof msg !== 'object') continue;
      const surface = msg.createSurface;
      if (surface && surface.surfaceId) surfaceId = surface.surfaceId;
      if (surface && surface.dataModel && typeof surface.dataModel === 'object') setByPath(dataModel, '', surface.dataModel);
      if (msg.updateDataModel) {
        const upd = msg.updateDataModel;
        setByPath(dataModel, upd.path || '', upd.value);
      }
      if (msg.dataModel && typeof msg.dataModel === 'object') {
        setByPath(dataModel, '', msg.dataModel);
      }
      const list = (msg.updateComponents && Array.isArray(msg.updateComponents.components))
        ? msg.updateComponents.components
        : (Array.isArray(msg.components) ? msg.components : (surface && Array.isArray(surface.components) ? surface.components : []));
      for (const c of list) {
        if (c && c.id) {
          if (!firstId) firstId = c.id;
          byId.set(c.id, c);
        }
      }
    }

    const rootComp = byId.get('root') || (firstId ? byId.get(firstId) : null);
    if (!rootComp) {
      reportError('未找到 root 组件');
      rootEl.innerHTML = '<div class="a2-caption">未找到可渲染的 A2UI 组件树</div>';
      reportHeight();
      return;
    }

    const tabState = new Map();

    function syncTemplates() {
      rootEl.querySelectorAll('[data-a2-tpl]').forEach(node => {
        node.textContent = String(resolveValue(node.getAttribute('data-a2-tpl'), dataModel) ?? '');
      });
    }

    function renderSvgChart(comp) {
      const wrap = document.createElement('div');
      wrap.className = 'a2-chart-box';
      const chartType = String(comp.chartType || comp.chart_type || comp.kind || comp.variant || comp.component || comp.type || 'bar').toLowerCase();
      const title = resolveValue(comp.title, dataModel);
      const array = input => { const v = resolveValue(input, dataModel); return Array.isArray(v) ? v.slice(0, 64) : []; };
      const text = input => String(resolveValue(input, dataModel) ?? '');
      const number = input => {
        const v = resolveValue(input, dataModel);
        if ((typeof v !== 'number' && typeof v !== 'string') || v === '') return null;
        const n = Number(v);
        return Number.isFinite(n) ? n : null;
      };
      let labels = array(comp.categories ?? comp.labels ?? comp.x).map(text);
      const seriesSpec = array(comp.series).slice(0, 12);
      const itemRows = array(comp.items ?? comp.slices);
      const byCategory = array(comp.valuesByCategory ?? comp.values_by_category);
      const values = array(comp.values);
      let series = [];
      if (seriesSpec.length && typeof seriesSpec[0] === 'object' && seriesSpec[0] !== null) {
        series = seriesSpec.map(e => ({ name: text(e.name ?? e.label), values: array(e.values ?? e.data).map(number) }));
      } else if (byCategory.length || Array.isArray(values[0])) {
        const rows = (byCategory.length ? byCategory : values).map(array);
        const transpose = byCategory.length || (labels.length && seriesSpec.length && labels.length !== seriesSpec.length &&
          rows.length === labels.length && rows.every(r => r.length === seriesSpec.length));
        if (transpose) {
          const cnt = Math.min(12, Math.max(seriesSpec.length, ...rows.map(r => r.length)));
          series = Array.from({ length: cnt }, (_, i) => ({ name: text(seriesSpec[i]), values: rows.map(r => number(r[i])) }));
        } else {
          series = rows.slice(0, 12).map((r, i) => ({ name: text(seriesSpec[i]), values: r.map(number) }));
        }
      } else if (values.length) {
        series = [{ name: text(seriesSpec[0] ?? comp.seriesName), values: values.map(number) }];
      } else if (itemRows.length) {
        if (!labels.length) labels = itemRows.map(it => text(it?.label ?? it?.name));
        series = [{ name: '', values: itemRows.map(it => number(it?.value)) }];
      }
      if (!series.length) return null;
      if (!labels.length) labels = Array.from({ length: Math.max(...series.map(s => s.values.length)) }, (_, i) => '#' + (i + 1));

      const head = document.createElement('div');
      head.className = 'a2-chart-head';
      if (title) {
        const t = document.createElement('div');
        t.className = 'a2-h3';
        t.textContent = String(title);
        head.appendChild(t);
      }
      const tip = document.createElement('div');
      tip.className = 'a2-chart-tip';
      head.appendChild(tip);
      wrap.appendChild(head);

      const isPie = chartType.includes('pie') || chartType.includes('donut') || chartType.includes('doughnut');
      if (isPie) {
        const isDonut = chartType.includes('donut') || chartType.includes('doughnut');
        const vals = series[0].values;
        const slices = labels.map((l, i) => ({ label: l, value: vals[i] })).filter(s => s.value != null && s.value > 0);
        if (!slices.length) return null;
        const total = slices.reduce((a, b) => a + b.value, 0);
        const pieWrap = document.createElement('div');
        pieWrap.className = 'a2-pie-wrap';
        const svg = svgEl('svg', { width: 136, height: 136, viewBox: '0 0 136 136' });
        const cx = 68, cy = 68, r = isDonut ? 48 : 58;
        let angle = -Math.PI / 2;
        const arcEls = [];
        slices.forEach((s, idx) => {
          const frac = s.value / total;
          const sweep = frac * Math.PI * 2;
          const color = PALETTE[idx % PALETTE.length];
          if (isDonut) {
            const C = 2 * Math.PI * r;
            const circ = svgEl('circle', {
              cx, cy, r, fill: 'none', stroke: color, 'stroke-width': 20,
              'stroke-dasharray': Math.max(1, frac * C - 2) + ' ' + C,
              'stroke-dashoffset': -((angle + Math.PI / 2) / (Math.PI * 2)) * C,
              transform: 'rotate(-90 68 68)'
            });
            svg.appendChild(circ);
            arcEls.push(circ);
          } else {
            const x1 = cx + r * Math.cos(angle), y1 = cy + r * Math.sin(angle);
            const x2 = cx + r * Math.cos(angle + sweep), y2 = cy + r * Math.sin(angle + sweep);
            const large = sweep > Math.PI ? 1 : 0;
            const path = svgEl('path', { d: 'M' + cx + ' ' + cy + ' L' + x1 + ' ' + y1 + ' A' + r + ' ' + r + ' 0 ' + large + ' 1 ' + x2 + ' ' + y2 + ' Z', fill: color });
            svg.appendChild(path);
            arcEls.push(path);
          }
          angle += sweep;
        });
        let centerVal, centerLbl;
        if (isDonut) {
          centerVal = svgEl('text', { x: cx, y: cy + 2, 'text-anchor': 'middle', fill: 'var(--text)', 'font-size': '15', 'font-weight': '700' });
          centerVal.textContent = fmtNum(total);
          centerLbl = svgEl('text', { x: cx, y: cy + 16, 'text-anchor': 'middle', fill: 'var(--muted)', 'font-size': '10' });
          centerLbl.textContent = '总计';
          svg.appendChild(centerVal);
          svg.appendChild(centerLbl);
        }
        pieWrap.appendChild(svg);
        const leg = document.createElement('div');
        leg.className = 'a2-pie-legend';
        let activeIdx = -1;
        const rowEls = [];
        slices.forEach((s, idx) => {
          const pct = Math.round((s.value / total) * 100);
          const row = document.createElement('div');
          row.className = 'a2-pie-row';
          row.innerHTML = '<span class="a2-legend-item"><span class="a2-dot" style="background:' + PALETTE[idx % PALETTE.length] + '"></span>' + s.label.replace(/</g,'&lt;') + '</span><span>' + fmtNum(s.value) + ' (' + pct + '%)</span>';
          row.onclick = () => {
            activeIdx = activeIdx === idx ? -1 : idx;
            rowEls.forEach((el, j) => el.classList.toggle('active', j === activeIdx));
            arcEls.forEach((el, j) => el.setAttribute('opacity', activeIdx === -1 || activeIdx === j ? '1' : '0.35'));
            if (isDonut) {
              centerVal.textContent = activeIdx === -1 ? fmtNum(total) : (Math.round((slices[activeIdx].value / total) * 100) + '%');
              centerLbl.textContent = activeIdx === -1 ? '总计' : slices[activeIdx].label.slice(0, 8);
            }
          };
          rowEls.push(row);
          leg.appendChild(row);
        });
        pieWrap.appendChild(leg);
        wrap.appendChild(pieWrap);
        return wrap;
      }

      if (series.some(s => s.name)) {
        const legend = document.createElement('div');
        legend.className = 'a2-chart-legend';
        series.forEach((s, i) => {
          if (!s.name) return;
          const item = document.createElement('span');
          item.className = 'a2-legend-item';
          const dot = document.createElement('span');
          dot.className = 'a2-dot';
          dot.style.background = PALETTE[i % PALETTE.length];
          const lbl = document.createElement('span');
          lbl.textContent = s.name;
          item.appendChild(dot);
          item.appendChild(lbl);
          legend.appendChild(item);
        });
        wrap.appendChild(legend);
      }

      const W = 340, H = 180, padL = 34, padR = 10, padT = 12, padB = 26;
      const plotW = W - padL - padR, plotH = H - padT - padB;
      const rawMax = Math.max(1, ...series.flatMap(s => s.values.map(v => v == null ? 0 : Math.abs(v))));
      const niceMax = rawMax <= 4 ? Math.ceil(rawMax) : Math.ceil(rawMax * 1.15);
      const svg = svgEl('svg', { viewBox: '0 0 ' + W + ' ' + H, width: '100%', style: 'display:block;overflow:visible;' });
      const defs = svgEl('defs');
      series.forEach((_, i) => {
        const g = svgEl('linearGradient', { id: 'a2g_' + i + '_' + Math.random().toString(36).slice(2, 6), x1: '0', y1: '0', x2: '0', y2: '1' });
        g.appendChild(svgEl('stop', { offset: '0%', 'stop-color': PALETTE[i % PALETTE.length], 'stop-opacity': chartType.includes('area') ? '0.32' : '0.14' }));
        g.appendChild(svgEl('stop', { offset: '100%', 'stop-color': PALETTE[i % PALETTE.length], 'stop-opacity': '0' }));
        defs.appendChild(g);
      });
      svg.appendChild(defs);

      for (let s = 0; s <= 4; s++) {
        const y = padT + plotH * (s / 4);
        svg.appendChild(svgEl('line', {
          x1: padL, y1: y, x2: W - padR, y2: y,
          stroke: 'var(--border)', 'stroke-width': s === 4 ? 1 : 0.75,
          'stroke-dasharray': s === 4 ? '' : '4 4', opacity: s === 4 ? '0.9' : '0.55'
        }));
        const t = svgEl('text', { x: padL - 6, y: y + 3, 'text-anchor': 'end', fill: 'var(--muted)', 'font-size': '10' });
        t.textContent = fmtNum(niceMax * (1 - s / 4));
        svg.appendChild(t);
      }

      const nCat = labels.length;
      const groupW = plotW / Math.max(1, nCat);
      const isLine = chartType.includes('line') || chartType.includes('area');

      function showTip(idx) {
        tip.style.display = 'inline-flex';
        tip.innerHTML = '';
        const cat = document.createElement('strong');
        cat.textContent = labels[idx];
        tip.appendChild(cat);
        series.forEach((s, si) => {
          const v = s.values[idx];
          if (v == null) return;
          const sp = document.createElement('span');
          sp.className = 'a2-legend-item';
          sp.innerHTML = '<span class="a2-dot" style="background:' + PALETTE[si % PALETTE.length] + '"></span>' + fmtNum(v);
          tip.appendChild(sp);
        });
      }

      if (isLine) {
        series.forEach((s, si) => {
          const col = PALETTE[si % PALETTE.length];
          const pts = [];
          for (let c = 0; c < nCat; c++) {
            const v = s.values[c];
            if (v == null) continue;
            pts.push({ c, x: padL + c * groupW + groupW / 2, y: padT + plotH * (1 - Math.max(0, Math.min(1, v / niceMax))) });
          }
          if (!pts.length) return;
          let d = 'M' + pts[0].x + ' ' + pts[0].y;
          for (let i = 1; i < pts.length; i++) {
            const mx = (pts[i - 1].x + pts[i].x) / 2;
            d += ' C' + mx + ' ' + pts[i - 1].y + ', ' + mx + ' ' + pts[i].y + ', ' + pts[i].x + ' ' + pts[i].y;
          }
          if (pts.length >= 2) {
            const areaD = d + ' L' + pts[pts.length - 1].x + ' ' + (padT + plotH) + ' L' + pts[0].x + ' ' + (padT + plotH) + ' Z';
            svg.appendChild(svgEl('path', { d: areaD, fill: 'url(#' + defs.children[si].id + ')' }));
            svg.appendChild(svgEl('path', { d, fill: 'none', stroke: col, 'stroke-width': 2.4, 'stroke-linecap': 'round' }));
          }
          pts.forEach(pt => {
            svg.appendChild(svgEl('circle', { cx: pt.x, cy: pt.y, r: 4, fill: 'var(--bg)' }));
            svg.appendChild(svgEl('circle', { cx: pt.x, cy: pt.y, r: 2.5, fill: col }));
          });
        });
      } else {
        const nSer = series.length;
        const inner = groupW * 0.18;
        const gap = nSer > 1 ? 3 : 0;
        const barW = Math.max(6, Math.min(32, (groupW - inner * 2 - gap * (nSer - 1)) / nSer));
        const totalW = barW * nSer + gap * (nSer - 1);
        for (let c = 0; c < nCat; c++) {
          const x0 = padL + c * groupW + (groupW - totalW) / 2;
          for (let si = 0; si < nSer; si++) {
            const v = series[si].values[c];
            if (v == null || v <= 0) continue;
            const bh = Math.max(3, plotH * Math.min(1, v / niceMax));
            const x = x0 + si * (barW + gap);
            const y = padT + plotH - bh;
            svg.appendChild(svgEl('rect', { x, y, width: barW, height: bh, rx: 4, fill: PALETTE[si % PALETTE.length] }));
          }
        }
      }

      for (let c = 0; c < nCat; c++) {
        const hit = svgEl('rect', { x: padL + c * groupW, y: padT, width: groupW, height: plotH, fill: 'transparent', style: 'cursor:pointer;' });
        hit.addEventListener('click', () => showTip(c));
        hit.addEventListener('mouseenter', () => showTip(c));
        svg.appendChild(hit);
        const xl = svgEl('text', { x: padL + c * groupW + groupW / 2, y: H - 6, 'text-anchor': 'middle', fill: 'var(--muted)', 'font-size': '10' });
        xl.textContent = labels[c].length > 8 ? labels[c].slice(0, 7) + '…' : labels[c];
        svg.appendChild(xl);
      }
      wrap.appendChild(svg);
      return wrap;
    }

    function renderNode(comp, visited) {
      if (!comp) return null;
      if (comp.id) {
        if (visited.has(comp.id)) return null;
        visited.add(comp.id);
      }
      const kind = String(comp.component || comp.type || '').toLowerCase();

      if (kind === 'column' || kind === 'section' || kind === 'surface' || kind === 'container' || kind === 'form' || kind === 'list') {
        const el = document.createElement('div');
        el.className = 'a2-col';
        for (const cid of extractChildIds(comp)) {
          const child = renderNode(byId.get(cid), new Set(visited));
          if (child) el.appendChild(child);
        }
        return el;
      }

      if (kind === 'row') {
        const el = document.createElement('div');
        el.className = 'a2-row';
        for (const cid of extractChildIds(comp)) {
          const child = renderNode(byId.get(cid), new Set(visited));
          if (child) el.appendChild(child);
        }
        return el;
      }

      if (kind === 'card') {
        const el = document.createElement('div');
        el.className = 'a2-card';
        if (comp.title) {
          const t = document.createElement('div');
          t.className = 'a2-h3';
          t.textContent = String(resolveValue(comp.title, dataModel) ?? '');
          el.appendChild(t);
        }
        for (const cid of extractChildIds(comp)) {
          const child = renderNode(byId.get(cid), new Set(visited));
          if (child) el.appendChild(child);
        }
        return el;
      }

      if (kind === 'text') {
        const el = document.createElement('div');
        const variant = String(comp.variant || comp.usageHint || comp.style || 'body').toLowerCase();
        el.className = variant === 'h1' ? 'a2-h1' : variant === 'h2' ? 'a2-h2' : variant === 'h3' ? 'a2-h3' : variant === 'caption' ? 'a2-caption' : 'a2-body';
        const rawText = comp.text ?? comp.value;
        if (typeof rawText === 'string' && rawText.includes('${'$'}{')) el.setAttribute('data-a2-tpl', rawText);
        el.textContent = String(resolveValue(rawText, dataModel) ?? '');
        return el;
      }

      if (kind === 'icon') {
        const wrap = document.createElement('span');
        wrap.className = 'a2-icon-row';
        const name = resolveValue(comp.name ?? comp.icon ?? comp.symbol, dataModel);
        const sz = Math.max(14, Math.min(32, Number(resolveValue(comp.size, dataModel) || 18)));
        const tone = String(comp.tone || comp.color || '').toLowerCase();
        const col = tone === 'success' ? 'var(--success)' : tone === 'error' || tone === 'danger' ? 'var(--error)' : tone === 'warning' ? 'var(--warning)' : tone === 'info' ? 'var(--info)' : 'var(--muted)';
        wrap.appendChild(makeIconSvg(name, sz, col));
        const lbl = resolveValue(comp.label ?? comp.text, dataModel);
        if (lbl) {
          const s = document.createElement('span');
          s.textContent = String(lbl);
          wrap.appendChild(s);
        }
        return wrap;
      }

      if (kind === 'divider' || kind === 'separator') {
        const hr = document.createElement('hr');
        hr.className = 'a2-divider';
        return hr;
      }

      if (kind === 'button') {
        const btn = document.createElement('button');
        const v = String(comp.variant || '').toLowerCase();
        const isPrimary = comp.primary === true || v === 'primary' || v === 'solid';
        btn.className = v === 'danger' || v === 'destructive' ? 'a2-btn danger' : (v === 'ghost' || v === 'text' ? 'a2-btn ghost' : (isPrimary ? 'a2-btn primary' : 'a2-btn'));
        if (comp.child && byId.has(comp.child)) {
          const inner = renderNode(byId.get(comp.child), new Set(visited));
          if (inner) btn.appendChild(inner);
        } else {
          btn.textContent = String(resolveValue(comp.label ?? comp.text ?? '确定', dataModel) ?? '确定');
        }
        btn.onclick = () => {
          const act = comp.action || {};
          const name = typeof act === 'string' ? act : (act.name || act.event || comp.id || 'click');
          const ctx = {};
          if (Array.isArray(act.context)) {
            for (const item of act.context) {
              if (item && item.key) ctx[item.key] = resolveValue(item.value, dataModel);
            }
          } else if (act.context && typeof act.context === 'object') {
            for (const [k, val] of Object.entries(act.context)) ctx[k] = resolveValue(val, dataModel);
          }
          emitAction(surfaceId, name, ctx, dataModel);
        };
        return btn;
      }

      if (kind === 'textfield' || kind === 'text_field' || kind === 'input' || kind === 'datetimeinput' || kind === 'date_time_input') {
        const wrap = document.createElement('div');
        wrap.className = 'a2-field';
        const labelText = resolveValue(comp.label, dataModel);
        if (labelText) {
          const lbl = document.createElement('label');
          lbl.className = 'a2-label';
          lbl.textContent = String(labelText);
          wrap.appendChild(lbl);
        }
        const bindPath = extractBindPath(comp.text ?? comp.value);
        const curVal = resolveValue(comp.text ?? comp.value, dataModel);
        const inputType = String(comp.textFieldType || comp.inputType || (kind.includes('date') ? 'date' : 'text')).toLowerCase();
        const input = (inputType === 'longtext' || inputType === 'multiline')
          ? document.createElement('textarea')
          : document.createElement('input');
        input.className = input.tagName === 'TEXTAREA' ? 'a2-textarea' : 'a2-input';
        if (input.tagName === 'INPUT') {
          input.type = inputType === 'number' ? 'number' : inputType === 'date' ? 'date' : inputType === 'obscured' ? 'password' : 'text';
        } else {
          input.rows = 3;
        }
        input.value = curVal == null ? '' : String(curVal);
        if (comp.placeholder) input.placeholder = String(resolveValue(comp.placeholder, dataModel) ?? '');
        input.oninput = () => { if (bindPath) { setByPath(dataModel, bindPath, input.value); syncTemplates(); } };
        wrap.appendChild(input);
        return wrap;
      }

      if (kind === 'switch' || kind === 'toggle') {
        const row = document.createElement('label');
        row.className = 'a2-switch-row';
        const textWrap = document.createElement('span');
        textWrap.className = 'a2-switch-text';
        const titleEl = document.createElement('span');
        titleEl.className = 'a2-switch-title';
        titleEl.textContent = String(resolveValue(comp.label ?? comp.text, dataModel) ?? '');
        textWrap.appendChild(titleEl);
        const desc = resolveValue(comp.description ?? comp.subtitle, dataModel);
        if (desc) {
          const descEl = document.createElement('span');
          descEl.className = 'a2-switch-desc';
          descEl.textContent = String(desc);
          textWrap.appendChild(descEl);
        }
        const sw = document.createElement('span');
        sw.className = 'a2-switch';
        const cb = document.createElement('input');
        cb.type = 'checkbox';
        const bindPath = extractBindPath(comp.value ?? comp.checked);
        cb.checked = Boolean(resolveValue(comp.value ?? comp.checked, dataModel));
        cb.onchange = () => { if (bindPath) { setByPath(dataModel, bindPath, cb.checked); syncTemplates(); } };
        const track = document.createElement('span');
        track.className = 'a2-switch-track';
        sw.appendChild(cb);
        sw.appendChild(track);
        row.appendChild(textWrap);
        row.appendChild(sw);
        return row;
      }

      if (kind === 'checkbox' || kind === 'check_box') {
        const lbl = document.createElement('label');
        lbl.className = 'a2-check';
        const cb = document.createElement('input');
        cb.type = 'checkbox';
        const bindPath = extractBindPath(comp.value ?? comp.checked);
        cb.checked = Boolean(resolveValue(comp.value ?? comp.checked, dataModel));
        cb.onchange = () => { if (bindPath) { setByPath(dataModel, bindPath, cb.checked); syncTemplates(); } };
        const span = document.createElement('span');
        span.textContent = String(resolveValue(comp.label ?? comp.text, dataModel) ?? '');
        lbl.appendChild(cb);
        lbl.appendChild(span);
        return lbl;
      }

      if (kind === 'slider') {
        const wrap = document.createElement('div');
        wrap.className = 'a2-slider-wrap';
        const bindPath = extractBindPath(comp.value);
        const val = Number(resolveValue(comp.value, dataModel) ?? comp.min ?? 0);
        const head = document.createElement('div');
        head.className = 'a2-slider-head';
        const lbl = document.createElement('span');
        lbl.className = 'a2-label';
        lbl.textContent = String(resolveValue(comp.label, dataModel) ?? '');
        const num = document.createElement('span');
        num.className = 'a2-slider-val';
        num.textContent = fmtNum(val);
        head.appendChild(lbl);
        head.appendChild(num);
        const range = document.createElement('input');
        range.type = 'range';
        range.className = 'a2-slider';
        range.min = String(comp.min ?? 0);
        range.max = String(comp.max ?? 100);
        if (comp.step != null) range.step = String(comp.step);
        range.value = String(val);
        range.oninput = () => {
          const n = Number(range.value);
          num.textContent = fmtNum(n);
          if (bindPath) { setByPath(dataModel, bindPath, n); syncTemplates(); }
        };
        wrap.appendChild(head);
        wrap.appendChild(range);
        return wrap;
      }

      if (kind === 'choicepicker' || kind === 'choice_picker' || kind === 'multiplechoice' || kind === 'multiple_choice' || kind === 'select') {
        const wrap = document.createElement('div');
        wrap.className = 'a2-field';
        if (comp.label) {
          const lbl = document.createElement('div');
          lbl.className = 'a2-label';
          lbl.textContent = String(resolveValue(comp.label, dataModel) ?? '');
          wrap.appendChild(lbl);
        }
        const bindPath = extractBindPath(comp.selections ?? comp.value);
        const multi = kind.includes('multiple') || comp.maxAllowedSelections !== 1;
        const options = Array.isArray(comp.options) ? comp.options : [];
        const chips = document.createElement('div');
        chips.className = 'a2-chips';
        const current = resolveValue(comp.selections ?? comp.value, dataModel);
        const selectedSet = new Set(Array.isArray(current) ? current.map(String) : (current ? [String(current)] : []));
        for (const opt of options) {
          const optVal = String(opt.value ?? opt.id ?? resolveValue(opt.label, dataModel));
          const optLabel = String(resolveValue(opt.label ?? opt.title ?? optVal, dataModel));
          const chip = document.createElement('button');
          chip.type = 'button';
          chip.className = selectedSet.has(optVal) ? 'a2-chip selected' : 'a2-chip';
          chip.textContent = optLabel;
          chip.onclick = () => {
            if (multi) {
              if (selectedSet.has(optVal)) selectedSet.delete(optVal); else selectedSet.add(optVal);
            } else {
              selectedSet.clear();
              selectedSet.add(optVal);
            }
            if (bindPath) setByPath(dataModel, bindPath, multi ? Array.from(selectedSet) : Array.from(selectedSet)[0]);
            renderAll();
          };
          chips.appendChild(chip);
        }
        wrap.appendChild(chips);
        return wrap;
      }

      if (kind === 'tabs') {
        const wrap = document.createElement('div');
        wrap.className = 'a2-col';
        const items = Array.isArray(comp.tabItems) ? comp.tabItems : (Array.isArray(comp.tabs) ? comp.tabs : []);
        const key = comp.id || 'tabs';
        const activeIdx = tabState.get(key) || 0;
        const bar = document.createElement('div');
        bar.className = 'a2-tabs-bar';
        items.forEach((tab, idx) => {
          const b = document.createElement('button');
          b.type = 'button';
          b.className = idx === activeIdx ? 'a2-tab-btn active' : 'a2-tab-btn';
          b.textContent = String(resolveValue(tab.title ?? tab.label, dataModel) ?? ('Tab ' + (idx + 1)));
          b.onclick = () => { tabState.set(key, idx); renderAll(); };
          bar.appendChild(b);
        });
        wrap.appendChild(bar);
        const curTab = items[activeIdx];
        if (curTab && curTab.child && byId.has(curTab.child)) {
          const content = renderNode(byId.get(curTab.child), new Set(visited));
          if (content) wrap.appendChild(content);
        }
        return wrap;
      }

      if (kind === 'bar_chart' || kind === 'barchart' || kind === 'chart' ||
          kind === 'line_chart' || kind === 'linechart' || kind === 'area_chart' || kind === 'areachart' ||
          kind === 'pie_chart' || kind === 'piechart' || kind === 'donut_chart' || kind === 'donutchart') {
        return renderSvgChart(comp);
      }

      if (kind === 'image') {
        const img = document.createElement('img');
        img.className = 'a2-img';
        const src = String(resolveValue(comp.url ?? comp.src, dataModel) ?? '');
        if (!/^data:image\/(?:png|jpeg|gif|webp);base64,[A-Za-z0-9+/=]+$/i.test(src)) return null;
        img.src = src;
        img.alt = String(resolveValue(comp.alt ?? comp.description, dataModel) ?? '');
        img.onload = reportHeight;
        return img;
      }

      if (kind === 'metric' || kind === 'kpi') {
        const box = document.createElement('div');
        box.className = 'a2-metric';
        const l = document.createElement('div');
        l.className = 'a2-caption';
        l.textContent = String(resolveValue(comp.label ?? comp.title, dataModel) ?? '');
        const v = document.createElement('div');
        v.className = 'a2-metric-val';
        v.textContent = String(resolveValue(comp.value, dataModel) ?? '');
        box.appendChild(l);
        box.appendChild(v);
        return box;
      }

      if (kind === 'callout' || kind === 'alert') {
        const box = document.createElement('div');
        box.className = 'a2-callout';
        box.textContent = String(resolveValue(comp.text ?? comp.message, dataModel) ?? '');
        return box;
      }

      return null;
    }

    function renderAll() {
      rootEl.innerHTML = '';
      const tree = renderNode(rootComp, new Set());
      if (tree) rootEl.appendChild(tree);
      requestAnimationFrame(reportHeight);
    }

    renderAll();
    if (window.ResizeObserver) {
      new ResizeObserver(reportHeight).observe(rootEl);
    }
  }

  runBuiltInA2UiV1();
})();
</script>
</body>
</html>
""".trimIndent()
}
