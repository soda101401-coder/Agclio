package ai.antigem.ui.components

import androidx.compose.foundation.layout.size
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
import kotlin.math.max
import kotlin.math.min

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
        "pie_chart", "piechart", "donut_chart", "donutchart",
        "horizontal_bar", "horizontalbar", "hbar", "stacked_bar", "stackedbar",
        "radar", "radar_chart", "radarchart" -> parseBarChart(obj, dataModel, type)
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
            val richRows = rowArr?.mapNotNull { el ->
                when (el) {
                    is JsonArray -> el.map { parseTableCell(it, dataModel) }
                    is JsonObject -> columns.map { c -> parseTableCell(el[c], dataModel) }
                    else -> null
                }
            }.orEmpty()
            val rows = richRows.map { row -> row.map { it.displayText } }
            val caption = resolveString(obj["caption"], dataModel)
            val sortable = (obj["sortable"] as? JsonPrimitive)?.booleanOrNull == true
            if (columns.isEmpty() && rows.isEmpty()) null
            else A2UiNode.Table(
                columns = columns,
                rows = rows,
                caption = caption,
                richRows = richRows,
                sortable = sortable
            )
        }
        "compare", "before_after" -> {
            val arr = (obj["items"] ?: obj["rows"]) as? JsonArray
            val items = arr?.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val label = resolveString(o["label"] ?: o["title"], dataModel) ?: return@mapNotNull null
                val before = resolveString(o["before"] ?: o["from"], dataModel) ?: return@mapNotNull null
                val after = resolveString(o["after"] ?: o["to"], dataModel) ?: return@mapNotNull null
                val rawTone = o.str("tone") ?: o.str("status")
                val tone = if (rawTone != null) A2UiTone.parse(rawTone) else A2UiTone.SUCCESS
                CompareItem(label, before, after, resolveString(o["delta"], dataModel), tone)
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
            val value = resolveDouble(obj["value"] ?: obj["percent"], dataModel) ?: return null
            val rawMin = resolveDouble(obj["min"], dataModel) ?: 0.0
            val rawMax = resolveDouble(obj["max"], dataModel) ?: 100.0
            val (minVal, maxVal) = if (rawMax > rawMin) rawMin to rawMax else 0.0 to 100.0
            A2UiNode.Gauge(
                value = value,
                label = resolveString(obj["label"] ?: obj["title"], dataModel) ?: "进度",
                caption = resolveString(obj["caption"] ?: obj["detail"], dataModel),
                tone = A2UiTone.parse(obj.str("tone") ?: obj.str("status")),
                min = minVal,
                max = maxVal,
                display = resolveString(obj["display"] ?: obj["displayText"] ?: obj["display_text"], dataModel),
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
                resolveDouble(el, dataModel)
            }.orEmpty()
            val rowLabels = ((obj["rowLabels"] ?: obj["row_labels"] ?: obj["rows"]) as? JsonArray)
                ?.mapNotNull { resolveString(it, dataModel) }
                .orEmpty()
            val colLabels = ((obj["colLabels"] ?: obj["col_labels"] ?: obj["colNames"]) as? JsonArray)
                ?.mapNotNull { resolveString(it, dataModel) }
                .orEmpty()
            val unit = resolveString(obj["unit"], dataModel)
            values.takeIf { it.isNotEmpty() }?.let {
                val cols = obj.str("columns")?.toIntOrNull()?.coerceIn(1, 31)
                    ?: colLabels.size.takeIf { c -> c in 1..31 }
                    ?: 7
                A2UiNode.Heatmap(
                    values = it,
                    columns = cols,
                    caption = resolveString(obj["caption"], dataModel),
                    rowLabels = rowLabels,
                    colLabels = colLabels,
                    unit = unit,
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

private fun parseTableCell(el: JsonElement?, dataModel: JsonObject): A2UiTableCell {
    if (el == null) return A2UiTableCell("")
    val resolved = resolveElement(el, dataModel) ?: el
    if (resolved is JsonObject) {
        val text = resolveString(resolved["text"] ?: resolved["value"] ?: resolved["label"], dataModel).orEmpty()
        val badge = resolveString(resolved["badge"] ?: resolved["tag"], dataModel)
        val rawTone = resolved.str("tone") ?: resolved.str("status")
        val tone = A2UiTone.parse(rawTone)
        val delta = resolveString(resolved["delta"] ?: resolved["change"], dataModel)
        val deltaTone = (resolved.str("deltaTone") ?: resolved.str("delta_tone"))?.let { A2UiTone.parse(it) }
            ?: delta?.let {
                when {
                    it.startsWith("+") -> A2UiTone.SUCCESS
                    it.startsWith("-") || it.startsWith("−") -> A2UiTone.ERROR
                    else -> null
                }
            }
        val progress = resolveDouble(resolved["progress"] ?: resolved["percent"], dataModel)
        val progressMax = (resolveDouble(resolved["max"], dataModel) ?: 100.0).coerceAtLeast(1.0)
        val sparkline = ((resolved["sparkline"] ?: resolved["trend"]) as? JsonArray)
            ?.mapNotNull { resolveDouble(it, dataModel)?.takeIf { d -> d.isFinite() } }
            .orEmpty()
        val align = resolved.str("align")?.lowercase()
        val numeric = (resolved["numeric"] as? JsonPrimitive)?.booleanOrNull == true ||
            align == "right" ||
            delta != null ||
            progress != null
        return A2UiTableCell(
            text = text,
            badge = badge,
            tone = tone,
            delta = delta,
            deltaTone = deltaTone,
            progress = progress,
            progressMax = progressMax,
            sparkline = sparkline,
            numeric = numeric,
        )
    }
    return A2UiTableCell(text = resolveString(resolved, dataModel).orEmpty())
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
    val displayText = resolveString(obj["displayText"] ?: obj["display"] ?: obj["text"], dataModel)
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
    return (resolved as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
}

internal fun resolveLiveText(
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
