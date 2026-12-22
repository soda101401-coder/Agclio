package ai.antigem.ui.components

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

internal fun extractBindPath(el: JsonElement?): String? {
    val obj = el as? JsonObject ?: return null
    return obj.str("@path") ?: obj.str("path")
}

internal fun extractTemplateString(el: JsonElement?): String? {
    val raw = when (el) {
        is JsonPrimitive -> el.contentOrNull
        is JsonObject -> (el["literalString"] as? JsonPrimitive)?.contentOrNull
        else -> null
    } ?: return null
    return raw.takeIf { it.contains("\${") }
}

internal fun parseOfficialBasicNode(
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

internal fun lookupPath(dataModel: JsonObject, rawPath: String): JsonElement? {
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

internal fun resolveElement(el: JsonElement?, dataModel: JsonObject): JsonElement? {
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

internal fun resolveString(el: JsonElement?, dataModel: JsonObject): String? {
    val resolved = resolveElement(el, dataModel) ?: return null
    val raw = (resolved as? JsonPrimitive)?.contentOrNull ?: return null
    if (!raw.contains("\${")) return raw
    return TEMPLATE_PATH_REGEX.replace(raw) { m ->
        val found = lookupPath(dataModel, m.groupValues[1])
        (found as? JsonPrimitive)?.contentOrNull.orEmpty()
    }
}

internal fun resolveDouble(el: JsonElement?, dataModel: JsonObject): Double? {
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
