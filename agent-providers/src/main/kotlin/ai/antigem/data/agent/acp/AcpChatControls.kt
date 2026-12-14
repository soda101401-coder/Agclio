package ai.antigem.data.agent.acp

import ai.antigem.data.agent.AgentApproval
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentContextUsage
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlType
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import kotlinx.serialization.json.*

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
    val options = (setup?.get("configOptions") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .filter { it.text("type") in listOf(null, "select", "boolean") }
    val modelOptions = options.filter { it.text("type") != "boolean" &&
        it.acpSelectEntries().any { entry -> (entry["value"] as? JsonPrimitive)?.isString == true } }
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
            if (!allowAgySandboxMode && transcript.provider.id == "agy" && option.isAcpModeOption() && value.content == "auto") return@mapNotNull null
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
        val thinking = id.contains("thinking", ignoreCase = true) || id.contains("high", ignoreCase = true) ||
            id.contains("xhigh", ignoreCase = true) || id.contains("medium", ignoreCase = true) ||
            id.contains("low", ignoreCase = true) || id.contains("max", ignoreCase = true)
        return AiModel(id = id, displayName = display, family = family,
            supportsThinking = thinking, description = listOfNotNull(group, description?.takeIf { it.isNotBlank() }).joinToString(" · "),
            key = id, baseName = display)
    }
    val models = if (dynamicModels.isNotEmpty()) dynamicModels.map {
        nativeModel(it.id, it.label, it.description, it.groupLabel)
    } else (legacyModels?.get("availableModels") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .mapNotNull { item -> item.text("modelId")?.let { nativeModel(it, item.text("name"), item.text("description")) } }
    // Categories affect presentation only. Preserve explicitly advertised semantics;
    // normalize known ACP permission/mode aliases so frontend controls and localization stay aligned.
    fun semanticCategory(optionId: String, category: String?): String? {
        val normalizedCategory = category?.trim()?.lowercase()
        val normalizedId = optionId.trim().lowercase()
        return when (normalizedCategory) {
            "thinking_level", "reasoning_effort", "reasoning" -> "thought_level"
            "permission", "permissions", "permission_mode", "permissionmode",
            "tool_approval", "approval", "approval_policy", "approvalpolicy",
            "sandbox", "sandbox_mode", "sandboxmode" -> "permission"
            "mode", "execution_mode", "executionmode", "agent_mode", "agentmode",
            "session_mode", "sessionmode", "collaboration_mode" -> "mode"
            null -> when (normalizedId) {
                "effort", "reasoning_effort", "reasoning", "thinking", "thinking_level", "thought_level" -> "thought_level"
                "fast", "speed", "service_tier" -> "speed"
                "permission", "permissions", "permission_mode", "permissionmode",
                "tool_approval", "approval", "approval_policy", "approvalpolicy",
                "sandbox", "sandbox_mode", "sandboxmode" -> "permission"
                "mode", LEGACY_MODE, "execution_mode", "executionmode",
                "agent_mode", "agentmode", "session_mode", "sessionmode" -> "mode"
                else -> null
            }
            else -> category
        }
    }

    // ACP servers frequently expose permission policies (Accept Edits / Bypass / YOLO / Full Access)
    // through session/set_mode or category="mode". Separate real permission presets from work modes.
    fun isPermissionPolicyChoices(choices: List<AgentControlChoice>): Boolean {
        val permissionTokens = setOf(
            "accept-edits", "accept_edits", "acceptedits", "accept edits", "accept file edits",
            "auto-edit", "auto_edit", "autoedit", "auto edit", "auto-edits", "auto edits",
            "bypass", "bypasspermissions", "bypass-permissions", "bypass_permissions", "bypass permissions",
            "dontask", "dont-ask", "dont_ask", "don't ask",
            "full-access", "full_access", "fullaccess", "full access",
            "danger-full-access", "danger_full_access", "danger full access",
            "auto-review", "auto_review", "autoreview", "auto review",
            "always-ask", "always_ask", "always ask", "request review",
            "on-request", "on_request", "on request",
            "workspace-write", "workspace_write", "workspace write",
            "full-auto", "full_auto", "fullauto", "full auto",
            "auto-approve", "auto_approve", "autoapprove", "auto approve",
            "yolo", "yolo mode", "untrusted", "never", "default permissions", "skip permissions"
        )
        return choices.any { choice ->
            choice.id.trim().lowercase() in permissionTokens ||
                choice.label.trim().lowercase() in permissionTokens
        }
    }

    val controls = options.filterNot { it === model }.mapNotNull { option ->
        val id = option.text("id") ?: return@mapNotNull null
        val choices = choices(option)
        val rawCategory = semanticCategory(id, option.text("category"))
        val resolvedCategory = if (option.text("category") == null && rawCategory == "mode" && isPermissionPolicyChoices(choices)) {
            "permission"
        } else {
            rawCategory
        }
        if (choices.isEmpty()) null else AgentControl(id, option.text("name") ?: id, selectedChoice(option), choices,
            category = resolvedCategory,
            type = if (values[id]?.values?.all { !it.isString && it.booleanOrNull != null } == true)
                AgentControlType.TOGGLE else AgentControlType.SELECT,
            description = option.text("description").orEmpty())
    }.toMutableList()
    if (options.none { it.isAcpModeOption() }) {
        setup?.obj("modes")?.let { modes ->
            val choices = (modes["availableModes"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                .mapNotNull { item -> item.text("id")?.takeUnless { !allowAgySandboxMode && transcript.provider.id == "agy" && it == "auto" }
                    ?.let { AgentControlChoice(it, item.text("name") ?: it, description = item.text("description").orEmpty()) } }
            if (choices.isNotEmpty()) {
                val isPermission = isPermissionPolicyChoices(choices)
                controls += AgentControl(
                    LEGACY_MODE,
                    if (isPermission) "权限" else "执行模式",
                    modes.text("currentModeId")?.takeUnless { !allowAgySandboxMode && transcript.provider.id == "agy" && it == "auto" },
                    choices,
                    category = if (isPermission) "permission" else "mode"
                )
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

/** A declared category takes precedence over a legacy ID. */
internal fun JsonObject.isAcpModeOption(): Boolean =
    text("category")?.let { it == "mode" } ?: (text("id") == "mode")

/** AGY's official auto mode requires its terminal sandbox. Do not guess an ID. */
internal fun JsonObject.agyNonSandboxMode(): String? {
    val config = (get("configOptions") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
        .firstOrNull { it.isAcpModeOption() }
    val ids = if (config != null) config.acpSelectEntries().mapNotNull { it.text("value") }
        else (obj("modes")?.get("availableModes") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .mapNotNull { it.text("id") }
    return listOf("default", "").firstOrNull { it in ids }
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
                (bucket["disabled"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull)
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
