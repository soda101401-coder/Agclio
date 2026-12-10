package ai.antigem.ui.components

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource

import ai.antigem.data.render.A2UiRendererMode
import ai.antigem.data.render.RenderBundle
import ai.antigem.theme.AntiGemDesign
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.platform.LocalContext
import kotlinx.serialization.json.booleanOrNull
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsRoundedIcons
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.ceil
import kotlin.math.max

/**
 * Native Jetpack Compose renderer for `a2ui` fenced blocks.
 *
 * Accepts both:
 * 1. Compact declarative card JSON (`{ "title": ..., "subtitle": ..., "blocks": [...] }`) for
 *    low-token, high-reliability generation across heterogeneous CLIs (Codex, Claude, OpenCode, Paseo, etc.).
 * 2. Official A2UI v1.0 declarative surface/component JSON (`createSurface` / `updateComponents` /
 *    `updateDataModel`, as JSON object, JSON array, or JSONL) with JSON Pointer (`path`) data binding.
 *
 * No executable code is ever evaluated — all rendering uses Agclio's native Compose component catalog.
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

data class A2UiDocument(
    val surfaceId: String = "default",
    val title: String? = null,
    val subtitle: String? = null,
    val blocks: List<A2UiNode> = emptyList()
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
        val series: List<BarSeries>
    ) : A2UiNode()

    data class Callout(
        val tone: A2UiTone,
        val title: String? = null,
        val text: String
    ) : A2UiNode()

    data class KeyValue(val items: List<Pair<String, String>>) : A2UiNode()
    data class TextBlock(val text: String, val style: String = "body") : A2UiNode()
    data object Divider : A2UiNode()

    // Official A2UI v1.0 Basic Catalog interactive & layout nodes
    data class RowGroup(val children: List<A2UiNode>) : A2UiNode()
    data class ButtonBlock(
        val id: String,
        val label: String,
        val primary: Boolean = false,
        val actionName: String = "click"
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
                val buttonChildren = childObjs.filter {
                    (it.str("component") ?: it.str("type")).equals("button", ignoreCase = true)
                }
                if (metricChildren.isNotEmpty() && metricChildren.size == childObjs.size) {
                    val items = metricChildren.mapNotNull { parseMetricItem(it, dataModel) }
                    if (items.isNotEmpty()) nodes += A2UiNode.Metrics(items)
                } else if (buttonChildren.isNotEmpty() && buttonChildren.size == childObjs.size) {
                    val btns = buttonChildren.mapNotNull { parseOfficialBasicNode(it, byId, dataModel) }
                    if (btns.isNotEmpty()) nodes += A2UiNode.RowGroup(btns)
                } else {
                    childObjs.forEach { walk(it) }
                }
            }
            "text" -> {
                val text = resolveString(comp["text"] ?: comp["value"], dataModel)
                val variant = (comp.str("variant") ?: comp.str("usageHint") ?: comp.str("style")).orEmpty().lowercase()
                if (!text.isNullOrBlank()) {
                    if (docTitle == null && (variant == "h1" || variant == "h2" || variant == "h3" || variant == "title")) {
                        docTitle = text
                    } else if (docSubtitle == null && docTitle != null && nodes.isEmpty() && (variant == "caption" || variant == "subtitle")) {
                        docSubtitle = text
                    } else {
                        nodes += A2UiNode.TextBlock(text = text, style = variant.ifBlank { "body" })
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
    return A2UiDocument(surfaceId = surfaceId, title = docTitle, subtitle = docSubtitle, blocks = nodes)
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
        "bar_chart", "barchart", "chart" -> parseBarChart(obj, dataModel)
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
        "text", "paragraph", "note" -> {
            val text = resolveString(obj["text"] ?: obj["value"], dataModel) ?: return null
            val style = (obj.str("style") ?: obj.str("variant") ?: obj.str("tone") ?: "body").lowercase()
            A2UiNode.TextBlock(text = text, style = style)
        }
        "divider", "separator", "hr" -> A2UiNode.Divider
        else -> null
    }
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

private fun parseBarChart(obj: JsonObject, dataModel: JsonObject): A2UiNode.BarChart? {
    val title = resolveString(obj["title"], dataModel)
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
    // Format D: items = [{ "label": "Codex", "value": 8 }, ...]
    else if (obj["items"] is JsonArray) {
        val itemLabels = mutableListOf<String>()
        val itemVals = mutableListOf<Double>()
        for (el in obj["items"]!!.jsonArray) {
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
                series = listOf(BarSeries(name = "", values = itemVals))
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
    return A2UiNode.BarChart(title = title, categories = resolvedCategories, series = seriesList)
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

private fun extractBindPath(el: JsonElement?): String? {
    val obj = el as? JsonObject ?: return null
    return obj.str("@path") ?: obj.str("path")
}

private fun parseOfficialBasicNode(
    comp: JsonObject,
    byId: Map<String, JsonObject>,
    dataModel: JsonObject
): A2UiNode? {
    val kind = (comp.str("component") ?: comp.str("type")).orEmpty().lowercase()
    val id = comp.str("id") ?: kind
    return when (kind) {
        "button" -> {
            val childText = comp.str("child")?.let { byId[it] }?.let { c ->
                resolveString(c["text"] ?: c["label"], dataModel)
            }
            val label = childText ?: resolveString(comp["label"] ?: comp["text"], dataModel) ?: "确定"
            val primary = (comp["primary"] as? JsonPrimitive)?.booleanOrNull == true ||
                comp.str("variant").equals("primary", ignoreCase = true)
            val act = comp["action"]
            val actionName = when (act) {
                is JsonPrimitive -> act.contentOrNull
                is JsonObject -> act.str("name") ?: act.str("event")
                else -> null
            } ?: id
            A2UiNode.ButtonBlock(id = id, label = label, primary = primary, actionName = actionName)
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
        "checkbox", "check_box", "switch", "toggle" -> {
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

// ================================================================================================
// Native Compose Rendering
// ================================================================================================

@Composable
fun A2UiBlockView(
    json: String,
    complete: Boolean,
    modifier: Modifier = Modifier
) {
    if (!complete) {
        Surface(
            modifier = modifier.fillMaxWidth().padding(vertical = AntiGemDesign.spacing.xs),
            shape = RoundedCornerShape(AntiGemDesign.radii.lg),
            color = AppColors.card,
            border = BorderStroke(AntiGemDesign.borders.thin, AppColors.border)
        ) {
            Box(Modifier.padding(AntiGemDesign.spacing.md)) {
                DsLoadingRow(label = stringResource(R.string.a2ui_loading))
            }
        }
        return
    }

    val rendererMode by RenderBundle.a2uiRendererMode.collectAsState()
    val compact = remember(json) {
        runCatching { a2uiJson.parseToJsonElement(json.trim()) as? JsonObject }.getOrNull()
            ?.let(::unwrapA2UiEnvelope)?.containsKey("blocks") == true
    }
    if (rendererMode == A2UiRendererMode.WEBUI && !compact) {
        A2UiWebSurfaceCard(json = json, modifier = modifier)
        return
    }

    val parseResult = remember(json) { parseA2UiDocumentDetailed(json) }
    val document = parseResult.document
    if (document == null) {
        Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.xs)
        ) {
            parseResult.error?.let { err ->
                Text(
                    text = stringResource(R.string.a2ui_native_fallback, err),
                    style = MaterialTheme.typography.labelSmall,
                    color = AppColors.textSecondary,
                    modifier = Modifier.padding(horizontal = AntiGemDesign.spacing.xs)
                )
            }
            CodeBlock(code = json, language = "a2ui")
        }
        return
    }

    val context = LocalContext.current
    val actionHandler = LocalA2UiActionHandler.current
    var showRaw by remember(json) { mutableStateOf(false) }
    val formValues = remember(json) { mutableStateMapOf<String, Any>() }
    var lastActionNote by remember(json) { mutableStateOf<String?>(null) }

    val dispatchNativeAction: (String) -> Unit = { actionName ->
        fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
        val entries = formValues.entries.joinToString(",") { (k, v) ->
            val vJson = when (v) {
                is Boolean, is Number -> v.toString()
                is List<*> -> v.joinToString(",", "[", "]") { "\"${esc(it.toString())}\"" }
                else -> "\"${esc(v.toString())}\""
            }
            "\"${esc(k)}\":$vJson"
        }
        val payload = "{\"renderer_to_agent\":{\"userAction\":{\"surfaceId\":\"${esc(document.surfaceId)}\",\"name\":\"${esc(actionName)}\",\"dataModel\":{$entries}}}}"
        lastActionNote = if (actionHandler != null) context.getString(R.string.a2ui_native_sent, actionName) else context.getString(R.string.a2ui_native_captured, actionName)
        if (actionHandler != null) {
            actionHandler.invoke(payload)
        } else {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("A2UI Action", payload))
            Toast.makeText(context, context.getString(R.string.a2ui_native_copied), Toast.LENGTH_SHORT).show()
        }
    }

    Surface(
        modifier = modifier.fillMaxWidth().padding(vertical = AntiGemDesign.spacing.xs),
        shape = RoundedCornerShape(AntiGemDesign.radii.lg),
        color = AppColors.card,
        border = BorderStroke(AntiGemDesign.borders.thin, AppColors.border)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
        ) {
            // Header row (title/subtitle + engine pill + subtle raw JSON toggle)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (!document.title.isNullOrBlank()) {
                            Text(
                                text = document.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = AppColors.onBackground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                        ) {
                            Text(
                                text = stringResource(R.string.a2ui_native_badge),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    if (!document.subtitle.isNullOrBlank()) {
                        Text(
                            text = document.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = AppColors.textSecondary
                        )
                    }
                }
                DsIconButton(
                    icon = if (showRaw) DsRoundedIcons.Eye else DsRoundedIcons.Code,
                    label = stringResource(if (showRaw) R.string.a2ui_view_surface else R.string.a2ui_view_json),
                    onClick = { showRaw = !showRaw },
                    modifier = Modifier.size(32.dp)
                )
            }

            if (showRaw) {
                CodeBlock(code = json, language = "json", modifier = Modifier.fillMaxWidth())
            } else {
                document.blocks.forEach { node ->
                    A2UiNodeView(node, formValues, dispatchNativeAction)
                }
                lastActionNote?.let { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.labelSmall,
                        color = AppColors.textSecondary
                    )
                }
            }
        }
    }
}

@Composable
private fun A2UiNodeView(
    node: A2UiNode,
    formValues: MutableMap<String, Any>,
    onAction: (String) -> Unit
) {
    when (node) {
        is A2UiNode.Metrics -> A2UiMetricsRow(node.items)
        is A2UiNode.ProgressList -> A2UiProgressListView(node.items)
        is A2UiNode.StatusList -> A2UiStatusListView(node.items)
        is A2UiNode.BarChart -> A2UiBarChartView(node)
        is A2UiNode.Callout -> A2UiCalloutView(node)
        is A2UiNode.KeyValue -> A2UiKeyValueView(node.items)
        is A2UiNode.TextBlock -> A2UiTextView(node)
        A2UiNode.Divider -> DsHairlineDivider()
        is A2UiNode.RowGroup -> {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                node.children.forEach { child ->
                    A2UiNodeView(child, formValues, onAction)
                }
            }
        }
        is A2UiNode.ButtonBlock -> {
            if (node.primary) {
                Button(onClick = { onAction(node.actionName) }) {
                    Text(node.label)
                }
            } else {
                OutlinedButton(onClick = { onAction(node.actionName) }) {
                    Text(node.label)
                }
            }
        }
        is A2UiNode.TextFieldBlock -> {
            val key = node.bindPath ?: node.id
            var value by remember(node.id, node.initialValue) {
                mutableStateOf(node.initialValue).also { formValues[key] = node.initialValue }
            }
            OutlinedTextField(
                value = value,
                onValueChange = {
                    value = it
                    formValues[key] = it
                },
                label = node.label?.let { lbl -> { Text(lbl) } },
                placeholder = node.placeholder?.let { ph -> { Text(ph) } },
                singleLine = !node.multiline,
                minLines = if (node.multiline) 3 else 1,
                modifier = Modifier.fillMaxWidth()
            )
        }
        is A2UiNode.CheckBoxBlock -> {
            val key = node.bindPath ?: node.id
            var checked by remember(node.id, node.initialChecked) {
                mutableStateOf(node.initialChecked).also { formValues[key] = node.initialChecked }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AntiGemDesign.radii.sm))
                    .clickable {
                        checked = !checked
                        formValues[key] = checked
                    }
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = {
                        checked = it
                        formValues[key] = it
                    }
                )
                Text(
                    text = node.label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = AppColors.onBackground
                )
            }
        }
        is A2UiNode.SliderBlock -> {
            val key = node.bindPath ?: node.id
            var current by remember(node.id, node.initialValue) {
                mutableFloatStateOf(node.initialValue.toFloat()).also { formValues[key] = node.initialValue }
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = node.label.orEmpty(),
                        style = MaterialTheme.typography.labelMedium,
                        color = AppColors.textSecondary
                    )
                    Text(
                        text = if (current == current.toInt().toFloat()) current.toInt().toString() else "%.1f".format(current),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = AppColors.onBackground
                    )
                }
                Slider(
                    value = current.coerceIn(node.min.toFloat(), node.max.toFloat()),
                    onValueChange = {
                        current = it
                        formValues[key] = it.toDouble()
                    },
                    valueRange = node.min.toFloat()..node.max.toFloat(),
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
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!node.label.isNullOrBlank()) {
                    Text(
                        text = node.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = AppColors.textSecondary
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    node.options.forEach { opt ->
                        val isSelected = opt.value in selected
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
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
                                color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
        is A2UiNode.TabsBlock -> {
            var activeIdx by remember(node.id) { mutableIntStateOf(0) }
            Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    node.tabs.forEachIndexed { idx, tab ->
                        val active = idx == activeIdx
                        Surface(
                            shape = RoundedCornerShape(AntiGemDesign.radii.sm),
                            color = if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                            modifier = Modifier.clickable { activeIdx = idx }
                        ) {
                            Text(
                                text = tab.title,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else AppColors.textSecondary,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
                node.tabs.getOrNull(activeIdx)?.children?.forEach { child ->
                    A2UiNodeView(child, formValues, onAction)
                }
            }
        }
    }
}

@Composable
private fun A2UiMetricsRow(items: List<MetricItem>) {
    val rows = remember(items) { items.chunked(4) }
    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
        rows.forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
            ) {
                rowItems.forEach { item ->
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = AppColors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = item.value,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = toneForegroundColor(item.tone),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!item.caption.isNullOrBlank()) {
                            Text(
                                text = item.caption,
                                style = MaterialTheme.typography.labelSmall,
                                color = AppColors.textTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun A2UiProgressListView(items: List<ProgressItem>) {
    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)) {
        items.forEach { item ->
            val ratio = (item.value / item.max).toFloat().coerceIn(0f, 1f)
            val rightText = item.displayText ?: formatFraction(item.value, item.max)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
            ) {
                Text(
                    text = item.label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = AppColors.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(0.32f)
                )
                Box(
                    modifier = Modifier
                        .weight(0.48f)
                        .height(8.dp)
                        .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
                        .background(AppColors.fill)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(ratio)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
                            .background(toneAccentColor(item.tone))
                    )
                }
                Text(
                    text = rightText,
                    style = MaterialTheme.typography.bodySmall,
                    color = AppColors.textSecondary,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.weight(0.20f)
                )
            }
        }
    }
}

@Composable
private fun A2UiStatusListView(items: List<StatusItem>) {
    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
        items.forEach { item ->
            val fg = toneAccentColor(item.status)
            val bg = toneContainerColor(item.status)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(bg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = toneIcon(item.status),
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(14.dp)
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
                    ) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = AppColors.onBackground,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (!item.badge.isNullOrBlank()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
                                    .background(bg)
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = item.badge,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = fg,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    if (!item.detail.isNullOrBlank()) {
                        Text(
                            text = item.detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = AppColors.textSecondary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun A2UiBarChartView(chart: A2UiNode.BarChart) {
    val palette = listOf(
        AppColors.info,
        AppColors.success,
        AppColors.warning,
        AppColors.accentIndigo,
        AppColors.accentTeal,
        AppColors.accentPink
    )
    val seriesColors = chart.series.mapIndexed { idx, s ->
        s.tone?.let { toneAccentColor(it) } ?: palette[idx % palette.size]
    }
    val rawMax = chart.series.asSequence().flatMap { it.values.asSequence() }.filter { it.isFinite() }.maxOrNull() ?: 1.0
    val niceMax = computeNiceCeiling(max(rawMax, 1.0))
    val gridColor = AppColors.border
    val showLegend = chart.series.any { it.name.isNotBlank() }

    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
        if (!chart.title.isNullOrBlank()) {
            Text(
                text = chart.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = AppColors.onBackground
            )
        }
        if (showLegend) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.lg),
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
                                    .width(4.dp)
                                    .height(14.dp)
                                    .clip(RoundedCornerShape(AntiGemDesign.radii.pill))
                                    .background(seriesColors[idx])
                            )
                            Text(
                                text = s.name,
                                style = MaterialTheme.typography.labelMedium,
                                color = AppColors.textSecondary
                            )
                        }
                    }
                }
            }
        }

        // Chart body: Y-axis ticks + Canvas bars
        val ticks = listOf(niceMax, niceMax * 0.75, niceMax * 0.5, niceMax * 0.25, 0.0)
        Row(
            modifier = Modifier.fillMaxWidth().height(168.dp),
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
                        style = MaterialTheme.typography.labelSmall,
                        color = AppColors.textTertiary,
                        maxLines = 1
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    // Gridlines + bars
                    Canvas(modifier = Modifier.matchParentSize()) {
                        val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
                        val steps = 4
                        for (s in 0..steps) {
                            val y = size.height * (s.toFloat() / steps)
                            drawLine(
                                color = gridColor,
                                start = Offset(0f, y),
                                end = Offset(size.width, y),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = if (s == steps) null else dash
                            )
                        }
                        val catCount = chart.categories.size.coerceAtLeast(1)
                        val serCount = chart.series.size.coerceAtLeast(1)
                        val groupWidth = size.width / catCount
                        val innerPadding = groupWidth * 0.16f
                        val usableGroup = (groupWidth - innerPadding * 2f).coerceAtLeast(8f)
                        val barGap = if (serCount > 1) 4.dp.toPx() else 0f
                        val barWidth = ((usableGroup - barGap * (serCount - 1)) / serCount).coerceIn(8.dp.toPx(), 40.dp.toPx())
                        val totalBarsWidth = barWidth * serCount + barGap * (serCount - 1)

                        for (c in 0 until catCount) {
                            val groupStart = c * groupWidth + (groupWidth - totalBarsWidth) / 2f
                            for (s in 0 until serCount) {
                                val v = chart.series[s].values.getOrNull(c)?.takeIf { it.isFinite() } ?: continue
                                val fraction = (v / niceMax).toFloat().coerceIn(0f, 1f)
                                val barH = (size.height * fraction).coerceAtLeast(if (v > 0) 3.dp.toPx() else 0f)
                                val left = groupStart + s * (barWidth + barGap)
                                val top = size.height - barH
                                val radius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                                drawRoundRect(
                                    color = seriesColors[s],
                                    topLeft = Offset(left, top),
                                    size = Size(barWidth, barH),
                                    cornerRadius = radius
                                )
                            }
                        }
                    }
                }
            }
        }

        // Category & value summary row below chart
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 42.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            chart.categories.forEachIndexed { idx, cat ->
                val valSummary = chart.series.mapNotNull { it.values.getOrNull(idx) }
                    .joinToString(" / ") { if (it.isFinite()) formatNumber(it) else "–" }
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = cat,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = AppColors.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                    Text(
                        text = valSummary,
                        style = MaterialTheme.typography.labelSmall,
                        color = AppColors.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun A2UiCalloutView(callout: A2UiNode.Callout) {
    val fg = toneAccentColor(callout.tone)
    val bg = toneContainerColor(callout.tone)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AntiGemDesign.radii.md))
            .background(bg)
            .padding(AntiGemDesign.spacing.md),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)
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
            if (!callout.title.isNullOrBlank()) {
                Text(
                    text = callout.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.onBackground
                )
            }
            Text(
                text = callout.text,
                style = MaterialTheme.typography.bodySmall,
                color = AppColors.onBackground
            )
        }
    }
}

@Composable
private fun A2UiKeyValueView(items: List<Pair<String, String>>) {
    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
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
                    color = AppColors.textSecondary,
                    modifier = Modifier.weight(0.4f)
                )
                Spacer(Modifier.width(AntiGemDesign.spacing.sm))
                Text(
                    text = v,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = AppColors.onBackground,
                    textAlign = TextAlign.End,
                    modifier = Modifier.weight(0.6f)
                )
            }
        }
    }
}

@Composable
private fun A2UiTextView(node: A2UiNode.TextBlock) {
    val isCode = node.style == "code" || node.style == "mono"
    val isMuted = node.style == "muted" || node.style == "caption" || node.style == "subtitle"
    val isStrong = node.style == "strong" || node.style == "bold" || node.style == "h3" || node.style == "heading"
    Text(
        text = node.text,
        style = if (isMuted) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
        fontFamily = if (isCode) FontFamily.Monospace else null,
        fontWeight = if (isStrong) FontWeight.SemiBold else FontWeight.Normal,
        color = if (isMuted) AppColors.textSecondary else AppColors.onBackground
    )
}

@Composable
private fun toneForegroundColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> AppColors.onBackground
    A2UiTone.SUCCESS -> AppColors.success
    A2UiTone.INFO -> AppColors.info
    A2UiTone.WARNING -> AppColors.warning
    A2UiTone.ERROR -> AppColors.danger
}

@Composable
private fun toneAccentColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> AppColors.primary
    A2UiTone.SUCCESS -> AppColors.success
    A2UiTone.INFO -> AppColors.info
    A2UiTone.WARNING -> AppColors.warning
    A2UiTone.ERROR -> AppColors.danger
}

@Composable
private fun toneContainerColor(tone: A2UiTone): Color = when (tone) {
    A2UiTone.DEFAULT -> AppColors.fill
    A2UiTone.SUCCESS -> AppColors.successContainer
    A2UiTone.INFO -> AppColors.infoContainer
    A2UiTone.WARNING -> AppColors.warningContainer
    A2UiTone.ERROR -> AppColors.dangerContainer
}

private fun toneIcon(tone: A2UiTone): ImageVector = when (tone) {
    A2UiTone.SUCCESS -> DsRoundedIcons.Check
    A2UiTone.ERROR -> DsRoundedIcons.Close
    A2UiTone.WARNING -> DsRoundedIcons.Warning
    A2UiTone.INFO -> DsRoundedIcons.About
    A2UiTone.DEFAULT -> DsRoundedIcons.About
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
