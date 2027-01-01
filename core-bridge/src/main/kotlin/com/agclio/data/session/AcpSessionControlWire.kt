package com.agclio.data.session

import com.agclio.data.json.nonBlankStr
import com.agclio.data.agent.AgentApproval
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlChoice
import com.agclio.data.agent.AgentControlType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Project the options offered by the running CLI, with exactly their native write payload. */
internal class AcpSessionOption(val control: AgentControl, private val encode: (String) -> JsonObject) {
    fun patch(choice: String): JsonObject? =
        choice.takeIf { id -> control.choices.any { it.id == id } }?.let(encode)
}

private fun JsonObject.text(key: String): String? = nonBlankStr(key)

/** A modern, already-negotiated native session owns these options in its
 * stream snapshot. Draft previews and older/incomplete owner receipts still
 * use the existing catalog route. */
internal fun SessionSnapshot.ownsAcpSessionControls(): Boolean {
    if (key.provider != ProviderId.ACP || canonicalMeta.controlTransitions == null ||
        canonicalMeta.chatChrome == null) return false
    val ext = nativeExt as? JsonObject ?: return false
    fun ownerId(name: String): String? = (ext[name] as? JsonPrimitive)?.takeIf { it.isString }
        ?.contentOrNull?.takeIf { it.isNotBlank() }
    fun present(name: String) = ext[name]?.let { it != JsonNull } == true
    if (ownerId("acpProvider") == null || ownerId("executionId") == null ||
        present("acpNativeDraftAlias") || present("acpOptionsPreview")) return false
    if (canonicalMeta.runtimeId?.let { it != ownerId("runtimeId") } == true) return false
    val draft = ext["acpDraftLifecycle"]
    return draft == null || draft == JsonNull || (draft as? JsonObject)?.text("state") == "sent"
}

/** These legacy negotiated fields are still native data, not provider defaults. */
internal fun SessionSnapshot.sameAcpNegotiatedOptionInputs(other: SessionSnapshot): Boolean {
    val a = nativeExt as? JsonObject
    val b = other.nativeExt as? JsonObject
    return a?.get("modes") == b?.get("modes") && a?.get("models") == b?.get("models") &&
        a?.get("currentMode") == b?.get("currentMode")
}

private fun resolveAcpWireCategory(rawCategory: String?, id: String): String {
    val semantic = AgentControlCategory.fromWire(rawCategory)
    if (semantic != AgentControlCategory.OTHER) return rawCategory?.trim()?.lowercase() ?: "other"
    val key = id.trim().lowercase()
    return when {
        key == "model" -> "model"
        key.contains("permission") || key.contains("approval") || key.contains("sandbox") ||
            key.contains("auto_execution") || key.contains("execution_policy") -> "permission"
        key in setOf("effort", "reasoning", "thinking", "thought_level", "reasoning_effort") ||
            key.contains("reasoning_effort") || key.contains("thinking_level") ||
            key.contains("thought_level") -> "thought_level"
        key in setOf("mode", "collaboration_mode", "planning_mode") -> "mode"
        key in setOf("speed", "service_tier", "fast_mode") -> "speed"
        else -> rawCategory?.trim()?.takeIf(String::isNotEmpty) ?: "other"
    }
}

internal fun SessionSnapshot.acpSessionOptions(): List<AcpSessionOption> = buildList {
    val seenIds = mutableSetOf<String>()
    val reasoningChoiceSets = mutableListOf<Set<String>>()
    configOptions.forEach { native ->
        if (!seenIds.add(native.id)) return@forEach
        val value = native.value as? JsonPrimitive
        val isBoolean = native.controlType.equals("boolean", ignoreCase = true) ||
            (value != null && !value.isString && value.booleanOrNull != null)
        val choices = native.choices.flatMap { choice ->
            val group = choice as? JsonObject
            val grouped = group?.get("options") as? JsonArray
            if (grouped == null) listOf(choice)
            else grouped.map { item ->
                if (item is JsonObject) JsonObject(item + ("groupLabel" to JsonPrimitive(group?.text("name"))))
                else item
            }
        }
        val normalizedCategory = resolveAcpWireCategory(native.category, native.id)
        val control = native.copy(
            category = normalizedCategory,
            choices = choices.map { item ->
                ((item as? JsonObject)?.text("value"))?.let { JsonObject((item as JsonObject) + ("id" to JsonPrimitive(it))) }
                    ?: item
            },
        ).toAgentControl()
        val visible = if (isBoolean) control.copy(
            type = AgentControlType.TOGGLE,
            choices = listOf(AgentControlChoice("false", "Off"), AgentControlChoice("true", "On")),
        ) else control
        if (visible.semantic == AgentControlCategory.REASONING && visible.choices.isNotEmpty()) {
            reasoningChoiceSets += visible.choices.map { it.id }.toSet()
        }
        add(AcpSessionOption(visible) { choice ->
            buildJsonObject {
                when (native.id) {
                    "session/set_model" -> put("modelId", choice)
                    "session/set_mode" -> put("modeId", choice)
                    else -> {
                        put("configId", native.id)
                        put("value", if (isBoolean) JsonPrimitive(choice.toBooleanStrict()) else JsonPrimitive(choice))
                    }
                }
            }
        })
    }
    val ext = nativeExt as? JsonObject ?: return@buildList
    fun negotiatedLegacy(
        catalog: String,
        options: String,
        current: String,
        field: String,
        method: String,
        category: String,
        label: String,
        semantic: AgentControlCategory,
    ) {
        if (any { it.control.semantic == semantic }) return
        val state = ext[catalog] as? JsonObject ?: return
        val choices = (state[options] as? JsonArray).orEmpty().mapNotNull { item ->
            val row = item as? JsonObject ?: return@mapNotNull null
            // ACP SessionMode descriptors use "id"; only the set_mode request
            // calls the field "modeId". Keep compatibility with older projections.
            val id = (if (semantic == AgentControlCategory.MODE) row.text("id") ?: row.text(field)
                else row.text(field)) ?: return@mapNotNull null
            AgentControlChoice(id, row.text("name") ?: id, row.text("description").orEmpty())
        }
        if (choices.isEmpty()) return
        if (semantic == AgentControlCategory.MODE) {
            val modeIds = choices.map { it.id }.toSet()
            if (reasoningChoiceSets.any { it.size == modeIds.size && it == modeIds }) return
        }
        val selected = if (field == "modeId") ext.text("currentMode") ?: state.text(current) else state.text(current)
        add(AcpSessionOption(AgentControl(method, label, selected, choices, category)) { id ->
            buildJsonObject { put(field, id) }
        })
    }
    negotiatedLegacy("modes", "availableModes", "currentModeId", "modeId", "session/set_mode", "mode", "Mode", AgentControlCategory.MODE)
    negotiatedLegacy("models", "availableModels", "currentModelId", "modelId", "session/set_model", "model", "Model", AgentControlCategory.MODEL)
}

/** Resolve an advertised mode to its actual native write shape. Null means the
 * session already has this mode, or the provider does not offer it. */
fun SessionSnapshot.acpModeChange(mode: String): JsonObject? =
    acpSessionOptions().singleOrNull {
        it.control.semantic == AgentControlCategory.MODE &&
            it.control.choices.any { choice -> choice.id == mode }
    }?.takeUnless { it.control.selectedId == mode }?.patch(mode)

internal fun ApprovalItem.toAcpPermission(): AgentApproval? {
    if (kind != "acp_permission") return null
    val raw = payload as? JsonObject ?: return null
    val native = (raw["params"] as? JsonObject) ?: raw
    val choices = (native["options"] as? JsonArray).orEmpty().mapNotNull { item ->
        val row = item as? JsonObject ?: return@mapNotNull null
        val id = row.text("optionId") ?: return@mapNotNull null
        AgentControlChoice(id, row.text("name") ?: id, approvalKind = row.text("kind"))
    }
    if (choices.isEmpty()) return null
    return AgentApproval(
        id = requestId,
        title = title,
        preview = preview?.takeIf { it.isNotBlank() } ?: (native["toolCall"] as? JsonObject)?.text("title"),
        choices = choices,
        denyId = choices.firstOrNull { it.approvalKind?.startsWith("reject_") == true }?.id,
    )
}
