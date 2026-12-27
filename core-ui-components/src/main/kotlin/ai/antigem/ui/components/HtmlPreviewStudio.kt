package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsEdge
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.dsEdgeMaterial
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal const val HTML_LAYER_BRIDGE_NAME = "AgclioLayerBridge"

data class HtmlLayerInfo(
    val id: String,
    val label: String,
    val visible: Boolean,
    val opacity: Float,
    val zIndex: Int,
    val canEditText: Boolean
)

@Stable
class HtmlLayerEditorController {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null

    private var editModeState by mutableStateOf(false)
    val editMode: Boolean
        get() = editModeState

    var layers by mutableStateOf<List<HtmlLayerInfo>>(emptyList())
        private set

    var selectedLayerId by mutableStateOf<String?>(null)
        private set

    val selectedLayer: HtmlLayerInfo?
        get() = layers.firstOrNull { it.id == selectedLayerId }

    internal fun attach(view: WebView) {
        if (webView === view) return
        webView = view
        view.addJavascriptInterface(AgclioLayerBridge(view), HTML_LAYER_BRIDGE_NAME)
    }

    internal fun detach(view: WebView) {
        runCatching { view.removeJavascriptInterface(HTML_LAYER_BRIDGE_NAME) }
        if (webView === view) {
            webView = null
        }
    }

    internal fun onPageFinished(view: WebView) {
        if (webView !== view) return
        view.evaluateJavascript(HTML_LAYER_EDITOR_JS) {
            if (webView !== view) return@evaluateJavascript
            syncEditModeToWebView()
            view.evaluateJavascript("window.__agclioStudio && window.__agclioStudio.sync();", null)
        }
    }

    fun toggleEditMode(): Boolean {
        val next = !editMode
        setEditMode(next)
        return next
    }

    fun setEditMode(enabled: Boolean) {
        if (editMode == enabled) return
        editModeState = enabled
        syncEditModeToWebView()
    }

    fun selectLayer(id: String) {
        selectedLayerId = id
        evalStudio("select(${JSONObject.quote(id)})")
    }

    fun setSelectedOpacity(opacity: Float) {
        val id = selectedLayerId ?: return
        val clamped = opacity.coerceIn(0.1f, 1f)
        layers = layers.map { if (it.id == id) it.copy(opacity = clamped) else it }
        evalStudio("setOpacity(${JSONObject.quote(id)}, ${String.format(Locale.US, "%.2f", clamped)})")
    }

    fun nudgeSelectedZIndex(delta: Int) {
        val id = selectedLayerId ?: return
        evalStudio("nudgeZ(${JSONObject.quote(id)}, $delta)")
    }

    fun toggleSelectedVisibility() {
        val id = selectedLayerId ?: return
        evalStudio("toggleVisible(${JSONObject.quote(id)})")
    }

    fun startEditingSelectedText() {
        val id = selectedLayerId ?: return
        evalStudio("editText(${JSONObject.quote(id)})")
    }

    fun resetSelectedLayer() {
        val id = selectedLayerId ?: return
        evalStudio("reset(${JSONObject.quote(id)})")
    }

    suspend fun exportCurrentHtml(fallbackHtml: String): String {
        val view = webView ?: return fallbackHtml
        val raw = withTimeoutOrNull(3_000L) {
            suspendCancellableCoroutine<String?> { cont ->
                view.post {
                    view.evaluateJavascript(
                        "(function(){return window.__agclioStudio ? window.__agclioStudio.exportHtml() : null;})()"
                    ) { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                }
            }
        }
        return unescapeJsEvalString(raw)?.takeIf { it.isNotBlank() } ?: fallbackHtml
    }

    suspend fun exportPngToGallery(context: Context): Result<String> {
        val view = webView ?: return Result.failure(IllegalStateException("WebView unavailable"))
        val wasEditing = editMode
        if (wasEditing) {
            evalStudio("setExportClean(true)")
            delay(120L)
        }
        return try {
            val bitmap = capturePreviewBitmap(view)
                ?: return Result.failure(IllegalStateException("Capture failed"))
            try {
                saveBitmapAsPng(context, bitmap)
            } finally {
                bitmap.recycle()
            }
        } finally {
            if (wasEditing) {
                evalStudio("setExportClean(false)")
            }
        }
    }

    fun printToPdf(context: Context, jobTitle: String): Result<Unit> {
        val view = webView ?: return Result.failure(IllegalStateException("WebView unavailable"))
        return runCatching {
            val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager
                ?: error("PrintManager unavailable")
            if (editMode) {
                evalStudio("setExportClean(true)")
            }
            val adapter = view.createPrintDocumentAdapter(jobTitle)
            printManager.print(jobTitle, adapter, PrintAttributes.Builder().build())
        }
    }

    private fun syncEditModeToWebView() {
        evalStudio("setEditMode(${if (editMode) "true" else "false"})")
    }

    private fun evalStudio(call: String) {
        val view = webView ?: return
        view.post {
            if (webView !== view) return@post
            view.evaluateJavascript("window.__agclioStudio && window.__agclioStudio.$call;", null)
        }
    }

    private inner class AgclioLayerBridge(private val origin: WebView) {
        @Suppress("unused")
        @JavascriptInterface
        fun onLayersChanged(payloadJson: String) {
            val parsed = parseHtmlLayerListJson(payloadJson)
            mainHandler.post {
                if (webView !== origin) return@post
                layers = parsed.layers
                selectedLayerId = parsed.selectedId ?: parsed.layers.firstOrNull()?.id
            }
        }

        @Suppress("unused")
        @JavascriptInterface
        fun onDraggingChanged(dragging: Boolean) {
            mainHandler.post {
                if (webView !== origin) return@post
                origin.parent?.requestDisallowInterceptTouchEvent(dragging)
            }
        }
    }
}

@Composable
internal fun rememberHtmlLayerEditorController(): HtmlLayerEditorController =
    remember { HtmlLayerEditorController() }

internal data class ParsedHtmlLayers(
    val layers: List<HtmlLayerInfo>,
    val selectedId: String?
)

internal fun parseHtmlLayerListJson(json: String): ParsedHtmlLayers {
    if (json.isBlank()) return ParsedHtmlLayers(emptyList(), null)
    return runCatching {
        val root = JSONObject(json)
        val selectedId = root.optString("selectedId", "").takeIf { it.isNotBlank() }
        val array = root.optJSONArray("layers") ?: JSONArray()
        val list = buildList(array.length()) {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id", "").trim()
                if (id.isEmpty()) continue
                add(
                    HtmlLayerInfo(
                        id = id,
                        label = item.optString("label", id).ifBlank { id },
                        visible = item.optBoolean("visible", true),
                        opacity = item.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f),
                        zIndex = item.optInt("zIndex", i + 1),
                        canEditText = item.optBoolean("canEditText", false)
                    )
                )
            }
        }
        ParsedHtmlLayers(list, selectedId)
    }.getOrElse { ParsedHtmlLayers(emptyList(), null) }
}

internal fun unescapeJsEvalString(raw: String?): String? {
    if (raw.isNullOrBlank() || raw == "null") return null
    return runCatching {
        val value = JSONTokener(raw).nextValue()
        value as? String
    }.getOrNull()
}

private suspend fun saveBitmapAsPng(context: Context, bitmap: Bitmap): Result<String> =
    withContext(Dispatchers.IO) {
        runCatching {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val fileName = "Agclio_Preview_$stamp.png"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Agclio")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("MediaStore insert failed")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                    } ?: error("OutputStream unavailable")
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    fileName
                } catch (failure: Exception) {
                    resolver.delete(uri, null, null)
                    throw failure
                }
            } else {
                val dir = File(context.cacheDir, "agclio-exports").apply { mkdirs() }
                val file = File(dir, fileName)
                file.outputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                }
                file.name
            }
        }
    }

@Composable
internal fun HtmlLayerEditDock(
    controller: HtmlLayerEditorController,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = controller.editMode,
        enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
        modifier = modifier
    ) {
        val scheme = MaterialTheme.colorScheme
        val selected = controller.selectedLayer

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .dsEdgeMaterial(
                    base = scheme.surface,
                    edge = DsEdge.Bottom,
                    solidFraction = 0.72f
                )
                .navigationBarsPadding()
                .padding(
                    horizontal = AgclioDesign.spacing.md,
                    vertical = AgclioDesign.spacing.sm
                )
        ) {
            Surface(
                shape = RoundedCornerShape(AgclioDesign.radii.lg),
                color = scheme.surfaceContainerHigh.copy(alpha = 0.88f),
                border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = AgclioDesign.spacing.sm + 4.dp,
                            vertical = AgclioDesign.spacing.sm + 2.dp
                        ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    if (controller.layers.isEmpty()) {
                        Text(
                            text = stringResource(R.string.code_block_studio_no_layers),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    } else {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs + 2.dp),
                            contentPadding = PaddingValues(vertical = 2.dp)
                        ) {
                            items(controller.layers, key = { it.id }) { layer ->
                                val isSelected = layer.id == controller.selectedLayerId
                                val chipBg = if (isSelected) {
                                    scheme.primaryContainer
                                } else {
                                    scheme.surfaceContainerHighest.copy(alpha = 0.72f)
                                }
                                val chipFg = if (isSelected) {
                                    scheme.onPrimaryContainer
                                } else {
                                    scheme.onSurface
                                }
                                val chipBorder = if (isSelected) {
                                    scheme.primary.copy(alpha = 0.45f)
                                } else {
                                    scheme.outlineVariant.copy(alpha = 0.4f)
                                }
                                Surface(
                                    shape = RoundedCornerShape(AgclioDesign.radii.pill),
                                    color = chipBg,
                                    border = BorderStroke(1.dp, chipBorder),
                                    modifier = Modifier
                                        .alpha(if (layer.visible) 1f else 0.48f)
                                        .clickable { controller.selectLayer(layer.id) }
                                ) {
                                    Text(
                                        text = layer.label,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                        color = chipFg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .widthIn(max = 132.dp)
                                            .padding(horizontal = 12.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        }

                        if (selected != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                            ) {
                                Text(
                                    text = stringResource(R.string.code_block_studio_opacity),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = scheme.onSurfaceVariant
                                )
                                DsSlider(
                                    value = selected.opacity,
                                    onValueChange = { controller.setSelectedOpacity(it) },
                                    valueRange = 0.1f..1f,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = "${(selected.opacity * 100f).roundToInt()}%",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = scheme.onSurface,
                                    modifier = Modifier.widthIn(min = 38.dp)
                                )
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs + 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (selected.canEditText) {
                                    DsButton(
                                        text = stringResource(R.string.code_block_studio_edit_text),
                                        onClick = { controller.startEditingSelectedText() },
                                        kind = DsButtonKind.SECONDARY,
                                        size = DsButtonSize.COMPACT,
                                        leadingIcon = DsRoundedIcons.Edit
                                    )
                                }
                                DsButton(
                                    text = stringResource(R.string.code_block_studio_layer_up),
                                    onClick = { controller.nudgeSelectedZIndex(1) },
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT,
                                    leadingIcon = DsRoundedIcons.Up
                                )
                                DsButton(
                                    text = stringResource(R.string.code_block_studio_layer_down),
                                    onClick = { controller.nudgeSelectedZIndex(-1) },
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT,
                                    leadingIcon = DsRoundedIcons.Down
                                )
                                DsButton(
                                    text = stringResource(
                                        if (selected.visible) R.string.code_block_studio_hide
                                        else R.string.code_block_studio_show
                                    ),
                                    onClick = { controller.toggleSelectedVisibility() },
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT,
                                    leadingIcon = if (selected.visible) DsRoundedIcons.EyeOff else DsRoundedIcons.Eye
                                )
                                DsButton(
                                    text = stringResource(R.string.code_block_studio_reset),
                                    onClick = { controller.resetSelectedLayer() },
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT,
                                    leadingIcon = DsRoundedIcons.Undo
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun HtmlPreviewExportSheet(
    onDismiss: () -> Unit,
    onExportPng: () -> Unit,
    onExportPdf: () -> Unit,
    onCopyHtml: () -> Unit
) {
    DsBottomSheet(
        onDismiss = onDismiss,
        title = stringResource(R.string.code_block_studio_export_title)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.md)
                .padding(bottom = AgclioDesign.spacing.lg)
        ) {
            DsGroupedCard {
                DsSettingsRow(
                    title = stringResource(R.string.code_block_studio_export_png_title),
                    subtitle = stringResource(R.string.code_block_studio_export_png_subtitle),
                    icon = DsRoundedIcons.Image,
                    onClick = onExportPng
                )
                DsHairlineDivider()
                DsSettingsRow(
                    title = stringResource(R.string.code_block_studio_export_pdf_title),
                    subtitle = stringResource(R.string.code_block_studio_export_pdf_subtitle),
                    icon = DsRoundedIcons.File,
                    onClick = onExportPdf
                )
                DsHairlineDivider()
                DsSettingsRow(
                    title = stringResource(R.string.code_block_studio_export_html_title),
                    subtitle = stringResource(R.string.code_block_studio_export_html_subtitle),
                    icon = DsRoundedIcons.Copy,
                    onClick = onCopyHtml
                )
            }
            Spacer(modifier = Modifier.height(AgclioDesign.spacing.xs))
        }
    }
}

internal const val HTML_LAYER_EDITOR_JS: String = """
(function() {
  if (window.__agclioStudio) return;

  var styleId = '__agclio_studio_style';
  if (!document.getElementById(styleId)) {
    var st = document.createElement('style');
    st.id = styleId;
    st.textContent = [
      'html[data-agclio-edit="true"] [data-agclio-layer] { cursor: grab; touch-action: none; user-select: none; -webkit-user-select: none; }',
      'html[data-agclio-edit="true"] [data-agclio-layer-selected="true"] { outline: 2px solid #2563EB !important; outline-offset: 3px !important; }',
      'html[data-agclio-edit="true"] [data-agclio-editing-text="true"] { outline: 2px dashed #2563EB !important; user-select: text !important; -webkit-user-select: text !important; touch-action: auto !important; cursor: text !important; }',
      'html[data-agclio-export-clean="true"] [data-agclio-layer-selected="true"] { outline: none !important; }'
    ].join('\n');
    (document.head || document.documentElement).appendChild(st);
  }

  var state = {
    editMode: false,
    selectedId: null,
    layers: [],
    map: {},
    drag: null,
    lastTapId: null,
    lastTapTs: 0
  };

  function bridge() {
    return window.AgclioLayerBridge || null;
  }

  function isTextEditable(el) {
    if (!el) return false;
    var tag = (el.tagName || '').toUpperCase();
    if (tag === 'IMG' || tag === 'SVG' || tag === 'CANVAS' || tag === 'VIDEO' || tag === 'HR') return false;
    return (el.innerText || el.textContent || '').trim().length > 0;
  }

  function makeLabel(el, idx) {
    var explicit = el.getAttribute('data-layer');
    if (explicit && explicit.trim()) return explicit.trim().slice(0, 24);
    var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
    if (txt) return txt.slice(0, 14);
    var tag = (el.tagName || 'Layer').toLowerCase();
    return tag + ' #' + (idx + 1);
  }

  function ensureBaseState(el, idx) {
    if (el.dataset.agclioInit === '1') return;
    var cs = window.getComputedStyle(el);
    el.dataset.agclioInit = '1';
    el.dataset.agclioBaseTransform = el.style.transform || '';
    el.dataset.agclioBaseOpacity = el.style.opacity || '';
    el.dataset.agclioBaseZ = el.style.zIndex || '';
    el.dataset.agclioBaseDisplay = el.style.display || '';
    el.dataset.agclioTx = '0';
    el.dataset.agclioTy = '0';
    el.dataset.agclioOpacity = String(parseFloat(cs.opacity || '1') || 1);
    var z = parseInt(cs.zIndex, 10);
    el.dataset.agclioZ = String(isNaN(z) ? (idx + 1) : z);
    el.dataset.agclioVisible = cs.display === 'none' ? '0' : '1';
    if (cs.position === 'static') {
      el.dataset.agclioBasePosition = el.style.position || '';
      el.style.position = 'relative';
    }
  }

  function applyTransform(el) {
    var tx = parseFloat(el.dataset.agclioTx || '0') || 0;
    var ty = parseFloat(el.dataset.agclioTy || '0') || 0;
    var base = el.dataset.agclioBaseTransform || '';
    var delta = (tx === 0 && ty === 0) ? '' : ('translate3d(' + Math.round(tx) + 'px,' + Math.round(ty) + 'px,0)');
    el.style.transform = [base, delta].filter(Boolean).join(' ');
  }

  function discoverLayers() {
    var nodes = Array.prototype.slice.call(document.querySelectorAll('[data-layer]'));
    if (!nodes.length) {
      var candidates = document.querySelectorAll('section, article, header, footer, main > *, figure, svg, img, h1, h2, h3, p');
      var picked = [];
      for (var i = 0; i < candidates.length && picked.length < 12; i++) {
        var c = candidates[i];
        if (!c || c.id === styleId) continue;
        var rect = c.getBoundingClientRect();
        if (rect.width < 24 || rect.height < 16) continue;
        var nested = false;
        for (var j = 0; j < picked.length; j++) {
          if (picked[j].contains(c)) { nested = true; break; }
        }
        if (!nested) picked.push(c);
      }
      nodes = picked;
    }

    state.layers = [];
    state.map = {};
    nodes.forEach(function(el, idx) {
      var id = el.getAttribute('data-agclio-layer') || ('layer-' + (idx + 1));
      el.setAttribute('data-agclio-layer', id);
      ensureBaseState(el, idx);
      var info = {
        id: id,
        label: makeLabel(el, idx),
        visible: el.dataset.agclioVisible !== '0',
        opacity: parseFloat(el.dataset.agclioOpacity || '1') || 1,
        zIndex: parseInt(el.dataset.agclioZ || String(idx + 1), 10) || (idx + 1),
        canEditText: isTextEditable(el)
      };
      state.layers.push(info);
      state.map[id] = el;
    });

    if (!state.selectedId || !state.map[state.selectedId]) {
      state.selectedId = state.layers.length ? state.layers[0].id : null;
    }
    updateSelectionHighlight();
  }

  function updateSelectionHighlight() {
    Object.keys(state.map).forEach(function(id) {
      var el = state.map[id];
      if (!el) return;
      if (state.editMode && id === state.selectedId) {
        el.setAttribute('data-agclio-layer-selected', 'true');
      } else {
        el.removeAttribute('data-agclio-layer-selected');
      }
    });
  }

  function emitSync() {
    var b = bridge();
    if (!b || !b.onLayersChanged) return;
    b.onLayersChanged(JSON.stringify({
      selectedId: state.selectedId,
      layers: state.layers
    }));
  }

  function refreshAndEmit() {
    discoverLayers();
    emitSync();
  }

  function finishTextEdit(el) {
    if (!el) return;
    el.removeAttribute('contenteditable');
    el.removeAttribute('data-agclio-editing-text');
    refreshAndEmit();
  }

  function enterTextEdit(id) {
    var el = state.map[id];
    if (!el || !isTextEditable(el)) return;
    state.selectedId = id;
    updateSelectionHighlight();
    el.setAttribute('contenteditable', 'true');
    el.setAttribute('data-agclio-editing-text', 'true');
    el.focus();
    var onBlur = function() {
      el.removeEventListener('blur', onBlur);
      finishTextEdit(el);
    };
    el.addEventListener('blur', onBlur);
  }

  function findLayerEl(target) {
    var node = target;
    while (node && node !== document.body && node !== document.documentElement) {
      if (node.getAttribute && node.getAttribute('data-agclio-layer')) return node;
      node = node.parentNode;
    }
    return null;
  }

  document.addEventListener('pointerdown', function(e) {
    if (!state.editMode) return;
    var el = findLayerEl(e.target);
    if (!el) return;
    if (el.getAttribute('data-agclio-editing-text') === 'true') return;
    var id = el.getAttribute('data-agclio-layer');
    var now = Date.now();
    if (state.lastTapId === id && (now - state.lastTapTs) < 320 && isTextEditable(el)) {
      state.lastTapId = null;
      state.lastTapTs = 0;
      enterTextEdit(id);
      return;
    }
    state.lastTapId = id;
    state.lastTapTs = now;
    state.selectedId = id;
    updateSelectionHighlight();
    emitSync();

    state.drag = {
      id: id,
      el: el,
      pointerId: e.pointerId,
      startX: e.clientX,
      startY: e.clientY,
      baseTx: parseFloat(el.dataset.agclioTx || '0') || 0,
      baseTy: parseFloat(el.dataset.agclioTy || '0') || 0,
      moved: false
    };
    try { el.setPointerCapture(e.pointerId); } catch (_) {}
    var b = bridge();
    if (b && b.onDraggingChanged) b.onDraggingChanged(true);
    e.preventDefault();
  }, { passive: false });

  document.addEventListener('pointermove', function(e) {
    if (!state.drag || e.pointerId !== state.drag.pointerId) return;
    var dx = e.clientX - state.drag.startX;
    var dy = e.clientY - state.drag.startY;
    if (Math.abs(dx) > 2 || Math.abs(dy) > 2) state.drag.moved = true;
    state.drag.el.dataset.agclioTx = String(state.drag.baseTx + dx);
    state.drag.el.dataset.agclioTy = String(state.drag.baseTy + dy);
    applyTransform(state.drag.el);
    e.preventDefault();
  }, { passive: false });

  function endDrag(e) {
    if (!state.drag || (e && e.pointerId !== state.drag.pointerId)) return;
    try { state.drag.el.releasePointerCapture(state.drag.pointerId); } catch (_) {}
    state.drag = null;
    var b = bridge();
    if (b && b.onDraggingChanged) b.onDraggingChanged(false);
  }
  document.addEventListener('pointerup', endDrag);
  document.addEventListener('pointercancel', endDrag);

  window.__agclioStudio = {
    sync: function() {
      refreshAndEmit();
    },
    setEditMode: function(enabled) {
      state.editMode = !!enabled;
      document.documentElement.setAttribute('data-agclio-edit', state.editMode ? 'true' : 'false');
      if (!state.editMode) {
        var editing = document.querySelectorAll('[data-agclio-editing-text="true"]');
        for (var i = 0; i < editing.length; i++) finishTextEdit(editing[i]);
      }
      refreshAndEmit();
    },
    setExportClean: function(clean) {
      if (clean) {
        document.documentElement.setAttribute('data-agclio-export-clean', 'true');
      } else {
        document.documentElement.removeAttribute('data-agclio-export-clean');
      }
    },
    select: function(id) {
      if (!state.map[id]) discoverLayers();
      if (!state.map[id]) return;
      state.selectedId = id;
      updateSelectionHighlight();
      emitSync();
    },
    setOpacity: function(id, value) {
      var el = state.map[id];
      if (!el) return;
      var clamped = Math.max(0.1, Math.min(1, Number(value) || 1));
      el.dataset.agclioOpacity = String(clamped);
      el.style.opacity = String(clamped);
      for (var i = 0; i < state.layers.length; i++) {
        if (state.layers[i].id === id) state.layers[i].opacity = clamped;
      }
    },
    nudgeZ: function(id, delta) {
      var el = state.map[id];
      if (!el) return;
      var next = Math.max(0, (parseInt(el.dataset.agclioZ || '1', 10) || 1) + (Number(delta) || 0));
      el.dataset.agclioZ = String(next);
      el.style.zIndex = String(next);
      refreshAndEmit();
    },
    toggleVisible: function(id) {
      var el = state.map[id];
      if (!el) return;
      var visible = el.dataset.agclioVisible !== '0';
      el.dataset.agclioVisible = visible ? '0' : '1';
      el.style.display = visible ? 'none' : (el.dataset.agclioBaseDisplay || '');
      refreshAndEmit();
    },
    editText: function(id) {
      enterTextEdit(id);
    },
    reset: function(id) {
      var el = state.map[id];
      if (!el) return;
      el.dataset.agclioTx = '0';
      el.dataset.agclioTy = '0';
      el.style.transform = el.dataset.agclioBaseTransform || '';
      el.style.opacity = el.dataset.agclioBaseOpacity || '';
      el.style.zIndex = el.dataset.agclioBaseZ || '';
      el.style.display = el.dataset.agclioBaseDisplay || '';
      el.dataset.agclioOpacity = '1';
      el.dataset.agclioVisible = '1';
      el.dataset.agclioZ = el.dataset.agclioBaseZ || '1';
      refreshAndEmit();
    },
    exportHtml: function() {
      var clone = document.documentElement.cloneNode(true);
      clone.removeAttribute('data-agclio-edit');
      clone.removeAttribute('data-agclio-export-clean');
      var stEl = clone.querySelector('#' + styleId);
      if (stEl && stEl.parentNode) stEl.parentNode.removeChild(stEl);
      var all = clone.querySelectorAll('*');
      for (var i = 0; i < all.length; i++) {
        var n = all[i];
        n.removeAttribute('data-agclio-layer');
        n.removeAttribute('data-agclio-layer-selected');
        n.removeAttribute('data-agclio-editing-text');
        n.removeAttribute('data-agclio-init');
        n.removeAttribute('data-agclio-base-transform');
        n.removeAttribute('data-agclio-base-opacity');
        n.removeAttribute('data-agclio-base-z');
        n.removeAttribute('data-agclio-base-display');
        n.removeAttribute('data-agclio-base-position');
        n.removeAttribute('data-agclio-tx');
        n.removeAttribute('data-agclio-ty');
        n.removeAttribute('data-agclio-opacity');
        n.removeAttribute('data-agclio-z');
        n.removeAttribute('data-agclio-visible');
        if (n.getAttribute('contenteditable') === 'true') {
          n.removeAttribute('contenteditable');
        }
      }
      return '<!DOCTYPE html>\n' + clone.outerHTML;
    }
  };
})();
"""
