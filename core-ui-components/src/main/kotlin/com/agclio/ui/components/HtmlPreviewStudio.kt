package com.agclio.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import com.agclio.core.resources.R
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsEdge
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSlider
import com.agclio.ui.designsystem.dsEdgeMaterial
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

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

    internal fun clearHost() {
        webView = null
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
            exportPreviewPngToGallery(context, view)
        } finally {
            if (wasEditing) {
                evalStudio("setExportClean(false)")
            }
        }
    }

    fun printToPdf(context: Context, jobTitle: String): Result<Unit> {
        val view = webView ?: return Result.failure(IllegalStateException("WebView unavailable"))
        if (editMode) {
            evalStudio("setExportClean(true)")
        }
        return printPreviewWebViewToPdf(context, view, jobTitle)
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
            val layersPanelShape = RoundedCornerShape(AgclioDesign.radii.lg)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(layersPanelShape)
                    .background(scheme.surfaceContainerHigh.copy(alpha = 0.88f), layersPanelShape)
                    .border(1.dp, scheme.outlineVariant.copy(alpha = 0.45f), layersPanelShape)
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
                                val layerChipShape = RoundedCornerShape(AgclioDesign.radii.pill)
                                Box(
                                    modifier = Modifier
                                        .alpha(if (layer.visible) 1f else 0.48f)
                                        .clip(layerChipShape)
                                        .background(chipBg, layerChipShape)
                                        .border(1.dp, chipBorder, layerChipShape)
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
