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
import androidx.compose.foundation.BorderStroke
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

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = AntiGemDesign.spacing.xs),
        shape = RoundedCornerShape(AntiGemDesign.radii.lg),
        color = AppColors.card,
        border = BorderStroke(AntiGemDesign.borders.thin, AppColors.border)
    ) {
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

    val bg = if (isDark) "#1C1C1E" else "#FFFFFF"
    val surface = if (isDark) "#262629" else "#F6F7F9"
    val text = if (isDark) "#F2F2F7" else "#18181B"
    val muted = if (isDark) "#A1A1AA" else "#64748B"
    val border = if (isDark) "#3A3A3F" else "#E2E8F0"
    val primary = if (isDark) "#E07A5F" else "#D97757"
    val primaryText = "#FFFFFF"
    val success = if (isDark) "#34D399" else "#16A34A"
    val info = if (isDark) "#60A5FA" else "#2563EB"
    val warning = if (isDark) "#FBBF24" else "#D97706"
    val error = if (isDark) "#F87171" else "#DC2626"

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
  * { box-sizing: border-box; }
  html, body {
    margin: 0;
    padding: 0;
    background: var(--bg);
    color: var(--text);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    font-size: 14px;
    line-height: 1.45;
  }
  #a2ui-root { padding: 14px; display: flex; flex-direction: column; gap: 12px; }
  .a2-col { display: flex; flex-direction: column; gap: 10px; }
  .a2-row { display: flex; flex-direction: row; flex-wrap: wrap; gap: 8px; align-items: center; }
  .a2-card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: 12px;
    padding: 12px;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }
  .a2-h1 { font-size: 19px; font-weight: 700; margin: 0; }
  .a2-h2 { font-size: 16px; font-weight: 700; margin: 0; }
  .a2-h3 { font-size: 15px; font-weight: 600; margin: 0; }
  .a2-caption { font-size: 12px; color: var(--muted); margin: 0; }
  .a2-body { font-size: 14px; margin: 0; white-space: pre-wrap; }
  .a2-divider { height: 1px; background: var(--border); border: 0; margin: 4px 0; }
  .a2-field { display: flex; flex-direction: column; gap: 4px; width: 100%; }
  .a2-label { font-size: 12px; font-weight: 600; color: var(--muted); }
  .a2-input, .a2-select, .a2-textarea {
    width: 100%;
    padding: 9px 11px;
    border-radius: 9px;
    border: 1px solid var(--border);
    background: var(--bg);
    color: var(--text);
    font-size: 14px;
    font-family: inherit;
    outline: none;
  }
  .a2-input:focus, .a2-select:focus, .a2-textarea:focus { border-color: var(--primary); }
  .a2-btn {
    border: 1px solid var(--border);
    border-radius: 9px;
    padding: 9px 14px;
    font-size: 13px;
    font-weight: 600;
    cursor: pointer;
    background: var(--surface);
    color: var(--text);
    transition: opacity 0.15s ease;
  }
  .a2-btn:active { opacity: 0.72; }
  .a2-btn.primary {
    background: var(--primary);
    color: var(--primary-text);
    border-color: transparent;
  }
  .a2-check {
    display: flex;
    align-items: center;
    gap: 8px;
    cursor: pointer;
    user-select: none;
  }
  .a2-check input { width: 16px; height: 16px; accent-color: var(--primary); }
  .a2-slider-wrap { display: flex; flex-direction: column; gap: 4px; width: 100%; }
  .a2-slider-head { display: flex; justify-content: space-between; font-size: 12px; color: var(--muted); }
  .a2-slider { width: 100%; accent-color: var(--primary); }
  .a2-chips { display: flex; flex-wrap: wrap; gap: 6px; }
  .a2-chip {
    border: 1px solid var(--border);
    background: var(--bg);
    color: var(--text);
    border-radius: 999px;
    padding: 5px 11px;
    font-size: 12px;
    cursor: pointer;
  }
  .a2-chip.selected {
    background: var(--primary);
    color: var(--primary-text);
    border-color: transparent;
  }
  .a2-tabs-bar { display: flex; gap: 4px; border-bottom: 1px solid var(--border); padding-bottom: 6px; overflow-x: auto; }
  .a2-tab-btn {
    border: 0;
    background: transparent;
    color: var(--muted);
    padding: 6px 10px;
    border-radius: 8px;
    font-size: 13px;
    font-weight: 600;
    cursor: pointer;
  }
  .a2-tab-btn.active { background: var(--surface); color: var(--text); }
  .a2-img { max-width: 100%; border-radius: 10px; display: block; border: 1px solid var(--border); }
  .a2-metric-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(96px, 1fr)); gap: 8px; }
  .a2-metric { background: var(--bg); border: 1px solid var(--border); border-radius: 10px; padding: 10px; }
  .a2-metric-val { font-size: 18px; font-weight: 700; }
  .a2-callout {
    border-left: 3px solid var(--info);
    background: var(--surface);
    border-radius: 8px;
    padding: 10px 12px;
  }
</style>
</head>
<body>
<div id="a2ui-root"></div>
<script nonce="agclio-a2ui">
(function() {
  const RAW = new TextDecoder().decode(Uint8Array.from(atob("$payloadBase64"), c => c.charCodeAt(0)));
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
        el.textContent = String(resolveValue(comp.text ?? comp.value, dataModel) ?? '');
        return el;
      }

      if (kind === 'divider' || kind === 'separator') {
        const hr = document.createElement('hr');
        hr.className = 'a2-divider';
        return hr;
      }

      if (kind === 'button') {
        const btn = document.createElement('button');
        const isPrimary = comp.primary === true || String(comp.variant || '').toLowerCase() === 'primary';
        btn.className = isPrimary ? 'a2-btn primary' : 'a2-btn';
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
            for (const [k, v] of Object.entries(act.context)) ctx[k] = resolveValue(v, dataModel);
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
        input.oninput = () => { if (bindPath) setByPath(dataModel, bindPath, input.value); };
        wrap.appendChild(input);
        return wrap;
      }

      if (kind === 'checkbox' || kind === 'check_box' || kind === 'switch' || kind === 'toggle') {
        const lbl = document.createElement('label');
        lbl.className = 'a2-check';
        const cb = document.createElement('input');
        cb.type = 'checkbox';
        const bindPath = extractBindPath(comp.value ?? comp.checked);
        cb.checked = Boolean(resolveValue(comp.value ?? comp.checked, dataModel));
        cb.onchange = () => { if (bindPath) setByPath(dataModel, bindPath, cb.checked); };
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
        lbl.textContent = String(resolveValue(comp.label, dataModel) ?? '');
        const num = document.createElement('span');
        num.textContent = String(val);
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
          num.textContent = String(n);
          if (bindPath) setByPath(dataModel, bindPath, n);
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

      if (kind === 'bar_chart' || kind === 'barchart' || kind === 'chart') {
        const group = document.createElement('div');
        group.className = 'a2-col';
        const title = resolveValue(comp.title, dataModel);
        if (title) {
          const heading = document.createElement('strong');
          heading.textContent = String(title);
          group.appendChild(heading);
        }
        const array = input => {
          const value = resolveValue(input, dataModel);
          return Array.isArray(value) ? value.slice(0, 64) : [];
        };
        const text = input => String(resolveValue(input, dataModel) ?? '');
        const number = input => {
          const value = resolveValue(input, dataModel);
          if ((typeof value !== 'number' && typeof value !== 'string') || value === '') return null;
          const numeric = Number(value);
          return Number.isFinite(numeric) ? numeric : null;
        };
        let labels = array(comp.categories ?? comp.labels ?? comp.x).map(text);
        const seriesSpec = array(comp.series).slice(0, 12);
        const itemRows = array(comp.items);
        const byCategory = array(comp.valuesByCategory ?? comp.values_by_category);
        const values = array(comp.values);
        let series = [];
        if (seriesSpec.length && typeof seriesSpec[0] === 'object' && seriesSpec[0] !== null) {
          series = seriesSpec.map(entry => ({name:text(entry.name ?? entry.label), values:array(entry.values ?? entry.data).map(number)}));
        } else if (byCategory.length || Array.isArray(values[0])) {
          const rows = (byCategory.length ? byCategory : values).map(array);
          const transpose = byCategory.length || (labels.length && seriesSpec.length && labels.length !== seriesSpec.length &&
            rows.length === labels.length && rows.every(row => row.length === seriesSpec.length));
          if (transpose) {
            const count = Math.min(12, Math.max(seriesSpec.length, ...rows.map(row => row.length)));
            series = Array.from({length:count}, (_, i) => ({name:text(seriesSpec[i]), values:rows.map(row => number(row[i]))}));
          } else {
            series = rows.slice(0, 12).map((row,i) => ({name:text(seriesSpec[i]), values:row.map(number)}));
          }
        } else if (values.length) {
          series = [{name:text(seriesSpec[0] ?? comp.seriesName), values:values.map(number)}];
        } else if (itemRows.length) {
          if (!labels.length) labels = itemRows.map(item => text(item?.label ?? item?.name));
          series = [{name:'', values:itemRows.map(item => number(item?.value))}];
        }
        if (!series.length) return null;
        if (!labels.length) labels = Array.from({length:Math.max(...series.map(item => item.values.length))}, (_,i) => '#' + (i+1));
        const maximum = Math.max(1, ...series.flatMap(item => item.values.map(v => Math.abs(v ?? 0))));
        labels.forEach((label, index) => {
          const caption = document.createElement('strong');
          caption.textContent = label;
          group.appendChild(caption);
          series.forEach((item, i) => {
            const value = item.values[index];
            if (value == null) return;
            const row = document.createElement('div');
            row.className = 'a2-col';
            const valueLabel = document.createElement('span');
            valueLabel.textContent = item.name ? item.name + ': ' + String(value) : String(value);
            row.appendChild(valueLabel);
            const bar = document.createElement('div');
            bar.style.width = (Math.abs(value) / maximum * 100) + '%';
            bar.style.height = '8px';
            bar.style.borderRadius = '4px';
            bar.style.backgroundColor = ['var(--primary)', 'var(--success)', 'var(--info)', 'var(--warning)'][i % 4];
            row.appendChild(bar);
            group.appendChild(row);
          });
        });
        return group;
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
