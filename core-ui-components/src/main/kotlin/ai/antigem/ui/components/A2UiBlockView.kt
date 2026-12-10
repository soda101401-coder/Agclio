package ai.antigem.ui.components

import ai.antigem.theme.AntiGemDesign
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
    val title: String? = null,
    val subtitle: String? = null,
    val blocks: List<A2UiNode> = emptyList()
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

/** Parses either compact card JSON or A2UI v1.0 surface/component JSON into an [A2UiDocument]. */
internal fun parseA2UiDocument(raw: String): A2UiDocument? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    // 1. Try single JSON document (object or array of A2UI messages)
    val parsedSingle = runCatching { a2uiJson.parseToJsonElement(trimmed) }.getOrNull()
    if (parsedSingle != null) {
        return when (parsedSingle) {
            is JsonObject -> parseSingleObject(parsedSingle)
            is JsonArray -> parseA2UiMessageList(parsedSingle.mapNotNull { it as? JsonObject })
            else -> null
        }
    }

    // 2. Try JSONL (official A2UI v1.0 streaming message envelopes, one JSON object per line)
    val lineObjects = trimmed.lineSequence()
        .map { it.trim() }
        .filter { it.startsWith("{") && it.endsWith("}") }
        .mapNotNull { line -> runCatching { a2uiJson.parseToJsonElement(line) as? JsonObject }.getOrNull() }
        .toList()
    if (lineObjects.isNotEmpty()) {
        return parseA2UiMessageList(lineObjects)
    }

    return null
}

private fun parseSingleObject(obj: JsonObject): A2UiDocument? {
    // Official A2UI v1.0 envelope keys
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
    var title: String? = null
    var subtitle: String? = null
    val components = mutableListOf<JsonObject>()
    val dataModel = mutableMapOf<String, JsonElement>()

    for (msg in messages) {
        (msg["createSurface"] as? JsonObject)?.let { surface ->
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
    return buildFromA2UiComponents(title, subtitle, components, JsonObject(dataModel))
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
    dataModel: JsonObject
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
            "row" -> {
                // If a Row contains Metric children, group them into a single Metrics grid
                val childObjs = extractChildIds(comp).mapNotNull { byId[it] }
                val metricChildren = childObjs.filter {
                    (it.str("component") ?: it.str("type")).equals("metric", ignoreCase = true) ||
                        (it.str("component") ?: it.str("type")).equals("kpi", ignoreCase = true)
                }
                if (metricChildren.isNotEmpty() && metricChildren.size == childObjs.size) {
                    val items = metricChildren.mapNotNull { parseMetricItem(it, dataModel) }
                    if (items.isNotEmpty()) nodes += A2UiNode.Metrics(items)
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
            else -> {
                parseCompactNode(comp, dataModel)?.let { nodes += it }
            }
        }
    }

    walk(root)
    if (nodes.isEmpty() && docTitle.isNullOrBlank()) return null
    return A2UiDocument(title = docTitle, subtitle = docSubtitle, blocks = nodes)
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

    // Format A: series = [{ "name": "已完成", "values": [8, 6, 4], "tone": "info" }, ...]
    if (rawSeries is JsonArray && rawSeries.firstOrNull() is JsonObject) {
        for (el in rawSeries) {
            val s = el as? JsonObject ?: continue
            val name = resolveString(s["name"] ?: s["label"], dataModel).orEmpty()
            val vals = ((s["values"] ?: s["data"]) as? JsonArray)
                ?.mapNotNull { resolveDouble(it, dataModel) }
                .orEmpty()
            val tone = s.str("tone")?.let { A2UiTone.parse(it) }
            if (vals.isNotEmpty()) seriesList += BarSeries(name = name, values = vals, tone = tone)
        }
    }
    // Format B: series = ["已完成", "执行中"], values = [[8, 6, 4], [2, 2, 2]]
    else if (rawValues is JsonArray && rawValues.firstOrNull() is JsonArray) {
        val names = (rawSeries as? JsonArray)?.mapNotNull { resolveString(it, dataModel) }.orEmpty()
        rawValues.forEachIndexed { idx, el ->
            val vals = (el as? JsonArray)?.mapNotNull { resolveDouble(it, dataModel) }.orEmpty()
            if (vals.isNotEmpty()) {
                seriesList += BarSeries(name = names.getOrElse(idx) { "" }, values = vals)
            }
        }
    }
    // Format C: single series values = [8, 6, 4]
    else if (rawValues is JsonArray) {
        val vals = rawValues.mapNotNull { resolveDouble(it, dataModel) }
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

private fun resolveElement(el: JsonElement?, dataModel: JsonObject): JsonElement? {
    if (el == null) return null
    if (el is JsonObject && (el.containsKey("@path") || el.containsKey("path"))) {
        // v1.0 uses @path; keep the legacy spelling for existing Agclio cards.
        val key = if (el.containsKey("@path")) "@path" else "path"
        val path = el.str(key)?.trim('/') ?: return null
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
    return el
}

private fun resolveString(el: JsonElement?, dataModel: JsonObject): String? {
    val resolved = resolveElement(el, dataModel) ?: return null
    return when (resolved) {
        is JsonPrimitive -> resolved.contentOrNull
        else -> null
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
                DsLoadingRow(label = "正在生成结构化界面…")
            }
        }
        return
    }

    val document = remember(json) { parseA2UiDocument(json) }
    if (document == null) {
        CodeBlock(code = json, language = "a2ui", modifier = modifier)
        return
    }

    var showRaw by remember(json) { mutableStateOf(false) }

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
            // Header row (title/subtitle + subtle raw JSON toggle)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    if (!document.title.isNullOrBlank()) {
                        Text(
                            text = document.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = AppColors.onBackground
                        )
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
                    label = if (showRaw) "查看界面" else "查看 JSON",
                    onClick = { showRaw = !showRaw },
                    modifier = Modifier.size(32.dp)
                )
            }

            if (showRaw) {
                CodeBlock(code = json, language = "json", modifier = Modifier.fillMaxWidth())
            } else {
                document.blocks.forEach { node ->
                    A2UiNodeView(node)
                }
            }
        }
    }
}

@Composable
private fun A2UiNodeView(node: A2UiNode) {
    when (node) {
        is A2UiNode.Metrics -> A2UiMetricsRow(node.items)
        is A2UiNode.ProgressList -> A2UiProgressListView(node.items)
        is A2UiNode.StatusList -> A2UiStatusListView(node.items)
        is A2UiNode.BarChart -> A2UiBarChartView(node)
        is A2UiNode.Callout -> A2UiCalloutView(node)
        is A2UiNode.KeyValue -> A2UiKeyValueView(node.items)
        is A2UiNode.TextBlock -> A2UiTextView(node)
        A2UiNode.Divider -> DsHairlineDivider()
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
    val rawMax = chart.series.flatMap { it.values }.maxOrNull() ?: 1.0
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
                                val v = chart.series[s].values.getOrNull(c) ?: 0.0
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
                    .joinToString(" / ") { formatNumber(it) }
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
