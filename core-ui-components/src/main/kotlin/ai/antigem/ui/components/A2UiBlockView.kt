package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCard
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Native Jetpack Compose renderer for `a2ui` fenced blocks.
 *
 * Accepts both:
 * 1. Compact declarative card JSON (`{ "title": ..., "subtitle": ..., "blocks": [...] }`) for
 *    low-token, high-reliability generation across heterogeneous CLIs (Codex, Claude, OpenCode, Paseo, etc.).
 * 2. Official A2UI v1.0 declarative surface/component JSON (`createSurface` / `updateComponents` /
 *    `updateDataModel`, as JSON object, JSON array, or JSONL) with JSON Pointer (`@path` / `path`)
 *    data binding and live local `${/path}` reactivity.
 *
 * No executable code is ever evaluated — all rendering uses Agclio's native Compose design system.
 */

enum class A2UiTone {
    DEFAULT,
    SUCCESS,
    INFO,
    WARNING,
    ERROR;

    companion object {
        fun parse(raw: String?): A2UiTone = when (raw?.trim()?.lowercase()) {
            "success", "ok", "pass", "passed", "done", "good", "green", "positive" -> SUCCESS
            "info", "running", "active", "progress", "in_progress", "blue", "primary" -> INFO
            "warn", "warning", "caution", "pending", "amber", "yellow" -> WARNING
            "error", "fail", "failed", "danger", "bad", "red", "negative", "critical" -> ERROR
            else -> DEFAULT
        }
    }
}

enum class A2UiChartType {
    BAR,
    LINE,
    AREA,
    PIE,
    DONUT;

    companion object {
        fun parse(raw: String?): A2UiChartType = when (raw?.trim()?.lowercase()) {
            "line", "line_chart", "linechart", "trend" -> LINE
            "area", "area_chart", "areachart" -> AREA
            "pie", "pie_chart", "piechart" -> PIE
            "donut", "doughnut", "donut_chart", "donutchart", "ring" -> DONUT
            else -> BAR
        }
    }
}

data class A2UiDocument(
    val surfaceId: String = "default",
    val title: String? = null,
    val subtitle: String? = null,
    val blocks: List<A2UiNode> = emptyList(),
    val initialDataModel: JsonObject = JsonObject(emptyMap())
)

data class A2UiChoiceOption(
    val value: String,
    val label: String
)

data class A2UiTabItem(
    val title: String,
    val children: List<A2UiNode>
)

sealed class A2UiNode {
    data class Metrics(val items: List<MetricItem>) : A2UiNode()
    data class ProgressList(val items: List<ProgressItem>) : A2UiNode()
    data class StatusList(val items: List<StatusItem>) : A2UiNode()
    data class BarChart(
        val title: String? = null,
        val categories: List<String>,
        val series: List<BarSeries>,
        val chartType: A2UiChartType = A2UiChartType.BAR
    ) : A2UiNode()

    data class Callout(
        val tone: A2UiTone,
        val title: String? = null,
        val text: String
    ) : A2UiNode()

    data class KeyValue(val items: List<Pair<String, String>>) : A2UiNode()

    data class Table(
        val columns: List<String> = emptyList(),
        val rows: List<List<String>> = emptyList(),
        val caption: String? = null
    ) : A2UiNode()

    /** Two values side by side: a headline number, its replacement, and the delta between them. */
    data class Compare(
        val items: List<CompareItem>,
        val title: String? = null,
    ) : A2UiNode()

    /** Per-file added/removed counts with proportional bars, like a git diff summary. */
    data class Diff(
        val items: List<DiffItem>,
        val title: String? = null,
    ) : A2UiNode()

    /** Vertical commit/history timeline: dot, title, meta line, optional status tag. */
    data class Timeline(
        val items: List<TimelineItem>,
        val title: String? = null,
    ) : A2UiNode()

    /** One headline percentage in a ring, with the figure's meaning beside it. */
    data class Gauge(
        val value: Double,
        val label: String,
        val caption: String? = null,
        val tone: A2UiTone = A2UiTone.DEFAULT,
    ) : A2UiNode()

    /** Ordered stages (修改 → 检查 → 提交 → 推送) with done/current/pending state. */
    data class Steps(
        val items: List<StepItem>,
        val title: String? = null,
    ) : A2UiNode()

    /** Dense value grid: one cell per file/day, tinted by magnitude. */
    data class Heatmap(
        val values: List<Double>,
        val columns: Int = 7,
        val caption: String? = null,
    ) : A2UiNode()
    data class TextBlock(
        val text: String,
        val style: String = "body",
        val template: String? = null
    ) : A2UiNode()

    data object Divider : A2UiNode()

    // Official A2UI v1.0 Basic Catalog interactive & display nodes
    data class RowGroup(val children: List<A2UiNode>) : A2UiNode()
    data class IconBlock(
        val name: String,
        val label: String? = null,
        val tone: A2UiTone = A2UiTone.DEFAULT,
        val sizeDp: Int = 20
    ) : A2UiNode()

    data class ButtonBlock(
        val id: String,
        val label: String,
        val primary: Boolean = false,
        val actionName: String = "click",
        val variant: String? = null
    ) : A2UiNode()

    data class TextFieldBlock(
        val id: String,
        val label: String? = null,
        val initialValue: String = "",
        val placeholder: String? = null,
        val bindPath: String? = null,
        val multiline: Boolean = false
    ) : A2UiNode()

    data class CheckBoxBlock(
        val id: String,
        val label: String,
        val initialChecked: Boolean = false,
        val bindPath: String? = null
    ) : A2UiNode()

    data class SwitchBlock(
        val id: String,
        val label: String,
        val initialChecked: Boolean = false,
        val bindPath: String? = null,
        val description: String? = null
    ) : A2UiNode()

    data class SliderBlock(
        val id: String,
        val label: String? = null,
        val initialValue: Double = 0.0,
        val min: Double = 0.0,
        val max: Double = 100.0,
        val step: Double? = null,
        val bindPath: String? = null
    ) : A2UiNode()

    data class ChoicePickerBlock(
        val id: String,
        val label: String? = null,
        val options: List<A2UiChoiceOption>,
        val initialSelections: List<String> = emptyList(),
        val multiSelect: Boolean = false,
        val bindPath: String? = null
    ) : A2UiNode()

    data class TabsBlock(
        val id: String,
        val tabs: List<A2UiTabItem>
    ) : A2UiNode()
}

data class MetricItem(
    val label: String,
    val value: String,
    val tone: A2UiTone = A2UiTone.DEFAULT,
    val caption: String? = null
)

data class ProgressItem(
    val label: String,
    val value: Double,
    val max: Double,
    val displayText: String? = null,
    val tone: A2UiTone = A2UiTone.SUCCESS
)

data class StatusItem(
    val status: A2UiTone,
    val title: String,
    val detail: String? = null,
    val badge: String? = null
)

data class BarSeries(
    val name: String,
    val values: List<Double>,
    val tone: A2UiTone? = null
)

private val a2uiJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

internal data class A2UiParseResult(
    val document: A2UiDocument?,
    val error: String? = null
)

/** Parses either compact card JSON or A2UI surface/component JSON into an [A2UiDocument]. */
internal fun parseA2UiDocument(raw: String): A2UiDocument? = parseA2UiDocumentDetailed(raw).document

/** Parses an `a2ui` block and preserves a concise diagnostic error when fallback to raw code occurs. */
internal fun parseA2UiDocumentDetailed(raw: String): A2UiParseResult {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return A2UiParseResult(null, "内容为空")

    // 1. Try single JSON document (object or array of A2UI messages)
    val singleAttempt = runCatching { a2uiJson.parseToJsonElement(trimmed) }
    val parsedSingle = singleAttempt.getOrNull()
    if (parsedSingle != null) {
        return when (parsedSingle) {
            is JsonObject -> {
                val doc = parseSingleObject(parsedSingle)
                if (doc != null) {
                    A2UiParseResult(doc)
                } else if (parsedSingle.containsKey("blocks")) {
                    A2UiParseResult(null, "blocks 中未解析出有效组件，请检查 type 与必填字段")
                } else {
                    A2UiParseResult(null, "未识别到可渲染的 blocks 或 components")
                }
            }
            is JsonArray -> {
                val doc = parseA2UiMessageList(parsedSingle.mapNotNull { it as? JsonObject })
                if (doc != null) A2UiParseResult(doc) else A2UiParseResult(null, "消息列表中未找到可渲染的 components")
            }
            else -> A2UiParseResult(null, "根节点必须是 JSON 对象或数组")
        }
    }

    // 2. Try JSONL (A2UI streaming message envelopes, one JSON object per line)
    val lineObjects = trimmed.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("{") && it.endsWith("}") }
        .mapNotNull { line -> runCatching { a2uiJson.parseToJsonElement(line) as? JsonObject }.getOrNull() }
        .toList()
    if (lineObjects.isNotEmpty()) {
        val doc = parseA2UiMessageList(lineObjects)
        return if (doc != null) A2UiParseResult(doc) else A2UiParseResult(null, "JSONL 消息中未找到可渲染的 components")
    }

    val reason = singleAttempt.exceptionOrNull()?.message?.lineSequence()?.firstOrNull()?.take(80)
    return A2UiParseResult(null, if (reason.isNullOrBlank()) "JSON 语法错误" else "JSON 语法错误：$reason")
}

private fun unwrapA2UiEnvelope(obj: JsonObject): JsonObject =
    (obj["agent_to_renderer"] as? JsonObject) ?: obj

private fun parseSingleObject(rawObj: JsonObject): A2UiDocument? {
    val obj = unwrapA2UiEnvelope(rawObj)
    // Official A2UI envelope keys
    if (obj.containsKey("updateComponents") || obj.containsKey("createSurface") || obj.containsKey("updateDataModel")) {
        return parseA2UiMessageList(listOf(obj))
    }
    // Single-object A2UI surface graph ({ "components": [...], "dataModel": {...} })
    if (obj["components"] is JsonArray) {
        val dataModel = (obj["dataModel"] as? JsonObject) ?: JsonObject(emptyMap())
        val components = obj["components"]!!.jsonArray.mapNotNull { it as? JsonObject }
        return buildFromA2UiComponents(
            title = obj.str("title"),
            subtitle = obj.str("subtitle"),
            components = components,
            dataModel = dataModel
        )
    }

    // Compact declarative card format
    val title = obj.str("title")
    val subtitle = obj.str("subtitle") ?: obj.str("caption")
    val blocksArr = (obj["blocks"] ?: obj["items"] ?: obj["children"]) as? JsonArray
    val nodes = mutableListOf<A2UiNode>()
    if (blocksArr != null) {
        for (el in blocksArr) {
            val child = el as? JsonObject ?: continue
            parseCompactNode(child, JsonObject(emptyMap()))?.let { nodes += it }
        }
    } else if (obj.containsKey("type") || obj.containsKey("component")) {
        parseCompactNode(obj, JsonObject(emptyMap()))?.let { nodes += it }
    }
    if (nodes.isEmpty() && title.isNullOrBlank()) return null
    return A2UiDocument(title = title, subtitle = subtitle, blocks = nodes)
}

private fun parseA2UiMessageList(messages: List<JsonObject>): A2UiDocument? {
    var surfaceId = "default"
    var title: String? = null
    var subtitle: String? = null
    val components = mutableListOf<JsonObject>()
    val dataModel = mutableMapOf<String, JsonElement>()

    for (rawMsg in messages) {
        val msg = unwrapA2UiEnvelope(rawMsg)
        (msg["createSurface"] as? JsonObject)?.let { surface ->
            surface.str("surfaceId")?.let { surfaceId = it }
            if (title == null) title = surface.str("title")
            if (subtitle == null) subtitle = surface.str("subtitle")
        }
        (msg["updateDataModel"] as? JsonObject)?.let { upd ->
            val path = upd.str("path").orEmpty().trim('/')
            val value = upd["value"]
            if (path.isEmpty() && value is JsonObject) {
                dataModel.putAll(value)
            } else if (path.isNotEmpty() && value != null) {
                insertDataPath(dataModel, path.split('/'), value)
            }
        }
        (msg["updateComponents"] as? JsonObject)?.let { upd ->
            (upd["components"] as? JsonArray)?.forEach { el ->
                (el as? JsonObject)?.let { components += it }
            }
        }
        if (msg["components"] is JsonArray) {
            msg["components"]!!.jsonArray.forEach { el ->
                (el as? JsonObject)?.let { components += it }
            }
        }
        if (msg["dataModel"] is JsonObject) {
            dataModel.putAll(msg["dataModel"]!!.jsonObject)
        }
    }

    if (components.isEmpty()) return null
    return buildFromA2UiComponents(title, subtitle, components, JsonObject(dataModel), surfaceId)
}

private fun insertDataPath(target: MutableMap<String, JsonElement>, segments: List<String>, value: JsonElement) {
    if (segments.isEmpty()) return
    if (segments.size == 1) {
        target[segments[0]] = value
        return
    }
    val head = segments[0]
    val existing = (target[head] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
    insertDataPath(existing, segments.drop(1), value)
    target[head] = JsonObject(existing)
}

private fun buildFromA2UiComponents(
    title: String?,
    subtitle: String?,
    components: List<JsonObject>,
    dataModel: JsonObject,
    surfaceId: String = "default"
): A2UiDocument? {
    val byId = LinkedHashMap<String, JsonObject>()
    for (c in components) {
        val id = c.str("id") ?: continue
        byId[id] = c
    }
    val root = byId["root"] ?: components.firstOrNull() ?: return null
    val nodes = mutableListOf<A2UiNode>()
    var docTitle = title
    var docSubtitle = subtitle
    val visited = mutableSetOf<String>()

    fun walk(comp: JsonObject) {
        val id = comp.str("id")
        if (id != null && !visited.add(id)) return
        val kind = (comp.str("component") ?: comp.str("type")).orEmpty().lowercase()
        when (kind) {
            "card", "column", "section", "surface", "container" -> {
                if (docTitle == null) docTitle = resolveString(comp["title"], dataModel)
                if (docSubtitle == null) docSubtitle = resolveString(comp["subtitle"], dataModel)
                val childIds = extractChildIds(comp)
                if (childIds.isNotEmpty()) {
                    childIds.forEach { cid -> byId[cid]?.let { walk(it) } }
                } else {
                    (comp["blocks"] as? JsonArray)?.forEach { el ->
                        (el as? JsonObject)?.let { parseCompactNode(it, dataModel)?.let { nodes += it } }
                    }
                }
            }
            "list", "form" -> {
                extractChildIds(comp).forEach { cid -> byId[cid]?.let { walk(it) } }
            }
            "row" -> {
                val childObjs = extractChildIds(comp).mapNotNull { byId[it] }
                val metricChildren = childObjs.filter {
                    (it.str("component") ?: it.str("type")).equals("metric", ignoreCase = true) ||
                        (it.str("component") ?: it.str("type")).equals("kpi", ignoreCase = true)
                }
                val inlineRowChildren = childObjs.filter {
                    val k = (it.str("component") ?: it.str("type")).orEmpty().lowercase()
                    k == "button" || k == "icon" || k == "text"
                }
                if (metricChildren.isNotEmpty() && metricChildren.size == childObjs.size) {
                    val items = metricChildren.mapNotNull { parseMetricItem(it, dataModel) }
                    if (items.isNotEmpty()) nodes += A2UiNode.Metrics(items)
                } else if (inlineRowChildren.isNotEmpty() && inlineRowChildren.size == childObjs.size) {
                    val rowNodes = childObjs.mapNotNull { child ->
                        parseOfficialBasicNode(child, byId, dataModel) ?: parseTextNode(child, dataModel)
                    }
                    if (rowNodes.isNotEmpty()) nodes += A2UiNode.RowGroup(rowNodes)
                } else {
                    childObjs.forEach { walk(it) }
                }
            }
            "text" -> {
                val rawEl = comp["text"] ?: comp["value"]
                val text = resolveString(rawEl, dataModel)
                val rawTemplate = extractTemplateString(rawEl)
                val variant = (comp.str("variant") ?: comp.str("usageHint") ?: comp.str("style")).orEmpty().lowercase()
                if (!text.isNullOrBlank()) {
                    if (docTitle == null && rawTemplate == null && (variant == "h1" || variant == "h2" || variant == "h3" || variant == "title")) {
                        docTitle = text
                    } else if (docSubtitle == null && rawTemplate == null && docTitle != null && nodes.isEmpty() && (variant == "caption" || variant == "subtitle")) {
                        docSubtitle = text
                    } else {
                        nodes += A2UiNode.TextBlock(text = text, style = variant.ifBlank { "body" }, template = rawTemplate)
                    }
                }
            }
            "tabs" -> {
                val rawTabs = (comp["tabItems"] ?: comp["tabs"]) as? JsonArray
                if (rawTabs != null) {
                    val tabList = mutableListOf<A2UiTabItem>()
                    for ((idx, el) in rawTabs.withIndex()) {
                        val tObj = el as? JsonObject ?: continue
                        val tTitle = resolveString(tObj["title"] ?: tObj["label"], dataModel) ?: "Tab ${idx + 1}"
                        val childId = tObj.str("child")
                        val subNodes = mutableListOf<A2UiNode>()
                        if (childId != null && byId.containsKey(childId)) {
                            val subDoc = buildFromA2UiComponents(null, null, listOf(byId[childId]!!) + components, dataModel, surfaceId)
                            if (subDoc != null) subNodes += subDoc.blocks
                        }
                        tabList += A2UiTabItem(title = tTitle, children = subNodes)
                    }
                    if (tabList.isNotEmpty()) {
                        nodes += A2UiNode.TabsBlock(id = comp.str("id") ?: "tabs", tabs = tabList)
                    }
                }
            }
            else -> {
                parseOfficialBasicNode(comp, byId, dataModel)?.let { nodes += it }
                    ?: parseCompactNode(comp, dataModel)?.let { nodes += it }
            }
        }
    }

    walk(root)
    if (nodes.isEmpty() && docTitle.isNullOrBlank()) return null
    return A2UiDocument(
        surfaceId = surfaceId,
        title = docTitle,
        subtitle = docSubtitle,
        blocks = nodes,
        initialDataModel = dataModel
    )
}

private fun parseTextNode(comp: JsonObject, dataModel: JsonObject): A2UiNode.TextBlock? {
    val rawEl = comp["text"] ?: comp["value"]
    val text = resolveString(rawEl, dataModel) ?: return null
    val variant = (comp.str("variant") ?: comp.str("usageHint") ?: comp.str("style") ?: "body").lowercase()
    return A2UiNode.TextBlock(text = text, style = variant, template = extractTemplateString(rawEl))
}

private fun extractChildIds(comp: JsonObject): List<String> {
    val single = comp.str("child")
    if (!single.isNullOrBlank()) return listOf(single)
    val children = comp["children"]
    if (children is JsonArray) {
        return children.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    }
    if (children is JsonObject) {
        (children["explicitList"] as? JsonArray)?.let { arr ->
            return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        }
    }
    return emptyList()
}

data class CompareItem(
    val label: String,
    val before: String,
    val after: String,
    val delta: String? = null,
)

data class DiffItem(
    val name: String,
    val added: Int = 0,
    val removed: Int = 0,
)

data class TimelineItem(
    val title: String,
    val meta: String? = null,
    val status: String? = null,
)

data class StepItem(
    val label: String,
    /** done | current | pending */
    val state: String = "done",
)

private fun parseCompactNode(obj: JsonObject, dataModel: JsonObject): A2UiNode? {
    val type = (obj.str("type") ?: obj.str("component")).orEmpty().lowercase()
    return when (type) {
        "metrics", "kpi", "kpis", "stats", "metric_grid" -> {
            val arr = (obj["items"] ?: obj["metrics"]) as? JsonArray
            val items = if (arr != null) {
                arr.mapNotNull { (it as? JsonObject)?.let { m -> parseMetricItem(m, dataModel) } }
            } else {
                listOfNotNull(parseMetricItem(obj, dataModel))
            }
            items.takeIf { it.isNotEmpty() }?.let { A2UiNode.Metrics(it) }
        }
        "metric" -> {
            parseMetricItem(obj, dataModel)?.let { A2UiNode.Metrics(listOf(it)) }
        }
        "progress", "progress_list", "bars" -> {
            val arr = (obj["items"] ?: obj["bars"]) as? JsonArray
            val items = if (arr != null) {
                arr.mapNotNull { (it as? JsonObject)?.let { p -> parseProgressItem(p, dataModel) } }
            } else {
                listOfNotNull(parseProgressItem(obj, dataModel))
            }
            items.takeIf { it.isNotEmpty() }?.let { A2UiNode.ProgressList(it) }
        }
        "status", "status_list", "checklist", "checks" -> {
            val arr = (obj["items"] ?: obj["checks"]) as? JsonArray
            val items = if (arr != null) {
                arr.mapNotNull { (it as? JsonObject)?.let { s -> parseStatusItem(s, dataModel) } }
            } else {
                listOfNotNull(parseStatusItem(obj, dataModel))
            }
            items.takeIf { it.isNotEmpty() }?.let { A2UiNode.StatusList(it) }
        }
        "status_item", "statusitem" -> {
            parseStatusItem(obj, dataModel)?.let { A2UiNode.StatusList(listOf(it)) }
        }
        "bar_chart", "barchart", "chart", "line_chart", "linechart", "area_chart", "areachart",
        "pie_chart", "piechart", "donut_chart", "donutchart" -> parseBarChart(obj, dataModel, type)
        "callout", "alert", "notice", "banner" -> {
            val text = resolveString(obj["text"] ?: obj["message"] ?: obj["body"], dataModel)
                ?: return null
            val title = resolveString(obj["title"], dataModel)
            val tone = A2UiTone.parse(obj.str("tone") ?: obj.str("status") ?: obj.str("variant"))
            A2UiNode.Callout(tone = tone, title = title, text = text)
        }
        "kv", "key_value", "keyvalue", "facts", "properties" -> {
            val items = mutableListOf<Pair<String, String>>()
            (obj["items"] as? JsonArray)?.forEach { el ->
                val o = el as? JsonObject ?: return@forEach
                val k = resolveString(o["key"] ?: o["label"], dataModel) ?: return@forEach
                val v = resolveString(o["value"], dataModel) ?: return@forEach
                items += k to v
            }
            if (items.isEmpty()) {
                (obj["data"] as? JsonObject)?.forEach { (k, v) ->
                    resolveString(v, dataModel)?.let { items += k to it }
                }
            }
            items.takeIf { it.isNotEmpty() }?.let { A2UiNode.KeyValue(it) }
        }
        "table", "grid", "matrix" -> {
            val colArr = (obj["columns"] ?: obj["headers"] ?: obj["cols"]) as? JsonArray
            val columns = colArr?.mapNotNull { resolveString(it, dataModel) }.orEmpty()
            val rowArr = (obj["rows"] ?: obj["data"] ?: obj["items"]) as? JsonArray
            val rows = rowArr?.mapNotNull { el ->
                when (el) {
                    is JsonArray -> el.map { resolveString(it, dataModel).orEmpty() }
                    is JsonObject -> columns.map { c -> resolveString(el[c], dataModel).orEmpty() }
                    else -> null
                }
            }.orEmpty()
            val caption = resolveString(obj["caption"], dataModel)
            if (columns.isEmpty() && rows.isEmpty()) null
            else A2UiNode.Table(columns = columns, rows = rows, caption = caption)
        }
        "compare", "before_after" -> {
            val arr = (obj["items"] ?: obj["rows"]) as? JsonArray
            val items = arr?.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val label = resolveString(o["label"] ?: o["title"], dataModel) ?: return@mapNotNull null
                val before = resolveString(o["before"] ?: o["from"], dataModel) ?: return@mapNotNull null
                val after = resolveString(o["after"] ?: o["to"], dataModel) ?: return@mapNotNull null
                CompareItem(label, before, after, resolveString(o["delta"], dataModel))
            }.orEmpty()
            items.takeIf { it.isNotEmpty() }
                ?.let { A2UiNode.Compare(it, resolveString(obj["title"], dataModel)) }
        }
        "diff", "changes" -> {
            val arr = (obj["items"] ?: obj["rows"]) as? JsonArray
            val items = arr?.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val name = resolveString(o["name"] ?: o["path"] ?: o["file"], dataModel)
                    ?: return@mapNotNull null
                DiffItem(name, o.str("added")?.toIntOrNull() ?: 0, o.str("removed")?.toIntOrNull() ?: 0)
            }.orEmpty()
            items.takeIf { it.isNotEmpty() }
                ?.let { A2UiNode.Diff(it, resolveString(obj["title"], dataModel)) }
        }
        "gauge", "ring" -> {
            val value = (obj["value"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                ?: (obj["percent"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                ?: return null
            A2UiNode.Gauge(
                value = value,
                label = resolveString(obj["label"] ?: obj["title"], dataModel) ?: "进度",
                caption = resolveString(obj["caption"] ?: obj["detail"], dataModel),
                tone = A2UiTone.parse(obj.str("tone") ?: obj.str("status")),
            )
        }
        "steps", "stepper", "stage_track" -> {
            val arr = (obj["items"] ?: obj["steps"]) as? JsonArray
            val items = arr?.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val label = resolveString(o["label"] ?: o["title"], dataModel) ?: return@mapNotNull null
                StepItem(label, o.str("state")?.lowercase() ?: "done")
            }.orEmpty()
            items.takeIf { it.isNotEmpty() }
                ?.let { A2UiNode.Steps(it, resolveString(obj["title"], dataModel)) }
        }
        "heatmap", "heat" -> {
            val arr = (obj["values"] ?: obj["items"]) as? JsonArray
            val values = arr?.mapNotNull { el ->
                ((el as? JsonPrimitive)?.contentOrNull)?.toDoubleOrNull()
            }.orEmpty()
            values.takeIf { it.isNotEmpty() }?.let {
                A2UiNode.Heatmap(
                    values = it,
                    columns = obj.str("columns")?.toIntOrNull()?.coerceIn(1, 31) ?: 7,
                    caption = resolveString(obj["caption"], dataModel),
                )
            }
        }
        "timeline", "commits", "history" -> {
            val arr = (obj["items"] ?: obj["rows"]) as? JsonArray
            val items = arr?.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val title = resolveString(o["title"] ?: o["name"], dataModel) ?: return@mapNotNull null
                TimelineItem(
                    title = title,
                    meta = resolveString(o["meta"] ?: o["subtitle"], dataModel),
                    status = resolveString(o["status"] ?: o["tag"], dataModel),
                )
            }.orEmpty()
            items.takeIf { it.isNotEmpty() }
                ?.let { A2UiNode.Timeline(it, resolveString(obj["title"], dataModel)) }
        }
        "text", "paragraph", "note" -> parseTextNode(obj, dataModel)
        "icon" -> parseIconNode(obj, dataModel)
        "divider", "separator", "hr" -> A2UiNode.Divider
        else -> null
    }
}

private fun parseIconNode(comp: JsonObject, dataModel: JsonObject): A2UiNode.IconBlock? {
    val name = resolveString(comp["name"] ?: comp["icon"] ?: comp["symbol"], dataModel) ?: return null
    val label = resolveString(comp["label"] ?: comp["text"], dataModel)
    val tone = A2UiTone.parse(comp.str("tone") ?: comp.str("color"))
    val sizeDp = resolveDouble(comp["size"], dataModel)?.toInt()?.coerceIn(14, 36) ?: 20
    return A2UiNode.IconBlock(name = name, label = label, tone = tone, sizeDp = sizeDp)
}

private fun parseMetricItem(obj: JsonObject, dataModel: JsonObject): MetricItem? {
    val label = resolveString(obj["label"] ?: obj["title"], dataModel) ?: return null
    val value = resolveString(obj["value"], dataModel) ?: return null
    val tone = A2UiTone.parse(obj.str("tone") ?: obj.str("status") ?: obj.str("color"))
    val caption = resolveString(obj["caption"] ?: obj["delta"] ?: obj["subtext"], dataModel)
    return MetricItem(label = label, value = value, tone = tone, caption = caption)
}

private fun parseProgressItem(obj: JsonObject, dataModel: JsonObject): ProgressItem? {
    val label = resolveString(obj["label"] ?: obj["title"] ?: obj["name"], dataModel) ?: return null
    val value = resolveDouble(obj["value"] ?: obj["current"] ?: obj["done"], dataModel) ?: return null
    val maxVal = resolveDouble(obj["max"] ?: obj["total"], dataModel) ?: 100.0
    val displayText = resolveString(obj["display"] ?: obj["text"], dataModel)
    val tone = A2UiTone.parse(obj.str("tone") ?: obj.str("status") ?: "success")
    return ProgressItem(
        label = label,
        value = value,
        max = if (maxVal <= 0.0) 100.0 else maxVal,
        displayText = displayText,
        tone = if (tone == A2UiTone.DEFAULT) A2UiTone.SUCCESS else tone
    )
}

private fun parseStatusItem(obj: JsonObject, dataModel: JsonObject): StatusItem? {
    val title = resolveString(obj["title"] ?: obj["label"] ?: obj["name"] ?: obj["text"], dataModel)
        ?: return null
    val detail = resolveString(obj["detail"] ?: obj["description"] ?: obj["subtitle"], dataModel)
    val badge = resolveString(obj["badge"] ?: obj["tag"], dataModel)
    val status = A2UiTone.parse(obj.str("status") ?: obj.str("tone") ?: obj.str("level") ?: obj.str("state"))
    return StatusItem(status = status, title = title, detail = detail, badge = badge)
}

private fun parseBarChart(obj: JsonObject, dataModel: JsonObject, kindHint: String = "bar"): A2UiNode.BarChart? {
    val title = resolveString(obj["title"], dataModel)
    val chartType = A2UiChartType.parse(
        obj.str("chartType") ?: obj.str("chart_type") ?: obj.str("kind") ?: obj.str("variant") ?: kindHint
    )
    val categories = ((obj["categories"] ?: obj["labels"] ?: obj["x"]) as? JsonArray)
        ?.mapNotNull { resolveString(it, dataModel) }
        .orEmpty()

    val seriesList = mutableListOf<BarSeries>()
    val rawSeries = obj["series"]
    val rawValues = obj["values"]
    fun valuesAtSlots(items: JsonArray?): List<Double> = items?.map { item ->
        resolveDouble(item, dataModel)?.takeIf { it.isFinite() } ?: Double.NaN
    }.orEmpty()

    // Format A: series = [{ "name": "已完成", "values": [8, 6, 4], "tone": "info" }, ...]
    if (rawSeries is JsonArray && rawSeries.firstOrNull() is JsonObject) {
        for (el in rawSeries) {
            val s = el as? JsonObject ?: continue
            val name = resolveString(s["name"] ?: s["label"], dataModel).orEmpty()
            val vals = valuesAtSlots((s["values"] ?: s["data"]) as? JsonArray)
            val tone = s.str("tone")?.let { A2UiTone.parse(it) }
            if (vals.isNotEmpty()) seriesList += BarSeries(name = name, values = vals, tone = tone)
        }
    }
    // Explicit category-major format: valuesByCategory = [[8, 2], [6, 2], [4, 1]]
    else if ((obj["valuesByCategory"] ?: obj["values_by_category"]) is JsonArray) {
        val rawByCategory = (obj["valuesByCategory"] ?: obj["values_by_category"])!!.jsonArray
        val names = (rawSeries as? JsonArray)?.mapNotNull { resolveString(it, dataModel) }.orEmpty()
        val rows = rawByCategory.map { row ->
            valuesAtSlots(row as? JsonArray)
        }
        val seriesCount = max(names.size, rows.maxOfOrNull { it.size } ?: 0)
        for (sIdx in 0 until seriesCount) {
            val vals = rows.map { row -> row.getOrElse(sIdx) { Double.NaN } }
            if (vals.isNotEmpty()) {
                seriesList += BarSeries(name = names.getOrElse(sIdx) { "" }, values = vals)
            }
        }
    }
    // Format B: series = ["已完成", "执行中"], values = [[8, 6, 4], [2, 2, 2]] (series-major; auto-transposes obvious category-major matrices)
    else if (rawValues is JsonArray && rawValues.firstOrNull() is JsonArray) {
        val names = (rawSeries as? JsonArray)?.mapNotNull { resolveString(it, dataModel) }.orEmpty()
        val matrix = rawValues.map { el ->
            valuesAtSlots(el as? JsonArray)
        }
        val looksCategoryMajor = categories.isNotEmpty() &&
            names.isNotEmpty() &&
            categories.size != names.size &&
            matrix.size == categories.size &&
            matrix.all { it.size == names.size }
        if (looksCategoryMajor) {
            for (sIdx in names.indices) {
                seriesList += BarSeries(name = names[sIdx], values = matrix.map { row -> row[sIdx] })
            }
        } else {
            matrix.forEachIndexed { idx, vals ->
                seriesList += BarSeries(name = names.getOrElse(idx) { "" }, values = vals)
            }
        }
    }
    // Format C: single series values = [8, 6, 4]
    else if (rawValues is JsonArray) {
        val vals = valuesAtSlots(rawValues)
        val name = (rawSeries as? JsonArray)?.firstOrNull()?.let { resolveString(it, dataModel) }
            ?: resolveString(obj["seriesName"], dataModel).orEmpty()
        if (vals.isNotEmpty()) seriesList += BarSeries(name = name, values = vals)
    }
    // Format D: items = [{ "label": "Codex", "value": 8 }, ...] (great for Pie/Donut/Bar)
    else if (obj["items"] is JsonArray || obj["slices"] is JsonArray) {
        val src = (obj["items"] ?: obj["slices"])!!.jsonArray
        val itemLabels = mutableListOf<String>()
        val itemVals = mutableListOf<Double>()
        for (el in src) {
            val o = el as? JsonObject ?: continue
            val l = resolveString(o["label"] ?: o["name"], dataModel) ?: continue
            val v = resolveDouble(o["value"], dataModel) ?: continue
            itemLabels += l
            itemVals += v
        }
        if (itemVals.isNotEmpty()) {
            return A2UiNode.BarChart(
                title = title,
                categories = if (categories.isNotEmpty()) categories else itemLabels,
                series = listOf(BarSeries(name = "", values = itemVals)),
                chartType = chartType
            )
        }
    }

    if (seriesList.isEmpty()) return null
    val resolvedCategories = if (categories.isNotEmpty()) {
        categories
    } else {
        val count = seriesList.maxOf { it.values.size }
        (1..count).map { "#$it" }
    }
    return A2UiNode.BarChart(
        title = title,
        categories = resolvedCategories,
        series = seriesList,
        chartType = chartType
    )
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun extractBindPath(el: JsonElement?): String? {
    val obj = el as? JsonObject ?: return null
    return obj.str("@path") ?: obj.str("path")
}

private fun extractTemplateString(el: JsonElement?): String? {
    val raw = when (el) {
        is JsonPrimitive -> el.contentOrNull
        is JsonObject -> (el["literalString"] as? JsonPrimitive)?.contentOrNull
        else -> null
    } ?: return null
    return raw.takeIf { it.contains("\${") }
}

private fun parseOfficialBasicNode(
    comp: JsonObject,
    byId: Map<String, JsonObject>,
    dataModel: JsonObject
): A2UiNode? {
    val kind = (comp.str("component") ?: comp.str("type")).orEmpty().lowercase()
    val id = comp.str("id") ?: kind
    return when (kind) {
        "icon" -> parseIconNode(comp, dataModel)
        "button" -> {
            val childText = comp.str("child")?.let { byId[it] }?.let { c ->
                resolveString(c["text"] ?: c["label"], dataModel)
            }
            val label = childText ?: resolveString(comp["label"] ?: comp["text"], dataModel) ?: "确定"
            val variant = comp.str("variant")?.lowercase()
            val primary = (comp["primary"] as? JsonPrimitive)?.booleanOrNull == true ||
                variant == "primary" || variant == "solid"
            val act = comp["action"]
            val actionName = when (act) {
                is JsonPrimitive -> act.contentOrNull
                is JsonObject -> act.str("name") ?: act.str("event")
                else -> null
            } ?: id
            A2UiNode.ButtonBlock(
                id = id,
                label = label,
                primary = primary,
                actionName = actionName,
                variant = variant
            )
        }
        "textfield", "text_field", "input", "datetimeinput", "date_time_input" -> {
            val label = resolveString(comp["label"], dataModel)
            val valEl = comp["text"] ?: comp["value"]
            val initial = resolveString(valEl, dataModel).orEmpty()
            val placeholder = resolveString(comp["placeholder"], dataModel)
            val fieldType = (comp.str("textFieldType") ?: comp.str("inputType")).orEmpty().lowercase()
            val multiline = fieldType == "longtext" || fieldType == "multiline"
            A2UiNode.TextFieldBlock(
                id = id,
                label = label,
                initialValue = initial,
                placeholder = placeholder,
                bindPath = extractBindPath(valEl),
                multiline = multiline
            )
        }
        "switch", "toggle" -> {
            val label = resolveString(comp["label"] ?: comp["text"], dataModel) ?: return null
            val description = resolveString(comp["description"] ?: comp["subtitle"], dataModel)
            val valEl = comp["value"] ?: comp["checked"]
            val resolved = resolveElement(valEl, dataModel)
            val checked = (resolved as? JsonPrimitive)?.booleanOrNull
                ?: (resolved as? JsonPrimitive)?.contentOrNull?.equals("true", ignoreCase = true)
                ?: false
            A2UiNode.SwitchBlock(
                id = id,
                label = label,
                initialChecked = checked,
                bindPath = extractBindPath(valEl),
                description = description
            )
        }
        "checkbox", "check_box" -> {
            val label = resolveString(comp["label"] ?: comp["text"], dataModel) ?: return null
            val valEl = comp["value"] ?: comp["checked"]
            val resolved = resolveElement(valEl, dataModel)
            val checked = (resolved as? JsonPrimitive)?.booleanOrNull
                ?: (resolved as? JsonPrimitive)?.contentOrNull?.equals("true", ignoreCase = true)
                ?: false
            A2UiNode.CheckBoxBlock(
                id = id,
                label = label,
                initialChecked = checked,
                bindPath = extractBindPath(valEl)
            )
        }
        "slider" -> {
            val label = resolveString(comp["label"], dataModel)
            val valEl = comp["value"]
            val minVal = resolveDouble(comp["min"], dataModel) ?: 0.0
            val maxVal = resolveDouble(comp["max"], dataModel) ?: 100.0
            val stepVal = resolveDouble(comp["step"], dataModel)
            val initial = resolveDouble(valEl, dataModel) ?: minVal
            A2UiNode.SliderBlock(
                id = id,
                label = label,
                initialValue = initial,
                min = minVal,
                max = if (maxVal <= minVal) minVal + 100.0 else maxVal,
                step = stepVal,
                bindPath = extractBindPath(valEl)
            )
        }
        "choicepicker", "choice_picker", "multiplechoice", "multiple_choice", "select" -> {
            val label = resolveString(comp["label"], dataModel)
            val rawOpts = comp["options"] as? JsonArray ?: return null
            val options = rawOpts.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val optLabel = resolveString(o["label"] ?: o["title"], dataModel)
                val optVal = resolveString(o["value"] ?: o["id"], dataModel) ?: optLabel ?: return@mapNotNull null
                A2UiChoiceOption(value = optVal, label = optLabel ?: optVal)
            }
            if (options.isEmpty()) return null
            val selEl = comp["selections"] ?: comp["value"]
            val resolvedSel = resolveElement(selEl, dataModel)
            val initialSel = when (resolvedSel) {
                is JsonArray -> resolvedSel.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                is JsonPrimitive -> listOfNotNull(resolvedSel.contentOrNull)
                else -> emptyList()
            }
            val maxSel = resolveDouble(comp["maxAllowedSelections"], dataModel)?.toInt()
            val multi = kind.contains("multiple") || (maxSel != null && maxSel != 1)
            A2UiNode.ChoicePickerBlock(
                id = id,
                label = label,
                options = options,
                initialSelections = initialSel,
                multiSelect = multi,
                bindPath = extractBindPath(selEl)
            )
        }
        else -> null
    }
}

private val TEMPLATE_PATH_REGEX = Regex("""\$\{([^}]+)\}""")

private fun lookupPath(dataModel: JsonObject, rawPath: String): JsonElement? {
    val path = rawPath.trim().trim('/')
    if (path.isEmpty()) return dataModel
    var cur: JsonElement = dataModel
    for (seg in path.split('/')) {
        cur = when (cur) {
            is JsonObject -> cur[seg] ?: return null
            is JsonArray -> seg.toIntOrNull()?.let { cur.getOrNull(it) } ?: return null
            else -> return null
        }
    }
    return cur
}

private fun resolveElement(el: JsonElement?, dataModel: JsonObject): JsonElement? {
    if (el == null) return null
    if (el is JsonObject) {
        if (el.containsKey("@path") || el.containsKey("path")) {
            val key = if (el.containsKey("@path")) "@path" else "path"
            val path = (el[key] as? JsonPrimitive)?.contentOrNull ?: return null
            return lookupPath(dataModel, path)
        }
        el["literalString"]?.let { return it }
        el["literalNumber"]?.let { return it }
        el["literalBoolean"]?.let { return it }
    }
    return el
}

private fun resolveString(el: JsonElement?, dataModel: JsonObject): String? {
    val resolved = resolveElement(el, dataModel) ?: return null
    val raw = (resolved as? JsonPrimitive)?.contentOrNull ?: return null
    if (!raw.contains("\${")) return raw
    return TEMPLATE_PATH_REGEX.replace(raw) { m ->
        val found = lookupPath(dataModel, m.groupValues[1])
        (found as? JsonPrimitive)?.contentOrNull.orEmpty()
    }
}

private fun resolveDouble(el: JsonElement?, dataModel: JsonObject): Double? {
    val resolved = resolveElement(el, dataModel) ?: return null
    return (resolved as? JsonPrimitive)?.doubleOrNull
        ?: (resolved as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
}

private fun resolveLiveText(
    template: String?,
    fallback: String,
    initialDataModel: JsonObject,
    formValues: Map<String, Any>
): String {
    if (template == null) return fallback
    return TEMPLATE_PATH_REGEX.replace(template) { m ->
        val rawPath = m.groupValues[1].trim()
        val normalized = "/" + rawPath.trim('/')
        val live = formValues[rawPath] ?: formValues[normalized] ?: formValues[rawPath.trim('/')]
        when (live) {
            is Double -> formatNumber(live)
            is Float -> formatNumber(live.toDouble())
            is Boolean -> if (live) "true" else "false"
            is List<*> -> live.joinToString(", ")
            is String -> live
            null -> (lookupPath(initialDataModel, rawPath) as? JsonPrimitive)?.contentOrNull.orEmpty()
            else -> live.toString()
        }
    }
}

// ================================================================================================
// Native Compose Rendering (Agclio Design System + Modern Interactive Charts)
// ================================================================================================

/** Optional host callback for A2UI v1.0 action payloads fired from [A2UiBlockView]. */
val LocalA2UiActionHandler = compositionLocalOf<((String) -> Unit)?> { null }

/** App-owned frame; protocol content and its layout stay in the renderer. */
@Composable
internal fun A2UiAppCard(modifier: Modifier, content: @Composable () -> Unit) {
    DsCard(
        modifier = modifier.padding(vertical = AgclioDesign.spacing.sm),
        cornerRadius = 20.dp,
        contentPadding = PaddingValues(0.dp),
        flat = true
    ) { content() }
}

@Composable
fun A2UiBlockView(
    json: String,
    complete: Boolean,
    modifier: Modifier = Modifier
) {
    if (!complete) {
        A2UiAppCard(modifier) {
            Box(Modifier.padding(AgclioDesign.spacing.md)) {
                DsLoadingRow(label = stringResource(R.string.a2ui_loading))
            }
        }
        return
    }

    val parseResult = remember(json) { parseA2UiDocumentDetailed(json) }
    val document = parseResult.document
    if (document == null) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
        ) {
            parseResult.error?.let { err ->
                Text(
                    text = stringResource(R.string.a2ui_native_fallback, err),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = AgclioDesign.spacing.xs)
                )
            }
            CodeBlock(code = json, language = "a2ui")
        }
        return
    }

    val context = LocalContext.current
    val devDebugEnabled by remember(context) {
        ai.antigem.data.preferences.DeveloperDebugPrefs.ensureInit(context)
        ai.antigem.data.preferences.DeveloperDebugPrefs.enabled
    }.collectAsState()
    val actionHandler = LocalA2UiActionHandler.current
    var showRaw by remember(json) { mutableStateOf(false) }
    val formValues = remember(json) { mutableStateMapOf<String, Any>() }
    var pendingLocalAction by remember(json) { mutableStateOf<String?>(null) }
    var handedOff by remember(json) { mutableStateOf(false) }
    var copied by remember(json) { mutableStateOf(false) }

    val dispatchNativeAction: (String) -> Unit = { actionName ->
        val payload = a2UiActionPayload(document.surfaceId, actionName, formValues)
        copied = false
        pendingLocalAction = if (actionHandler == null) payload else null
        handedOff = false
        if (actionHandler != null) {
            actionHandler.invoke(payload)
            handedOff = true
        }
    }

    val scheme = MaterialTheme.colorScheme
    A2UiAppCard(modifier) {
        A2UiCardEnter {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                val hasTitle = !document.title.isNullOrBlank()
                val hasSubtitle = !document.subtitle.isNullOrBlank()
                if (hasTitle || hasSubtitle || showRaw) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier.weight(1f).padding(end = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            if (hasTitle) {
                                Text(
                                    text = document.title.orEmpty(),
                                    fontSize = 17.sp,
                                    lineHeight = 22.sp,
                                    letterSpacing = (-0.25).sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = scheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (hasSubtitle) {
                                Text(
                                    text = document.subtitle.orEmpty(),
                                    fontSize = 12.5.sp,
                                    lineHeight = 17.sp,
                                    color = scheme.onSurfaceVariant
                                )
                            }
                        }
                        if (devDebugEnabled) {
                            DsIconButton(
                                icon = if (showRaw) DsRoundedIcons.Eye else DsRoundedIcons.Code,
                                label = stringResource(if (showRaw) R.string.a2ui_view_surface else R.string.a2ui_view_json),
                                onClick = { showRaw = !showRaw },
                                modifier = Modifier.size(28.dp).alpha(if (showRaw) 1f else 0.45f)
                            )
                        }
                    }
                }

                if (devDebugEnabled && showRaw) {
                    CodeBlock(code = json, language = "json", modifier = Modifier.fillMaxWidth())
                } else {
                    document.blocks.forEachIndexed { idx, node ->
                        if (idx > 0 && node.isMajorVisualSection() && document.blocks[idx - 1].isMajorVisualSection()) {
                            DsHairlineDivider(modifier = Modifier.padding(vertical = 2.dp))
                        }
                        A2UiNodeView(
                            node = node,
                            initialDataModel = document.initialDataModel,
                            formValues = formValues,
                            onAction = dispatchNativeAction
                        )
                    }
                    if (handedOff || pendingLocalAction != null) {
                        Text(
                            text = stringResource(
                                when {
                                    handedOff -> R.string.a2ui_action_handed_off
                                    copied -> R.string.a2ui_native_copied
                                    else -> R.string.a2ui_action_local_only
                                }
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant
                        )
                    }
                    pendingLocalAction?.let { payload ->
                        DsButton(
                            text = stringResource(R.string.a2ui_action_copy),
                            onClick = {
                                val clipboard = context.getSystemService(ClipboardManager::class.java)
                                if (clipboard != null) {
                                    val clip = ClipData.newPlainText(context.getString(R.string.a2ui_action_copy), payload)
                                    clip.description.extras = PersistableBundle().apply {
                                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                                    }
                                    clipboard.setPrimaryClip(clip)
                                    copied = true
                                }
                            },
                            kind = DsButtonKind.TEXT,
                            size = DsButtonSize.COMPACT
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun A2UiNodeView(
    node: A2UiNode,
    initialDataModel: JsonObject,
    formValues: MutableMap<String, Any>,
    onAction: (String) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    when (node) {
        is A2UiNode.Metrics -> A2UiMetricsRow(node.items)
        is A2UiNode.ProgressList -> A2UiProgressListView(node.items)
        is A2UiNode.StatusList -> A2UiStatusListView(node.items)
        is A2UiNode.BarChart -> A2UiChartView(node)
        is A2UiNode.Callout -> A2UiCalloutView(node)
        is A2UiNode.KeyValue -> A2UiKeyValueView(node.items)
        is A2UiNode.Table -> A2UiTableView(node)
        is A2UiNode.Compare -> A2UiCompareView(node)
        is A2UiNode.Diff -> A2UiDiffView(node)
        is A2UiNode.Timeline -> A2UiTimelineView(node)
        is A2UiNode.Gauge -> A2UiGaugeView(node)
        is A2UiNode.Steps -> A2UiStepsView(node)
        is A2UiNode.Heatmap -> A2UiHeatmapView(node)
        is A2UiNode.TextBlock -> A2UiTextView(
            node = node,
            resolvedText = resolveLiveText(node.template, node.text, initialDataModel, formValues)
        )
        A2UiNode.Divider -> DsHairlineDivider()
        is A2UiNode.IconBlock -> {
            val iconTint = if (node.tone == A2UiTone.DEFAULT) scheme.onSurfaceVariant else toneAccentColor(node.tone)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = resolveA2UiIcon(node.name),
                    contentDescription = node.label ?: node.name,
                    tint = iconTint,
                    modifier = Modifier.size(node.sizeDp.dp)
                )
                if (!node.label.isNullOrBlank()) {
                    Text(
                        text = node.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurface
                    )
                }
            }
        }
        is A2UiNode.RowGroup -> {
            val useEqualGrid = node.children.size in 2..3 &&
                node.children.none { it is A2UiNode.ButtonBlock }
            if (useEqualGrid) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    node.children.forEach { child ->
                        Box(modifier = Modifier.weight(1f)) {
                            A2UiNodeView(child, initialDataModel, formValues, onAction)
                        }
                    }
                }
            } else {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    node.children.forEach { child ->
                        A2UiNodeView(child, initialDataModel, formValues, onAction)
                    }
                }
            }
        }
        is A2UiNode.ButtonBlock -> {
            val buttonKind = when (node.variant) {
                "danger", "destructive" -> DsButtonKind.DANGER
                "soft", "ghost", "text" -> DsButtonKind.TEXT
                "outline", "secondary" -> DsButtonKind.SECONDARY
                else -> if (node.primary) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY
            }
            DsButton(
                text = node.label,
                onClick = { onAction(node.actionName) },
                kind = buttonKind,
                size = DsButtonSize.COMPACT
            )
        }
        is A2UiNode.TextFieldBlock -> {
            val key = node.bindPath ?: node.id
            var value by remember(node.id, node.initialValue) {
                mutableStateOf(node.initialValue).also { formValues[key] = node.initialValue }
            }
            DsTextField(
                value = value,
                onValueChange = {
                    value = it
                    formValues[key] = it
                },
                label = node.label,
                placeholder = node.placeholder,
                singleLine = !node.multiline,
                minLines = if (node.multiline) 3 else 1,
                modifier = Modifier.fillMaxWidth()
            )
        }
        is A2UiNode.SwitchBlock -> {
            val key = node.bindPath ?: node.id
            var checked by remember(node.id, node.initialChecked) {
                mutableStateOf(node.initialChecked).also { formValues[key] = node.initialChecked }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.md))
                    .clickable {
                        checked = !checked
                        formValues[key] = checked
                    }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f).padding(end = AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = node.label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface
                    )
                    if (!node.description.isNullOrBlank()) {
                        Text(
                            text = node.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
                DsSwitch(
                    checked = checked,
                    onCheckedChange = {
                        checked = it
                        formValues[key] = it
                    }
                )
            }
        }
        is A2UiNode.CheckBoxBlock -> {
            val key = node.bindPath ?: node.id
            var checked by remember(node.id, node.initialChecked) {
                mutableStateOf(node.initialChecked).also { formValues[key] = node.initialChecked }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                    .clickable {
                        checked = !checked
                        formValues[key] = checked
                    }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DsCheckbox(
                    checked = checked,
                    onCheckedChange = {
                        checked = it
                        formValues[key] = it
                    }
                )
                Text(
                    text = node.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurface
                )
            }
        }
        is A2UiNode.SliderBlock -> {
            val key = node.bindPath ?: node.id
            var current by remember(node.id, node.initialValue) {
                mutableFloatStateOf(node.initialValue.toFloat()).also { formValues[key] = node.initialValue }
            }
            val steps = remember(node.min, node.max, node.step) {
                val s = node.step
                if (s != null && s > 0.0 && node.max > node.min) {
                    ((node.max - node.min) / s).roundToInt().minus(1).coerceIn(0, 100)
                } else 0
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = node.label.orEmpty(),
                        fontSize = 13.sp,
                        color = scheme.onSurfaceVariant
                    )
                    Text(
                        text = formatNumber(current.toDouble()),
                        fontSize = 22.sp,
                        letterSpacing = (-0.4).sp,
                        fontWeight = FontWeight.Bold,
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum")
                    )
                }
                DsSlider(
                    value = current.coerceIn(node.min.toFloat(), node.max.toFloat()),
                    onValueChange = { raw ->
                        val snapped = if (node.step != null && node.step > 0.0) {
                            val n = ((raw - node.min) / node.step).roundToInt()
                            (node.min + n * node.step).toFloat().coerceIn(node.min.toFloat(), node.max.toFloat())
                        } else raw
                        current = snapped
                        formValues[key] = snapped.toDouble()
                    },
                    valueRange = node.min.toFloat()..node.max.toFloat(),
                    steps = steps,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        is A2UiNode.ChoicePickerBlock -> {
            val key = node.bindPath ?: node.id
            var selected by remember(node.id, node.initialSelections) {
                mutableStateOf(node.initialSelections.toSet()).also {
                    formValues[key] = if (node.multiSelect) node.initialSelections else (node.initialSelections.firstOrNull().orEmpty())
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!node.label.isNullOrBlank()) {
                    Text(
                        text = node.label,
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.onSurface
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    node.options.forEach { opt ->
                        val isSelected = opt.value in selected
                        Surface(
                            shape = RoundedCornerShape(AgclioDesign.radii.pill),
                            color = if (isSelected) dsHighContrastFill() else Color.Transparent,
                            border = if (isSelected) null else BorderStroke(AgclioDesign.borders.hairline, scheme.outlineVariant),
                            modifier = Modifier.clickable {
                                selected = if (node.multiSelect) {
                                    if (isSelected) selected - opt.value else selected + opt.value
                                } else {
                                    setOf(opt.value)
                                }
                                formValues[key] = if (node.multiSelect) selected.toList() else selected.firstOrNull().orEmpty()
                            }
                        ) {
                            Text(
                                text = opt.label,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (isSelected) dsOnHighContrastFill() else scheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp)
                            )
                        }
                    }
                }
            }
        }
        is A2UiNode.TabsBlock -> {
            var activeIdx by remember(node.id) { mutableIntStateOf(0) }
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
                // Modern segmented pill tab bar
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                        .background(scheme.surfaceVariant.copy(alpha = 0.55f))
                        .padding(3.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        node.tabs.forEachIndexed { idx, tab ->
                            val active = idx == activeIdx
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                    .background(if (active) dsHighContrastFill() else Color.Transparent)
                                    .clickable { activeIdx = idx }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = tab.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    color = if (active) dsOnHighContrastFill() else scheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                node.tabs.getOrNull(activeIdx)?.children?.forEach { child ->
                    A2UiNodeView(child, initialDataModel, formValues, onAction)
                }
            }
        }
    }
}

private fun A2UiNode.isMajorVisualSection(): Boolean =
    this is A2UiNode.Metrics ||
        this is A2UiNode.BarChart ||
        this is A2UiNode.ProgressList ||
        this is A2UiNode.StatusList ||
        this is A2UiNode.Table ||
        this is A2UiNode.Compare ||
        this is A2UiNode.Diff ||
        this is A2UiNode.Timeline ||
        this is A2UiNode.Gauge ||
        this is A2UiNode.Steps ||
        this is A2UiNode.Heatmap ||
        this is A2UiNode.KeyValue

@Composable
private fun A2UiMetricsRow(items: List<MetricItem>) {
    val scheme = MaterialTheme.colorScheme
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = AgclioDesign.spacing.lg
        val columns = a2UiMetricColumns(items.size, maxWidth.value, density.fontScale, gap.value)
        val rows = remember(items, columns) { items.chunked(columns) }
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            rows.forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(gap)
                ) {
                    rowItems.forEach { item ->
                        val hasCaption = !item.caption.isNullOrBlank()
                        val hasSemanticTone = item.tone != A2UiTone.DEFAULT
                        // Keep primary KPI numbers calm near-black; surface semantic color on the delta/caption
                        val valueColor = if (!hasCaption && hasSemanticTone) toneForegroundColor(item.tone) else scheme.onSurface
                        val captionColor = if (hasSemanticTone) toneForegroundColor(item.tone) else scheme.onSurfaceVariant.copy(alpha = 0.78f)
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = item.label,
                                fontSize = 12.5.sp,
                                color = scheme.onSurfaceVariant
                            )
                            val valueLen = item.value.length
                            val valueFontSp = when {
                                valueLen > 10 -> if (columns == 2) 17.sp else 15.sp
                                valueLen > 6 -> if (columns == 2) 21.sp else 18.sp
                                else -> if (columns == 2) 26.sp else 22.sp
                            }
                            Text(
                                text = item.value,
                                fontSize = valueFontSp,
                                lineHeight = (valueFontSp.value + 5f).sp,
                                letterSpacing = (-0.4).sp,
                                fontWeight = FontWeight.Bold,
                                color = valueColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum")
                            )
                            if (hasCaption) {
                                Text(
                                    text = item.caption.orEmpty(),
                                    fontSize = 12.sp,
                                    fontWeight = if (hasSemanticTone) FontWeight.Medium else FontWeight.Normal,
                                    color = captionColor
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
private fun A2UiProgressListView(items: List<ProgressItem>) {
    val scheme = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val palette = chartPalette()
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.bodyMedium.copy(
        fontSize = 13.5.sp,
        fontWeight = FontWeight.Medium,
        color = scheme.onSurface,
    )
    val valueStyle = MaterialTheme.typography.bodySmall.copy(
        fontSize = 12.5.sp,
        color = scheme.onSurfaceVariant,
        fontFeatureSettings = "tnum",
    )
    val displayValues = remember(items) {
        items.map { it.displayText ?: formatFraction(it.value, it.max) }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stack = maxWidth < 240.dp || density.fontScale > 1.15f
        val compactInline = !stack && maxWidth >= 300.dp && items.all { it.label.length <= 14 }
        // Measure uniform label/value columns so every inline progress track aligns vertically
        val (fixedLabelWidth, fixedValueWidth) = remember(items, displayValues, labelStyle, valueStyle, density, compactInline) {
            if (!compactInline || items.isEmpty()) {
                0.dp to 0.dp
            } else {
                val maxLabelPx = items.maxOf { measurer.measure(it.label, labelStyle).size.width }
                val maxValPx = displayValues.maxOf { measurer.measure(it, valueStyle).size.width }
                val labelDp = with(density) { maxLabelPx.toDp() }.coerceIn(64.dp, 118.dp)
                val valDp = with(density) { maxValPx.toDp() }.coerceIn(44.dp, 96.dp)
                labelDp to valDp
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
            items.forEachIndexed { idx, item ->
                val ratio = (item.value / item.max).toFloat().coerceIn(0f, 1f)
                val value = displayValues[idx]
                val color = chartSeriesColor(item.tone, 0, palette)
                if (compactInline) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        Text(
                            text = item.label,
                            modifier = Modifier.width(fixedLabelWidth),
                            style = labelStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        DsProgress(ratio, Modifier.weight(1f), color = color)
                        Text(
                            text = value,
                            modifier = Modifier.width(fixedValueWidth),
                            style = valueStyle,
                            textAlign = TextAlign.End,
                            maxLines = 1
                        )
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                        if (stack) {
                            Text(item.label, style = labelStyle)
                            Text(value, style = valueStyle)
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                            ) {
                                Text(item.label, Modifier.weight(1f), style = labelStyle)
                                Text(value, Modifier.weight(1f), style = valueStyle, textAlign = TextAlign.End)
                            }
                        }
                        DsProgress(ratio, Modifier.fillMaxWidth(), color = color)
                    }
                }
            }
        }
    }
}

@Composable
private fun A2UiStatusListView(items: List<StatusItem>) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items.forEach { item ->
            val fg = toneAccentColor(item.status)
            val bg = toneContainerColor(item.status)
            val hasDetail = !item.detail.isNullOrBlank()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = if (hasDetail) Alignment.Top else Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Icon(
                    imageVector = toneIcon(item.status),
                    contentDescription = null,
                    tint = fg,
                    modifier = Modifier.padding(top = if (hasDetail) 2.dp else 0.dp).size(18.dp)
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurface,
                            modifier = Modifier.weight(1f).padding(end = 8.dp)
                        )
                        if (!item.badge.isNullOrBlank()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                    .background(bg)
                                    .padding(horizontal = 10.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = item.badge,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = fg,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    if (hasDetail) {
                        Text(
                            text = item.detail.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

// ================================================================================================
// Modern Interactive Charts (Bar, Line, Area, Pie, Donut)
// ================================================================================================

@Composable
private fun chartPalette(): List<Color> {
    val dark = isAppInDarkTheme()
    return if (dark) {
        listOf(
            Color(0xFF60A5FA), // chart1: Crisp Blue
            Color(0xFF34D399), // chart2: Emerald
            Color(0xFFA78BFA), // chart3: Violet
            Color(0xFFFBBF24), // chart4: Amber
            Color(0xFFF87171), // chart5: Coral
            Color(0xFF2DD4BF)  // chart6: Teal
        )
    } else {
        listOf(
            Color(0xFF2563EB), // chart1: Crisp Blue
            Color(0xFF10B981), // chart2: Emerald
            Color(0xFF7C3AED), // chart3: Violet
            Color(0xFFD97706), // chart4: Amber
            Color(0xFFE11D48), // chart5: Coral
            Color(0xFF0D9488)  // chart6: Teal
        )
    }
}

@Composable
private fun A2UiChartView(chart: A2UiNode.BarChart) {
    when (chart.chartType) {
        A2UiChartType.PIE, A2UiChartType.DONUT -> A2UiPieDonutChartView(chart)
        A2UiChartType.LINE, A2UiChartType.AREA -> A2UiCartesianChartView(chart, isLineOrArea = true)
        A2UiChartType.BAR -> A2UiCartesianChartView(chart, isLineOrArea = false)
    }
}

private fun chartSeriesColor(tone: A2UiTone?, index: Int, palette: List<Color>): Color = when (tone) {
    A2UiTone.SUCCESS -> palette[1]
    A2UiTone.WARNING -> palette[3]
    A2UiTone.ERROR -> palette[4]
    null, A2UiTone.DEFAULT, A2UiTone.INFO -> palette[index % palette.size]
}

@Composable
private fun A2UiCartesianChartView(
    chart: A2UiNode.BarChart,
    isLineOrArea: Boolean
) {
    val scheme = MaterialTheme.colorScheme
    val palette = chartPalette()
    val textMeasurer = rememberTextMeasurer()
    val seriesColors = chart.series.mapIndexed { idx, s ->
        chartSeriesColor(s.tone, idx, palette)
    }
    val rawMax = chart.series.asSequence().flatMap { it.values.asSequence() }.filter { it.isFinite() }.maxOrNull() ?: 1.0
    val niceMax = computeNiceCeiling(max(rawMax, 1.0))
    val gridColor = scheme.outlineVariant.copy(alpha = 0.26f)
    val baselineColor = scheme.outlineVariant.copy(alpha = 0.65f)
    val crosshairColor = scheme.onSurface.copy(alpha = 0.24f)
    val surfaceBg = scheme.surface
    val barValueLabelStyle = TextStyle(
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        color = scheme.onSurface,
        fontFeatureSettings = "tnum"
    )
    val catCount = chart.categories.size.coerceAtLeast(1)
    val showLegend = chart.series.size > 1 && chart.series.any { it.name.isNotBlank() }

    var selectedIndex by remember(chart) {
        mutableIntStateOf(if (isLineOrArea && catCount > 0) catCount - 1 else -1)
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!chart.title.isNullOrBlank()) {
            Text(
                text = chart.title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurfaceVariant
            )
        }

        // ChatGPT-style active readout with vertical accent bar
        if (selectedIndex in 0 until catCount) {
            val cat = chart.categories[selectedIndex]
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    chart.series.forEachIndexed { sIdx, s ->
                        val v = s.values.getOrNull(selectedIndex)?.takeIf { it.isFinite() }
                        if (v != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(3.dp)
                                        .height(30.dp)
                                        .clip(RoundedCornerShape(AgclioDesign.radii.pill))
                                        .background(seriesColors[sIdx])
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                    if (s.name.isNotBlank()) {
                                        Text(
                                            text = s.name,
                                            fontSize = 11.5.sp,
                                            color = scheme.onSurfaceVariant,
                                            maxLines = 1
                                        )
                                    }
                                    Text(
                                        text = formatNumber(v),
                                        fontSize = 19.sp,
                                        letterSpacing = (-0.3).sp,
                                        fontWeight = FontWeight.Bold,
                                        color = scheme.onSurface,
                                        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"),
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
                Text(
                    text = cat,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        } else if (showLegend) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                chart.series.forEachIndexed { idx, s ->
                    if (s.name.isNotBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(seriesColors[idx])
                            )
                            Text(
                                text = s.name,
                                fontSize = 12.sp,
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // Chart body: minimal Y-axis ticks + crisp vector Canvas
        val ticks = listOf(niceMax, niceMax * 0.5, 0.0)
        Row(
            modifier = Modifier.fillMaxWidth().height(172.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            Column(
                modifier = Modifier.width(34.dp).fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End
            ) {
                ticks.forEach { t ->
                    Text(
                        text = formatNumber(t),
                        fontSize = 11.sp,
                        color = scheme.onSurfaceVariant.copy(alpha = 0.65f),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        maxLines = 1
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .pointerInput(catCount) {
                        detectTapGestures { offset ->
                            val idx = ((offset.x / size.width.coerceAtLeast(1)) * catCount)
                                .toInt()
                                .coerceIn(0, catCount - 1)
                            selectedIndex = if (!isLineOrArea && selectedIndex == idx) -1 else idx
                        }
                    }
                    .pointerInput(catCount) {
                        detectHorizontalDragGestures(
                            onDragEnd = { },
                            onHorizontalDrag = { change, _ ->
                                val idx = ((change.position.x / size.width.coerceAtLeast(1)) * catCount)
                                    .toInt()
                                    .coerceIn(0, catCount - 1)
                                selectedIndex = idx
                            }
                        )
                    }
            ) {
                Canvas(modifier = Modifier.matchParentSize()) {
                    val showBarTopLabels = !isLineOrArea && chart.series.size == 1 && catCount <= 8
                    val topPad = if (showBarTopLabels) 20.dp.toPx() else 8.dp.toPx()
                    val plotH = (size.height - topPad).coerceAtLeast(1f)
                    val steps = 2
                    val dashEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()), 0f)
                    for (s in 0..steps) {
                        val y = topPad + plotH * (s.toFloat() / steps)
                        val isBaseline = s == steps
                        drawLine(
                            color = if (isBaseline) baselineColor else gridColor,
                            start = Offset(0f, y),
                            end = Offset(size.width, y),
                            strokeWidth = if (isBaseline) 1.dp.toPx() else 0.75.dp.toPx(),
                            pathEffect = if (isBaseline) null else dashEffect
                        )
                    }

                    val groupWidth = size.width / catCount
                    if (isLineOrArea && selectedIndex in 0 until catCount) {
                        val cx = selectedIndex * groupWidth + groupWidth / 2f
                        drawLine(
                            color = crosshairColor,
                            start = Offset(cx, topPad),
                            end = Offset(cx, topPad + plotH),
                            strokeWidth = 1.dp.toPx()
                        )
                    }

                    if (!isLineOrArea) {
                        val serCount = chart.series.size.coerceAtLeast(1)
                        val innerPadding = groupWidth * 0.16f
                        val usableGroup = (groupWidth - innerPadding * 2f).coerceAtLeast(8f)
                        val barGap = if (serCount > 1) 4.dp.toPx() else 0f
                        val maxBarW = if (serCount == 1 && catCount <= 5) 44.dp.toPx() else 34.dp.toPx()
                        val barWidth = ((usableGroup - barGap * (serCount - 1)) / serCount).coerceIn(8.dp.toPx(), maxBarW)
                        val totalBarsWidth = barWidth * serCount + barGap * (serCount - 1)
                        val cornerR = CornerRadius(7.dp.toPx(), 7.dp.toPx())

                        for (c in 0 until catCount) {
                            val groupStart = c * groupWidth + (groupWidth - totalBarsWidth) / 2f
                            val dimmed = selectedIndex != -1 && selectedIndex != c
                            for (s in 0 until serCount) {
                                val v = chart.series[s].values.getOrNull(c)?.takeIf { it.isFinite() } ?: continue
                                val fraction = (v / niceMax).toFloat().coerceIn(0f, 1f)
                                val barH = (plotH * fraction).coerceAtLeast(if (v > 0) 3.dp.toPx() else 0f)
                                if (barH <= 0f) continue
                                val left = groupStart + s * (barWidth + barGap)
                                val top = topPad + plotH - barH
                                val baseColor = seriesColors[s].copy(alpha = if (dimmed) 0.35f else 1f)
                                val barPath = Path().apply {
                                    addRoundRect(
                                        RoundRect(
                                            rect = Rect(left, top, left + barWidth, topPad + plotH),
                                            topLeft = cornerR,
                                            topRight = cornerR,
                                            bottomRight = CornerRadius.Zero,
                                            bottomLeft = CornerRadius.Zero
                                        )
                                    )
                                }
                                drawPath(path = barPath, color = baseColor)
                                if (showBarTopLabels) {
                                    val labelLayout = textMeasurer.measure(
                                        text = formatNumber(v),
                                        style = barValueLabelStyle.copy(
                                            color = barValueLabelStyle.color.copy(alpha = if (dimmed) 0.38f else 0.92f)
                                        )
                                    )
                                    val labelX = (left + (barWidth - labelLayout.size.width) / 2f)
                                        .coerceIn(0f, (size.width - labelLayout.size.width).coerceAtLeast(0f))
                                    val labelY = (top - labelLayout.size.height - 4.dp.toPx()).coerceAtLeast(0f)
                                    drawText(
                                        textLayoutResult = labelLayout,
                                        topLeft = Offset(labelX, labelY)
                                    )
                                }
                            }
                        }
                    } else {
                        val isArea = chart.chartType == A2UiChartType.AREA
                        chart.series.forEachIndexed { sIdx, ser ->
                            val color = seriesColors[sIdx]
                            val pts = mutableListOf<Pair<Int, Offset>>()
                            for (c in 0 until catCount) {
                                val v = ser.values.getOrNull(c)?.takeIf { it.isFinite() } ?: continue
                                val x = c * groupWidth + groupWidth / 2f
                                val y = topPad + plotH * (1f - (v / niceMax).toFloat().coerceIn(0f, 1f))
                                pts += c to Offset(x, y)
                            }
                            if (pts.isEmpty()) return@forEachIndexed

                            val linePath = buildMonotoneSplinePath(pts.map { it.second }, topPad, topPad + plotH)

                            if (pts.size >= 2) {
                                if (isArea) {
                                    val fillPath = Path().apply {
                                        addPath(linePath)
                                        lineTo(pts.last().second.x, topPad + plotH)
                                        lineTo(pts.first().second.x, topPad + plotH)
                                        close()
                                    }
                                    drawPath(
                                        path = fillPath,
                                        brush = Brush.verticalGradient(
                                            colors = listOf(color.copy(alpha = 0.16f), color.copy(alpha = 0.0f)),
                                            startY = topPad,
                                            endY = topPad + plotH
                                        )
                                    )
                                }
                                drawPath(
                                    path = linePath,
                                    color = color,
                                    style = Stroke(
                                        width = 2.2.dp.toPx(),
                                        cap = StrokeCap.Round,
                                        join = StrokeJoin.Round
                                    )
                                )
                            }

                            // Crisp single active dot (ChatGPT-style clean curve)
                            pts.firstOrNull { it.first == selectedIndex }?.let { (_, pt) ->
                                drawCircle(color = surfaceBg, radius = 5.5.dp.toPx(), center = pt)
                                drawCircle(color = color, radius = 3.8.dp.toPx(), center = pt)
                            }
                        }
                    }
                }
            }
        }

        // Category labels below X-axis
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 44.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            chart.categories.forEachIndexed { idx, cat ->
                val isSel = idx == selectedIndex
                Text(
                    text = cat,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isSel) scheme.onSurface else scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .weight(1f)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) {
                            selectedIndex = if (!isLineOrArea && selectedIndex == idx) -1 else idx
                        }
                )
            }
        }
    }
}

@Composable
private fun A2UiPieDonutChartView(chart: A2UiNode.BarChart) {
    val scheme = MaterialTheme.colorScheme
    val palette = chartPalette()
    val rawValues = chart.series.firstOrNull()?.values.orEmpty()
    val slices = remember(chart) {
        chart.categories.mapIndexedNotNull { idx, label ->
            val v = rawValues.getOrNull(idx)?.takeIf { it.isFinite() && it > 0.0 } ?: return@mapIndexedNotNull null
            label to v
        }
    }
    if (slices.isEmpty()) return
    val total = slices.sumOf { it.second }.coerceAtLeast(1e-9)
    val isDonut = chart.chartType == A2UiChartType.DONUT
    var selectedIdx by remember(chart) { mutableIntStateOf(-1) }

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        if (!chart.title.isNullOrBlank()) {
            Text(
                text = chart.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg)
        ) {
            Box(
                modifier = Modifier.size(132.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.matchParentSize()) {
                    val strokeW = if (isDonut) 22.dp.toPx() else size.minDimension / 2f
                    val inset = if (isDonut) strokeW / 2f + 4.dp.toPx() else 4.dp.toPx()
                    val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
                    val topLeft = Offset(inset, inset)
                    val gapDeg = if (slices.size > 1) 2.2f else 0f
                    var startAngle = -90f

                    slices.forEachIndexed { idx, (_, value) ->
                        val sweep = ((value / total) * 360.0).toFloat()
                        val drawSweep = (sweep - gapDeg).coerceAtLeast(1f)
                        val dimmed = selectedIdx != -1 && selectedIdx != idx
                        val c = palette[idx % palette.size].copy(alpha = if (dimmed) 0.35f else 1f)
                        if (isDonut) {
                            drawArc(
                                color = c,
                                startAngle = startAngle + gapDeg / 2f,
                                sweepAngle = drawSweep,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = Stroke(
                                    width = if (selectedIdx == idx) strokeW + 3.dp.toPx() else strokeW,
                                    cap = StrokeCap.Butt
                                )
                            )
                        } else {
                            drawArc(
                                color = c,
                                startAngle = startAngle,
                                sweepAngle = sweep,
                                useCenter = true,
                                topLeft = topLeft,
                                size = arcSize
                            )
                        }
                        startAngle += sweep
                    }
                }
                if (isDonut) {
                    val active = slices.getOrNull(selectedIdx)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = if (active != null) "${((active.second / total) * 100).roundToInt()}%" else formatNumber(total),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = scheme.onSurface
                        )
                        Text(
                            text = active?.first ?: "总计",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp)
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                slices.forEachIndexed { idx, (label, value) ->
                    val pct = ((value / total) * 100.0).roundToInt()
                    val isSel = idx == selectedIdx
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                            .background(if (isSel) scheme.surfaceVariant.copy(alpha = 0.35f) else Color.Transparent)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) { selectedIdx = if (selectedIdx == idx) -1 else idx }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(palette[idx % palette.size])
                            )
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                                color = scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "${formatNumber(value)} ($pct%)",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

private val LIGHTWEIGHT_CALLOUT_TITLES = setOf("说明", "备注", "注", "提示", "note", "notes", "caption", "disclaimer")

@Composable
private fun A2UiCalloutView(callout: A2UiNode.Callout) {
    val scheme = MaterialTheme.colorScheme
    val normalizedTitle = callout.title?.trim().orEmpty()
    val isLightweightFootnote = (callout.tone == A2UiTone.DEFAULT || callout.tone == A2UiTone.INFO) &&
        (normalizedTitle.isEmpty() || normalizedTitle.lowercase() in LIGHTWEIGHT_CALLOUT_TITLES)
    if (isLightweightFootnote) {
        Text(
            text = callout.text,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = scheme.onSurfaceVariant.copy(alpha = 0.8f),
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp)
        )
        return
    }
    val fg = toneAccentColor(callout.tone)
    val bg = toneContainerColor(callout.tone)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(bg)
            .padding(AgclioDesign.spacing.md),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
    ) {
        Icon(
            imageVector = toneIcon(callout.tone),
            contentDescription = null,
            tint = fg,
            modifier = Modifier.padding(top = 1.dp).size(18.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (normalizedTitle.isNotEmpty()) {
                Text(
                    text = normalizedTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface
                )
            }
            Text(
                text = callout.text,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurface
            )
        }
    }
}

@Composable
private fun A2UiKeyValueView(items: List<Pair<String, String>>) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        items.forEachIndexed { idx, (k, v) ->
            if (idx > 0) DsHairlineDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Text(
                    text = k,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.weight(0.4f)
                )
                Spacer(Modifier.width(AgclioDesign.spacing.sm))
                Text(
                    text = v,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(0.6f)
                )
            }
        }
    }
}

/** Structured cells are literal data, rendered with the same scrollable table as chat. */
@Composable
private fun A2UiTableView(node: A2UiNode.Table) {
    val columnCount = maxOf(node.columns.size, node.rows.maxOfOrNull { it.size } ?: 0)
    if (columnCount == 0) return
    Column(modifier = Modifier.fillMaxWidth()) {
        MarkdownTableView(
            table = MarkdownBlock.Table(
                headers = node.columns,
                rows = node.rows,
                // 结构化内容多为文本（路径、结论）；右对齐会把长串挤成乱码，统一左对齐更易读。
                alignments = List(columnCount) { TableAlignment.LEFT }
            ),
            literalCells = true
        )
        node.caption?.takeIf { it.isNotBlank() }?.let { caption ->
            Spacer(Modifier.height(AgclioDesign.spacing.xs))
            Text(
                text = caption,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun A2UiCompareView(node: A2UiNode.Compare) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)) {
        node.items.forEach { item ->
            Text(
                text = item.label,
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg),
            ) {
                Text(
                    text = item.before,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.after,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = AppColors.success,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            item.delta?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun A2UiDiffView(node: A2UiNode.Diff) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        node.items.forEach { item ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "+${item.added}",
                    style = MaterialTheme.typography.labelSmall,
                    color = AppColors.success,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "−${item.removed}",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.error,
                )
            }
            Row(modifier = Modifier.fillMaxWidth().height(6.dp)) {
                Box(
                    Modifier
                        .weight(item.added.toFloat().coerceAtLeast(0.05f))
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(3.dp))
                        .background(AppColors.success.copy(alpha = 0.75f))
                )
                Spacer(Modifier.width(2.dp))
                Box(
                    Modifier
                        .weight(item.removed.toFloat().coerceAtLeast(0.05f))
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(3.dp))
                        .background(scheme.error.copy(alpha = 0.55f))
                )
            }
        }
    }
}

@Composable
private fun A2UiTimelineView(node: A2UiNode.Timeline) {
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        node.items.forEach { item ->
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    Modifier
                        .padding(top = 5.dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(scheme.onSurfaceVariant)
                )
                Spacer(Modifier.width(AgclioDesign.spacing.sm))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    item.meta?.let {
                        Text(it, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                }
                item.status?.let {
                    Spacer(Modifier.width(AgclioDesign.spacing.sm))
                    Text(it, style = MaterialTheme.typography.labelSmall, color = AppColors.success)
                }
            }
        }
    }
}

@Composable
private fun A2UiGaugeView(node: A2UiNode.Gauge) {
    val scheme = MaterialTheme.colorScheme
    val fraction = (if (node.value > 1.0) node.value / 100.0 else node.value).coerceIn(0.0, 1.0).toFloat()
    val tint = when (node.tone) {
        A2UiTone.SUCCESS -> AppColors.success
        A2UiTone.WARNING -> AppColors.warning
        A2UiTone.ERROR -> AppColors.danger
        A2UiTone.INFO -> scheme.primary
        else -> scheme.primary
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(76.dp)) {
                val stroke = 7.dp.toPx()
                drawArc(
                    color = scheme.surfaceVariant,
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                drawArc(
                    color = tint,
                    startAngle = -90f,
                    sweepAngle = 360f * fraction,
                    useCenter = false,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
            Text(
                text = "${(fraction * 100).roundToInt()}%",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(node.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            node.caption?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun A2UiStepsView(node: A2UiNode.Steps) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        node.items.forEach { step ->
            val done = step.state == "done"
            val current = step.state == "current"
            val fill = when {
                done -> AppColors.success
                current -> scheme.primary
                else -> scheme.surfaceVariant
            }
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(fill),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        done -> Icon(
                            imageVector = DsRoundedIcons.Check,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp),
                        )
                        current -> Box(
                            Modifier.size(8.dp).clip(CircleShape).background(Color.White)
                        )
                        else -> Unit
                    }
                }
                Text(
                    text = step.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (done || current) scheme.onSurface else scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun A2UiHeatmapView(node: A2UiNode.Heatmap) {
    val scheme = MaterialTheme.colorScheme
    val max = node.values.maxOrNull()?.takeIf { it > 0.0 } ?: 1.0
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        node.values.chunked(node.columns.coerceAtLeast(1)).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                row.forEach { value ->
                    val ratio = (value / max).coerceIn(0.0, 1.0).toFloat()
                    Box(
                        Modifier
                            .size(12.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(
                                if (ratio <= 0f) scheme.surfaceVariant
                                else scheme.primary.copy(alpha = 0.15f + 0.85f * ratio)
                            )
                    )
                }
            }
        }
        node.caption?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
        }
    }
}

/**
 * One shared entrance for every structured card: fade plus a 12dp rise, once, honoring the
 * app's reduced-motion policy. Nothing animates on later recompositions.
 */
@Composable
private fun A2UiCardEnter(content: @Composable () -> Unit) {
    val reduced = AgclioDesign.reducedMotion
    val progress = remember { Animatable(if (reduced) 1f else 0f) }
    val rise = AgclioDesign.spacing.md
    LaunchedEffect(reduced) {
        if (reduced) {
            progress.snapTo(1f)
        } else if (progress.value < 1f) {
            progress.animateTo(1f, animationSpec = AppMotion.standardTween())
        }
    }
    Box(
        Modifier.graphicsLayer {
            val fraction = if (reduced) 1f else progress.value
            alpha = fraction
            translationY = (1f - fraction) * rise.toPx()
        }
    ) { content() }
}

@Composable
private fun A2UiTextView(node: A2UiNode.TextBlock, resolvedText: String = node.text) {
    val scheme = MaterialTheme.colorScheme
    val isCode = node.style == "code" || node.style == "mono"
    val isMuted = node.style == "muted" || node.style == "caption" || node.style == "subtitle"
    val style = when (node.style) {
        "h1" -> MaterialTheme.typography.titleLarge
        "h2" -> MaterialTheme.typography.titleMedium
        "h3", "heading" -> MaterialTheme.typography.titleSmall
        else -> if (isMuted) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium
    }
    val weight = when (node.style) {
        "h1", "h2", "h3", "heading", "strong", "bold" -> FontWeight.SemiBold
        else -> FontWeight.Normal
    }
    Text(
        text = resolvedText,
        style = style,
        fontFamily = if (isCode) FontFamily.Monospace else null,
        fontWeight = weight,
        color = if (isMuted) scheme.onSurfaceVariant else scheme.onSurface
    )
}

@Composable
private fun toneForegroundColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> MaterialTheme.colorScheme.onSurface
    A2UiTone.SUCCESS -> AppColors.success
    A2UiTone.INFO -> AppColors.info
    A2UiTone.WARNING -> AppColors.warning
    A2UiTone.ERROR -> AppColors.danger
}

@Composable
private fun toneAccentColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> MaterialTheme.colorScheme.primary
    A2UiTone.SUCCESS -> AppColors.success
    A2UiTone.INFO -> AppColors.info
    A2UiTone.WARNING -> AppColors.warning
    A2UiTone.ERROR -> AppColors.danger
}

@Composable
private fun toneContainerColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
    A2UiTone.SUCCESS -> AppColors.successContainer
    A2UiTone.INFO -> AppColors.infoContainer
    A2UiTone.WARNING -> AppColors.warningContainer
    A2UiTone.ERROR -> AppColors.dangerContainer
}

private fun toneIcon(tone: A2UiTone): ImageVector = when (tone) {
    A2UiTone.SUCCESS -> DsRoundedIcons.Success
    A2UiTone.ERROR -> DsRoundedIcons.Error
    A2UiTone.WARNING -> DsRoundedIcons.Warning
    A2UiTone.INFO -> DsRoundedIcons.About
    A2UiTone.DEFAULT -> DsRoundedIcons.About
}

/** Maps official A2UI / Material Symbols / Lucide icon names to Agclio's hollow-stroke icon set. */
internal fun resolveA2UiIcon(rawName: String): ImageVector {
    val key = rawName.trim().lowercase().replace("_", "").replace("-", "").replace(" ", "")
    return when (key) {
        "check", "done", "checkmark" -> DsRoundedIcons.Check
        "checkcircle", "success", "verified", "taskalt" -> DsRoundedIcons.Success
        "close", "cancel", "clear", "x" -> DsRoundedIcons.Close
        "error", "erroroutline", "dangerous", "fail", "failed" -> DsRoundedIcons.Error
        "warning", "warningamber", "alert", "alerttriangle", "reportproblem" -> DsRoundedIcons.Warning
        "info", "infooutline", "about", "help", "helpoutline" -> DsRoundedIcons.About
        "search", "find", "magnifyingglass" -> DsRoundedIcons.Search
        "settings", "cog", "gear", "tune" -> DsRoundedIcons.Settings
        "home", "house" -> DsRoundedIcons.Home
        "account", "accountcircle", "person", "user", "profile" -> DsRoundedIcons.Account
        "chat", "message", "comment", "forum" -> DsRoundedIcons.Chat
        "code", "developer", "brackets" -> DsRoundedIcons.Code
        "terminal", "console", "shell", "cli" -> DsRoundedIcons.Terminal
        "folder", "directory" -> DsRoundedIcons.Folder
        "folderopen" -> DsRoundedIcons.FolderOpen
        "file", "document", "description", "article", "note" -> DsRoundedIcons.File
        "link", "url", "chain" -> DsRoundedIcons.Link
        "openinnew", "external", "externallink", "launch" -> DsRoundedIcons.External
        "lock", "locked", "private" -> DsRoundedIcons.Lock
        "unlock", "lockopen", "public" -> DsRoundedIcons.Unlock
        "security", "shield", "verifieduser" -> DsRoundedIcons.Security
        "play", "playarrow", "start", "run" -> DsRoundedIcons.Play
        "stop", "square" -> DsRoundedIcons.Stop
        "refresh", "reload", "sync", "autorenew" -> DsRoundedIcons.Refresh
        "download", "filedownload" -> DsRoundedIcons.Download
        "upload", "fileupload" -> DsRoundedIcons.Upload
        "share", "iosshare" -> DsRoundedIcons.Share
        "save", "bookmark" -> DsRoundedIcons.Save
        "history", "clock", "schedule", "time" -> DsRoundedIcons.History
        "pin", "pushpin", "locationon", "place", "map" -> DsRoundedIcons.Pin
        "archive", "inbox" -> DsRoundedIcons.Archive
        "edit", "pencil", "create" -> DsRoundedIcons.Edit
        "delete", "trash", "removebin" -> DsRoundedIcons.Delete
        "copy", "contentcopy" -> DsRoundedIcons.Copy
        "add", "plus" -> DsRoundedIcons.Add
        "remove", "minus" -> DsRoundedIcons.Remove
        "send", "arrowupward", "arrowup" -> DsRoundedIcons.Send
        "arrowdown", "arrowdownward" -> DsRoundedIcons.ArrowDown
        "arrowback", "back", "chevronleft" -> DsRoundedIcons.Back
        "arrowforward", "forward", "chevronright" -> DsRoundedIcons.Forward
        "cloud", "weather" -> DsRoundedIcons.Cloud
        "server", "database", "storage", "dns" -> DsRoundedIcons.Server
        "device", "phone", "smartphone", "mobile" -> DsRoundedIcons.Device
        "network", "wifi", "signal" -> DsRoundedIcons.Network
        "notifications", "bell", "alarm" -> DsRoundedIcons.Notifications
        "camera", "photocamera" -> DsRoundedIcons.Camera
        "image", "photo", "gallery" -> DsRoundedIcons.Image
        "mic", "microphone", "audio" -> DsRoundedIcons.Mic
        "wallet", "payment", "creditcard", "attachmoney", "money" -> DsRoundedIcons.Wallet
        "agent", "sparkle", "sparkles", "autoawesome", "star", "ai", "smarttoy" -> DsRoundedIcons.Agent
        "book", "books", "skills", "menubook", "school" -> DsRoundedIcons.Skills
        "memory", "brain", "psychology" -> DsRoundedIcons.Memory
        "branch", "gitbranch", "merge" -> DsRoundedIcons.Branch
        "diff", "compare" -> DsRoundedIcons.Diff
        "grid", "dashboard", "apps" -> DsRoundedIcons.Grid
        "list", "menu", "formatlistbulleted" -> DsRoundedIcons.List
        "sort", "filter", "filterlist" -> DsRoundedIcons.Sort
        "eye", "visibility", "preview" -> DsRoundedIcons.Eye
        "eyeoff", "visibilityoff" -> DsRoundedIcons.EyeOff
        "theme", "darkmode", "moon", "nightlight" -> DsRoundedIcons.Theme
        "appearance", "palette", "sliders" -> DsRoundedIcons.Appearance
        "model", "cube", "box", "deployedcode" -> DsRoundedIcons.Model
        "mcp", "plug", "extension", "puzzle" -> DsRoundedIcons.Mcp
        else -> DsRoundedIcons.Agent
    }
}

private fun formatFraction(value: Double, max: Double): String =
    "${formatNumber(value)}/${formatNumber(max)}"

private fun formatNumber(value: Double): String {
    val rounded = value.toLong()
    return if (kotlin.math.abs(value - rounded.toDouble()) < 1e-6) {
        rounded.toString()
    } else {
        "%.1f".format(java.util.Locale.US, value)
    }
}

private fun computeNiceCeiling(raw: Double): Double {
    if (raw <= 4.0) return ceil(raw).coerceAtLeast(4.0)
    val exp = kotlin.math.floor(kotlin.math.log10(raw))
    val base = Math.pow(10.0, exp)
    val norm = raw / base
    val nice = when {
        norm <= 1.2 -> 1.2
        norm <= 1.6 -> 1.6
        norm <= 2.0 -> 2.0
        norm <= 2.4 -> 2.4
        norm <= 3.0 -> 3.0
        norm <= 4.0 -> 4.0
        norm <= 6.0 -> 6.0
        norm <= 8.0 -> 8.0
        else -> 10.0
    }
    return nice * base
}

/** Fritsch-Carlson monotone cubic spline for smooth, overshoot-free line/area charts. */
private fun buildMonotoneSplinePath(pts: List<Offset>, minY: Float, maxY: Float): Path {
    val path = Path()
    if (pts.isEmpty()) return path
    path.moveTo(pts.first().x, pts.first().y)
    val n = pts.size
    if (n == 2) {
        path.lineTo(pts[1].x, pts[1].y)
        return path
    }
    val dx = FloatArray(n - 1) { i -> (pts[i + 1].x - pts[i].x).coerceAtLeast(1e-3f) }
    val slope = FloatArray(n - 1) { i -> (pts[i + 1].y - pts[i].y) / dx[i] }
    val tangent = FloatArray(n)
    tangent[0] = slope[0]
    tangent[n - 1] = slope[n - 2]
    for (i in 1 until n - 1) {
        val sPrev = slope[i - 1]
        val sNext = slope[i]
        tangent[i] = if (sPrev * sNext <= 0f) 0f else (sPrev + sNext) * 0.5f
    }
    for (i in 0 until n - 1) {
        val m = slope[i]
        if (kotlin.math.abs(m) < 1e-6f) {
            tangent[i] = 0f
            tangent[i + 1] = 0f
        } else {
            val a = tangent[i] / m
            val b = tangent[i + 1] / m
            val h = kotlin.math.hypot(a.toDouble(), b.toDouble()).toFloat()
            if (h > 3f) {
                val scale = 3f / h
                tangent[i] = scale * a * m
                tangent[i + 1] = scale * b * m
            }
        }
    }
    for (i in 0 until n - 1) {
        val p0 = pts[i]
        val p1 = pts[i + 1]
        val step = dx[i] / 3f
        val c1y = (p0.y + tangent[i] * step).coerceIn(minY, maxY)
        val c2y = (p1.y - tangent[i + 1] * step).coerceIn(minY, maxY)
        path.cubicTo(p0.x + step, c1y, p1.x - step, c2y, p1.x, p1.y)
    }
    return path
}
