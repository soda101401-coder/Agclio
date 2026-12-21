package ai.antigem.data.agent.acp

import ai.antigem.data.agent.AgentApproval
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentContextUsage
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import kotlinx.serialization.json.*

private val ACP_MODE_TOKENS = setOf(
    "mode", "session_mode", "execution_mode", "agent_mode", "collaboration_mode",
)
private val ACP_PERMISSION_TOKENS = setOf(
    "permission", "permissions", "permission_mode", "permission_policy",
    "approval", "approval_policy", "tool_approval", "auto_approve", "auto_accept",
)
private val ACP_REASONING_TOKENS = setOf(
    "thought_level", "thinking", "thinking_level", "thinking_effort",
    "reasoning", "reasoning_effort", "effort",
)
private val ACP_SPEED_TOKENS = setOf(
    "speed", "fast", "fast_mode", "service_tier",
)
private val ACP_TOKEN_SEP = Regex("[\\s-]+")
private val ACP_MULTI_UNDERSCORE = Regex("_+")

private fun normalizeAcpToken(raw: String?): String? = raw
    ?.trim()
    ?.lowercase()
    ?.removePrefix("session/")
    ?.removePrefix("feature:")
    ?.replace(ACP_TOKEN_SEP, "_")
    ?.replace(ACP_MULTI_UNDERSCORE, "_")
    ?.trim('_')
    ?.takeIf { it.isNotEmpty() }

private fun inferAcpQuickCategory(id: String, name: String?): String? {
    val candidates = listOfNotNull(normalizeAcpToken(id), normalizeAcpToken(name))
    return when {
        candidates.any { it in ACP_MODE_TOKENS } -> "mode"
        candidates.any { it in ACP_PERMISSION_TOKENS } -> "permission"
        candidates.any { it in ACP_REASONING_TOKENS } -> "thought_level"
        candidates.any { it in ACP_SPEED_TOKENS } -> "speed"
        else -> null
    }
}

internal data class AcpChatControlMapping(
    val controls: AgentChatControls,
    val modelOption: String?,
    val values: Map<String, Map<String, JsonPrimitive>>,
)

internal fun compactPromptBlocks() = buildJsonArray {
    add(buildJsonObject { put("type", "text"); put("text", "/compact") })
}

// v1 slash commands are a replaceable session capability, not part of saved history.
internal fun AcpChatBackend.Transcript.withoutCommandCatalog(): AcpChatBackend.Transcript =
    copy(updates = updates.filterNot {
        it.obj("params")?.obj("update")?.text("sessionUpdate") == "available_commands_update"
    })

internal fun AcpChatBackend.Transcript.compactCommand(nativeId: String): String? {
    if (nativeId.isBlank() || nativeId != conversation.sessionId || continuationPending ||
        conversation.readOnly || conversation.paseo) return null
    val command = nativeCommands().singleOrNull { it.id == "compact" } ?: return null
    return command.label
}

private fun AcpChatBackend.Transcript.nativeCommands(): List<AgentControlChoice> {
    val latest = updates.asReversed().firstNotNullOfOrNull {
        if (acpEnvelopeHasSession(it, conversation.sessionId))
            it.obj("params")?.obj("update")?.takeIf { update -> update.text("sessionUpdate") == "available_commands_update" }
        else null
    }
    return (latest?.get("availableCommands") as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull { command ->
        command.text("name")?.removePrefix("/")?.takeIf { it.isNotBlank() && !it.startsWith("/") }?.let { name ->
            AgentControlChoice(name, "/$name", command.text("description").orEmpty(),
                command.obj("input")?.text("hint").orEmpty())
        }
    }
}

internal fun AcpChatBackend.SessionState.mapControls(
    connected: Boolean,
    allowAgySandboxMode: Boolean = false,
): AcpChatControlMapping {
    val setup = transcript.setup
    val options = setup?.acpConfigOptions().orEmpty()
    val mode = setup?.modeOption()
    val modelOptions = options.filter { it.hasAcpSelectValues() }
    // ACP orders same-category options by the agent's preferred presentation priority.
    val model = modelOptions.firstOrNull { it.text("category") == "model" }
        ?: modelOptions.firstOrNull { it.text("category") == null && it.text("id") == "model" }
    val values = linkedMapOf<String, Map<String, JsonPrimitive>>()

    fun choices(option: JsonObject): List<AgentControlChoice> {
        val id = option.text("id") ?: return emptyList()
        val selected = option["currentValue"] as? JsonPrimitive
        val type = option.text("type")
        val entries = option.acpGroupedSelectEntries()
        val pairs = if (type == "boolean" || (type == null && entries.isEmpty() &&
                selected?.booleanOrNull != null && !selected.isString)) {
            listOf(
                AgentControlChoice("true", "开启") to JsonPrimitive(true),
                AgentControlChoice("false", "关闭") to JsonPrimitive(false),
            )
        } else entries.mapNotNull { (entry, group) ->
            val value = (entry["value"] as? JsonPrimitive)?.takeIf { it.isString } ?: return@mapNotNull null
            if ((option === mode || option.isAcpModeOption()) &&
                !transcript.provider.allowsAcpSessionMode(value.content, allowAgySandboxMode)) return@mapNotNull null
            AgentControlChoice(value.content, entry.text("name") ?: value.content,
                description = entry.text("description").orEmpty(), groupLabel = group) to value
        }
        values[id] = pairs.associate { it.first.id to it.second }
        return pairs.map { it.first }
    }

    fun selectedChoice(option: JsonObject): String? {
        val current = option["currentValue"] as? JsonPrimitive ?: return null
        return values[option.text("id")]?.entries?.firstOrNull { it.value == current }?.key
    }

    val dynamicModels = model?.let { choices(it) }.orEmpty()
    val modelOption = model?.text("id").takeIf { dynamicModels.isNotEmpty() }
    val legacyModels = setup?.obj("models")
    fun nativeModel(id: String, label: String?, description: String?, group: String? = null): AiModel {
        val display = label ?: id
        val family = when {
            id.contains("claude", ignoreCase = true) || display.contains("claude", ignoreCase = true) -> ModelFamily.CLAUDE
            id.contains("gemini", ignoreCase = true) || display.contains("gemini", ignoreCase = true) ||
                id.contains("orchestrator", ignoreCase = true) || display.contains("orchestrator", ignoreCase = true) -> ModelFamily.GEMINI
            else -> ModelFamily.OTHER
        }
        // ACP model entries do not declare per-model reasoning; the live session option owns that UI.
        return AiModel(id = id, displayName = display, family = family,
            supportsThinking = false, description = listOfNotNull(group, description?.takeIf { it.isNotBlank() }).joinToString(" · "),
            key = id, baseName = display)
    }
    val models = if (dynamicModels.isNotEmpty()) dynamicModels.map {
        nativeModel(it.id, it.label, it.description, it.groupLabel)
    } else (legacyModels?.get("availableModels") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .mapNotNull { item -> item.text("modelId")?.let { nativeModel(it, item.text("name"), item.text("description")) } }
    // ACP quick panel mirrors the native 4-slot budget (mode, permission, reasoning, speed):
    // trust explicit protocol categories first, fall back to exact id/name tokens only when
    // category is omitted, and keep at most one compact control per slot.
    val prominent = mutableSetOf<String>()
    val controls = options.filterNot { it === model }.mapNotNull { option ->
        val id = option.string("id") ?: return@mapNotNull null
        val items = choices(option)
        if (items.isEmpty()) return@mapNotNull null
        val isToggle = values[id]?.values?.all { !it.isString && it.booleanOrNull != null } == true
        val selected = selectedChoice(option)
        val declared = option.string("category")
        val name = option.string("name")
        val semanticCategory = when {
            declared in setOf("model", "model_config", "mode", "thought_level", "speed") -> declared
            declared == "reasoning" -> "thought_level"
            declared == "permission" || declared == "_permission" -> "permission"
            !declared.isNullOrBlank() -> transcript.provider.agyAcpOptionCategory(id, declared)
            else -> transcript.provider.agyAcpOptionCategory(id, null)
                ?: inferAcpQuickCategory(id, name)
        }
        val category = when {
            isToggle -> semanticCategory?.takeIf { it in setOf("thought_level", "speed", "permission") }
            option === mode -> "mode"
            else -> semanticCategory
        }
        val eligible = when (category) {
            "mode" -> option === mode || declared == "mode"
            "permission", "thought_level", "speed" -> true
            else -> false
        }
        val compactQuick = isToggle || items.size in 2..4
        val quick = eligible && compactQuick && selected != null && category != null && prominent.add(category)
        AgentControl(id, name?.ifBlank { id } ?: id, selected, items,
            category = category,
            placement = if (quick) AgentControlPlacement.QUICK else AgentControlPlacement.MORE,
            type = if (isToggle) AgentControlType.TOGGLE else AgentControlType.SELECT,
            description = option.string("description").orEmpty())
    }.toMutableList()
    if (mode == null) {
        setup?.obj("modes")?.let { modes ->
            val choices = (modes["availableModes"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                .mapNotNull { item -> item.string("id")
                    ?.takeIf { transcript.provider.allowsAcpSessionMode(it, allowAgySandboxMode) }
                    ?.let { AgentControlChoice(it, item.string("name") ?: it, description = item.string("description").orEmpty()) } }
            if (choices.isNotEmpty()) {
                val current = modes.string("currentModeId")?.takeIf { value -> choices.any { it.id == value } }
                controls += AgentControl(LEGACY_MODE, "Mode", current, choices, category = "mode",
                    placement = if (current != null && choices.size in 2..4) AgentControlPlacement.QUICK else AgentControlPlacement.MORE)
            }
        }
    }
    fun update(type: String) = transcript.updates.asReversed().firstNotNullOfOrNull {
        if (acpEnvelopeHasSession(it, transcript.conversation.sessionId))
            it.obj("params")?.obj("update")?.takeIf { update -> update.text("sessionUpdate") == type }
        else null
    }
    val usage = update("usage_update")
    val used = usage?.text("used")?.toLongOrNull()
    val limit = usage?.text("size")?.toLongOrNull()
    val commands = transcript.nativeCommands()
    val approval = approval?.request?.let { request ->
        val params = request.obj("params") ?: return@let null
        val tool = params.obj("toolCall")
        val choices = (params["options"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        val deny = choices.firstOrNull { it.text("kind") == "reject_once" }?.text("optionId")
        val sessionId = params.text("sessionId")
        val child = nativeChildren.firstOrNull { it.sessionId == sessionId }
        val preview = acpApprovalPreview(params, transcript.conversation.sessionId,
            transcript.conversation.id, transcript.messages.lastOrNull())
        val title = preview.title
        val attributedTitle = if (sessionId != null && sessionId != transcript.conversation.sessionId) {
            val name = child?.metadata?.text("title")?.takeIf { it.isNotBlank() }
            "原生会话 ${name?.let { "$it · " }.orEmpty()}$sessionId：$title"
        } else title
        val autoReviewMeta = params.obj("_meta")?.obj("antigravity")?.obj("autoReview")
            ?: tool?.obj("_meta")?.obj("antigravity")?.obj("autoReview")
            ?: params.obj("_meta")?.obj("autoReview")
        val autoReviewNote = autoReviewMeta?.let { meta ->
            val trigger = meta.text("trigger") ?: meta.text("reason") ?: meta.text("escalationTrigger")
            if (trigger != null) "自动审查升级：$trigger" else "自动审查已升级为人工确认"
        }
        val detail = listOfNotNull(autoReviewNote?.let(::acpApprovalPart), preview.detail).joinToString("\n\n").takeIf { it.isNotBlank() }
        AgentApproval(
            this.approval?.id.orEmpty(),
            acpApprovalPart(attributedTitle),
            detail,
            choices.mapNotNull { choice -> choice.text("optionId")?.let {
                AgentControlChoice(it, choice.text("name") ?: it, description = choice.text("description").orEmpty(),
                    approvalKind = choice.text("kind"))
            } },
            deny,
        )
    }
    return AcpChatControlMapping(
        AgentChatControls(
            conversationId = transcript.conversation.id,
            connection = if (connected) AgentConnection.READY else if (connecting || busy) AgentConnection.CONNECTING else AgentConnection.DISCONNECTED,
            models = models,
            modelId = if (modelOption != null && model != null) selectedChoice(model).orEmpty()
                else legacyModels?.text("currentModelId").orEmpty(),
            options = controls,
            context = if (used != null && limit != null && limit > 0) AgentContextUsage(used, limit) else null,
            commands = commands,
            approval = approval,
            canSteer = canSteer,
            canSend = elicitations.isEmpty() && (transcript.provider.id != "agy" || approvals.isEmpty()) &&
                (!busy || canSteer) && (connected || error == null),
        ),
        modelOption,
        values,
    )
}

/** Select choices have the same shape whether grouped or ungrouped. */
internal fun JsonObject.acpSelectEntries(): List<JsonObject> =
    acpGroupedSelectEntries().map { it.first }

private fun JsonObject.acpGroupedSelectEntries(): List<Pair<JsonObject, String?>> =
    (get("options") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .flatMap { group ->
            (group["options"] as? JsonArray)?.filterIsInstance<JsonObject>()?.map { it to group.text("name") }
                ?: listOf(group to null)
        }

/** A valid snapshot replaces the catalog, including an empty catalog. Null means no confirmation. */
internal fun JsonObject?.updatedAcpConfigOptions(response: JsonObject): JsonObject? =
    (response["configOptions"] as? JsonArray)?.let {
        JsonObject(orEmpty() + ("configOptions" to it))
    }

/** Only an observed value under the same unambiguous native option can confirm the write. */
internal fun JsonObject.observedAcpConfigValue(id: String): JsonPrimitive? =
    acpConfigOptions().firstOrNull { it.string("id") == id }?.get("currentValue") as? JsonPrimitive

private fun JsonObject.acpConfigOptions(): List<JsonObject> {
    val options = (get("configOptions") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    // A duplicate or reserved ID cannot be written unambiguously by selectOptionImpl.
    val counts = options.groupingBy { it.string("id") }.eachCount()
    return options.filter {
        val id = it.string("id")
        !id.isNullOrBlank() && id != LEGACY_MODE && counts[id] == 1 && it.text("type") in listOf(null, "select", "boolean")
    }
}

private fun JsonObject.hasAcpSelectValues(): Boolean =
    text("type") != "boolean" && acpSelectEntries().any { it.string("value") != null }

/** Do not treat an unknown category, a boolean or an empty selector as the native mode. */
internal fun JsonObject.isAcpModeOption(): Boolean =
    (text("category")?.let { it == "mode" } ?: (string("id") == "mode")) && hasAcpSelectValues()

/** Display, reconnect and sandbox enforcement must all target the same selector. */
internal fun JsonObject.modeOption(): JsonObject? {
    val options = acpConfigOptions()
    options.firstOrNull { it.string("category") == "mode" && it.hasAcpSelectValues() }?.let { return it }
    options.firstOrNull { it.isAcpModeOption() }?.let { return it }
    // Only deduplicate a vendor alias when the legacy catalog independently verifies the IDs.
    val legacy = (obj("modes")?.get("availableModes") as? JsonArray).orEmpty()
        .filterIsInstance<JsonObject>().mapNotNull { it.string("id") }.toSet()
    if (legacy.isEmpty()) return null
    return options.firstOrNull { option ->
        option.text("category") == null && option.string("id").orEmpty() in setOf(
            "execution_mode", "executionMode", "session_mode", "sessionMode", "agent_mode", "agentMode"
        ) && option.hasAcpSelectValues() && option.acpSelectEntries().mapNotNull { it.string("value") }.toSet() == legacy
    }
}

internal const val LEGACY_MODE = "session/set_mode"


/** AGY 1.5.22 introduced a standalone, zero-turn quota command with the same JSON envelope. */
internal fun agyUsageArguments(version: String, disabledSlashCommands: JsonElement?): List<String>? {
    val parts = Regex("""^(\d+)\.(\d+)\.(\d+)$""").matchEntire(version)?.groupValues
        ?.drop(1)?.map { it.toIntOrNull() ?: return null } ?: return null
    val (major, minor, patch) = parts
    if (major > 1 || (major == 1 && (minor > 5 || (minor == 5 && patch >= 22)))) {
        return listOf("usage", "--output-format", "json")
    }
    return if (version in setOf("1.5.12", "1.5.14") &&
        (disabledSlashCommands == null || disabledSlashCommands == JsonPrimitive(false)))
        listOf("-p", "/usage", "--output-format", "json") else null
}

internal fun AcpChatBackend.QuotaState.toChatQuota(): ai.antigem.data.agent.AgentQuotaStatus {
    val groups = (data?.get("groups") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    fun groupName(group: JsonObject) = group.text("name") ?: group.text("id") ?: "未命名原生额度组"
    val buckets = groups.flatMap { group ->
        (group["buckets"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map { bucket ->
            val id = bucket.text("id").orEmpty()
            val name = bucket.text("name") ?: id.ifBlank { "未命名额度窗口" }
            val window = bucket.text("window")?.lowercase(java.util.Locale.ROOT)
            val lowerName = name.lowercase(java.util.Locale.ROOT)
            val label = when {
                (window == "5h" || id.endsWith("-5h")) &&
                    !lowerName.contains("5h") && !lowerName.contains("five hour") && !lowerName.contains("5 hour") -> "$name · 5h"
                (window == "weekly" || id.endsWith("-weekly")) &&
                    !lowerName.contains("weekly") && !lowerName.contains("7d") && !lowerName.contains("week") -> "$name · 7d"
                else -> name
            }
            // Unused native quota windows may report the Unix epoch as a sentinel, not an expired reset.
            val reset = bucket.text("reset_time")
            val noReset = reset == "1970-01-01T00:00:00Z"
            ai.antigem.data.agent.AgentNativeQuotaBucket(groupName(group), id, label,
                bucket.text("remaining_fraction")?.toFloatOrNull()?.takeIf { it.isFinite() && it in 0f..1f },
                bucket.text("remaining_amount")?.takeIf { it.toDoubleOrNull()?.let { n -> n.isFinite() && n >= 0 } == true },
                reset?.takeUnless { noReset },
                bucket.text("reset_in_seconds")?.toLongOrNull()?.takeIf { it >= 0 && !noReset },
                (bucket["disabled"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull,
                nativeGroupId = group.text("id")?.takeIf(String::isNotBlank)
                    ?: group.text("name")?.takeIf(String::isNotBlank),
                nativeWindow = when {
                    window == "5h" || window == "weekly" -> window
                    window == null && id.endsWith("-5h") -> "5h"
                    window == null && id.endsWith("-weekly") -> "weekly"
                    else -> null
                })
        }
    }
    return ai.antigem.data.agent.AgentQuotaStatus(loading = loading, error = error,
        groups = buckets.groupBy { it.group }.map { (name, windows) ->
            ai.antigem.data.agent.AgentQuotaGroup(name, windows.mapNotNull { window ->
                val remaining = window.remainingFraction ?: return@mapNotNull null
                if (window.disabled == true || window.isExpired(observedAtMs)) return@mapNotNull null
                ai.antigem.data.agent.AgentQuotaWindow(window.label, remaining, window.resetIso)
            })
        }, nativeBuckets = buckets, observedAtMs = observedAtMs, nativeGroupNames = groups.map(::groupName),
        creditsEnabled = creditsEnabled, nativeSource = "AGY CLI usage")
}

internal const val LEGACY_MODEL_CONTROL = "acp:legacy-model"
internal enum class AcpConfigRoute { NATIVE_OPTION, LEGACY_MODE, LEGACY_MODEL }
internal data class AcpWireChoice(val route: AcpConfigRoute, val value: JsonPrimitive)

internal fun AcpChatControlMapping.wireChoice(
    option: String, choice: String, category: ai.antigem.data.agent.AgentControlCategory,
): AcpWireChoice? {
    // Real advertised IDs win, including IDs not known to the application.
    if (option in values) return values[option]?.get(choice)?.let { AcpWireChoice(AcpConfigRoute.NATIVE_OPTION, it) }
    val route = when {
        option == LEGACY_MODE && controls.options.any { it.id == option && it.choices.any { it.id == choice } } ->
            AcpConfigRoute.LEGACY_MODE
        option == LEGACY_MODEL_CONTROL && category == ai.antigem.data.agent.AgentControlCategory.MODEL &&
            modelOption == null && controls.models.any { it.id == choice } -> AcpConfigRoute.LEGACY_MODEL
        else -> return null
    }
    return AcpWireChoice(route, JsonPrimitive(choice))
}
