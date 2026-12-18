@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.antigem.data.agent.opencode

import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import ai.antigem.data.agent.opencode.OpenCodeChatBackend.*
import kotlinx.coroutines.ExperimentalCoroutinesApi

internal fun OpenCodeChatBackend.observePermissionCatalog(): Flow<RustPermissionManager.CatalogResult?> =
    LocalServerManager.rustHostStatus
        .map { LocalServerManager.rustHostConnection().generation }
        .distinctUntilChanged()
        .flatMapLatest { generation ->
            flow {
                emit(null)
                if (generation != null) {
                    val catalog = try {
                        RustPermissionManager.catalog("opencode")
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) { null }
                    emit(catalog)
                }
            }
        }

internal fun OpenCodeChatBackend.agentChoices(agents: List<OpenCodeAgent>) = agents.map {
    AgentControlChoice(it.id, it.name.replaceFirstChar { ch -> ch.uppercase() }, it.description)
}

internal fun OpenCodeChatBackend.defaultPermissionChoice(id: String): AgentControlChoice? {
    val (label, description) = when (id) {
        OpenCodePreferences.MODE_AUTO -> R.string.agent_permission_opencode_auto_tools to
            R.string.agent_permission_opencode_auto_tools_detail
        OpenCodePreferences.MODE_DEFAULT -> R.string.agent_permission_opencode_rules to
            R.string.agent_permission_opencode_default_detail
        OpenCodePreferences.MODE_ASK -> R.string.agent_permission_ask_first to
            R.string.agent_permission_opencode_ask_tools_detail
        else -> return null
    }
    return AgentControlChoice(id, application.getString(label), application.getString(description))
}

/** Defaults change only the preferences used when creating future sessions. */
internal fun OpenCodeChatBackend.observeDefaultChatOptionsImpl(): Flow<List<AgentControl>> =
    combine(agents, prefs.agent, prefs.permissionMode, observePermissionCatalog()) { nativeAgents, selectedAgent, selectedMode, catalog ->
        listOf(
            AgentControl("permission", "新会话默认审批", selectedMode,
                catalog?.options.orEmpty().filter { it.supported }.mapNotNull { defaultPermissionChoice(it.id) },
                category = "permission", scope = AgentControlScope.GLOBAL),
            AgentControl("mode", application.getString(R.string.open_code_settings_screen_agent_for_new_chats),
                selectedAgent, agentChoices(nativeAgents), category = "mode", scope = AgentControlScope.GLOBAL)
        ).filter { it.choices.isNotEmpty() }
    }

internal fun OpenCodeChatBackend.selectDefaultChatOptionImpl(optionId: String, choiceId: String) {
    val draft = store.currentConversation.value?.takeIf {
        it.agent == AgentKind.OPENCODE && it.acpProvider == null && !it.paseo && it.id !in created
    }
    when (optionId) {
        "mode" -> if (agents.value.any { it.id == choiceId }) {
            prefs.setAgent(choiceId)
            if (draft != null) {
                _agent.value = choiceId
                if (draftVariantChoice.value == "inherit-model-variant") {
                    _variant.value = rememberedVariant(_selectedModelId.value)
                }
            }
        }
        "permission" -> if (defaultPermissionChoice(choiceId) != null) {
            prefs.setPermissionMode(choiceId)
            if (draft != null) {
                effectivePermissionMode.value = choiceId
            }
        }
    }
}

/** On-demand native capabilities for the focused model. No persistent extra subscription. */
internal fun OpenCodeChatBackend.observeChatOptionsImpl(modelId: String): Flow<List<AgentControl>> {
    val permissionChoices = observePermissionCatalog().map { catalog ->
        catalog?.shortcuts.orEmpty().mapNotNull { option ->
            defaultPermissionChoice(option.id)?.copy(permissionKind = option.kind)
        }
    }
    val permission = combine(permissionMode, permissionChoices) { mode, choices ->
        AgentControl("permission", when (mode) {
            "" -> "权限 · 待同步"
            "custom" -> "权限 · 自定义"
            else -> "权限"
        }, mode, choices, category = "permission")
    }
    val selection = combine(variant, draftVariantChoice) { actual, draftChoice -> actual to draftChoice }
    val controls = combine(chatAgents, agent, chatModelVariants, selection, permission) { agents, activeAgent, variants, selected, permissions ->
        val (activeVariant, _) = selected
        val levels = variants[modelId].orEmpty()
        buildList {
            add(AgentControl("mode", "模式", activeAgent,
                agentChoices(agents),
                category = "mode"))
            // OpenCode variants may contain arbitrary model parameters, not just reasoning.
            val reasoningLevels = levels.isNotEmpty() && levels.all { it.lowercase() in setOf("none", "minimal", "low", "medium", "high", "xhigh", "max", "maximum", "ultra") }
            if (levels.isNotEmpty()) add(AgentControl("reasoning", if (reasoningLevels) "推理" else "模型变体",
                activeVariant?.takeIf { it in levels } ?: "default-model-variant",
                listOf(AgentControlChoice("default-model-variant", "默认")) + levels.map { level ->
                    AgentControlChoice(level, level)
                }, category = if (reasoningLevels) "thought_level" else "model_config",
                placement = ai.antigem.data.agent.AgentControlPlacement.QUICK))
            add(permissions)
        }.filter { it.choices.isNotEmpty() }
    }
    val speeds = observeModelSpeeds()
    return combine(controls, speeds, chatAvailableModels) { options, nativeSpeeds, models ->
        val choices = speedChoices(modelId, nativeSpeeds, models)
        if (choices.isEmpty()) options else options + AgentControl("speed", "速度", modelId, choices, category = "speed")
    }
}

internal fun OpenCodeChatBackend.selectChatOptionImpl(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
    val conv = store.currentConversation.value
    if (conv?.id != conversationId || (conv != null &&
            (conv.agent != kind || conv.acpProvider != null || conv.paseo))) return
    when (optionId) {
        "mode" -> if (chatAgents.value.any { it.id == choiceId }) selectAgent(choiceId)
        "reasoning" -> if (_selectedModelId.value == modelId) {
            if (choiceId == "inherit-model-variant" && conv != null && conv.id !in created) {
                prefs.clearVariant(modelId)
                draftVariantChoice.value = "inherit-model-variant"
                _variant.value = rememberedVariant(modelId)
            } else if (choiceId == "default-model-variant" || choiceId in chatModelVariants.value[modelId].orEmpty()) {
                setVariant(choiceId.takeUnless { it == "default-model-variant" })
            }
        }
        "speed" -> if (_selectedModelId.value == modelId && choiceId != modelId &&
            speedChoices(modelId, currentModelSpeeds(), chatAvailableModels.value).any { it.id == choiceId }) {
            val selectedVariant = _variant.value?.takeIf { it in chatModelVariants.value[choiceId].orEmpty() }
            if (conv != null && conv.id in created) updateSessionModel(conv, choiceId, selectedVariant, expectedModel = modelId)
            else {
                val inherited = draftVariantChoice.value == "inherit-model-variant"
                selectModel(choiceId)
                if (inherited) {
                    prefs.clearVariant(choiceId)
                    draftVariantChoice.value = "inherit-model-variant"
                    _variant.value = rememberedVariant(choiceId)
                } else setVariant(selectedVariant)
            }
        }
        "permission" -> if (choiceId in setOf(OpenCodePreferences.MODE_ASK, OpenCodePreferences.MODE_DEFAULT, OpenCodePreferences.MODE_AUTO))
            setPermissionMode(choiceId)
    }
}

internal suspend fun OpenCodeChatBackend.readSlashInventory(location: OpenCodeBridgeClient.McpLocation): SlashInventory {
    val commands = client.get("/command", location).getOrThrow().obj()?.a("data")
        ?: error("OpenCode 未返回命令列表。")
    val skills = client.get("/skill", location).getOrThrow().obj()?.a("data")
        ?: error("OpenCode 未返回技能列表。")
    val cmdItems = commands.mapNotNull { it.obj() }.mapNotNull { c ->
        val n = c.str("name") ?: return@mapNotNull null
        ai.antigem.data.remote.SlashCommandItem(n, "/$n", c.str("description").orEmpty(), type = "command")
    }
    val skillItems = skills.mapNotNull { it.obj() }.mapNotNull { sk ->
        val id = sk.str("id") ?: return@mapNotNull null
        if (cmdItems.any { it.name == id }) return@mapNotNull null
        ai.antigem.data.remote.SlashCommandItem(id, "/$id",
            sk.str("description").orEmpty().lines().firstOrNull { it.isNotBlank() }.orEmpty(),
            type = "skill", argumentHint = "要做什么")
    }
    return SlashInventory(cmdItems + skillItems.sortedBy { it.name.lowercase() },
        cmdItems.map { it.name }.toSet(), skillItems.map { it.name }.toSet())
}

internal suspend fun OpenCodeChatBackend.slashLocation(conv: Conversation?): OpenCodeBridgeClient.McpLocation {
    val sessionId = conv?.id?.takeIf { it in created }
    val binding = client.catalogLocation(sessionId)
    val dir = if (conv != null) workspacePath(conv)
        else ai.antigem.data.agent.activeWorkspaceUri().removePrefix("file://").takeIf { it.startsWith("/") }
    return OpenCodeBridgeClient.McpLocation(dir, binding.base, binding.native, binding.runtimeId, binding.connection)
}

internal fun OpenCodeChatBackend.refreshSlashCommandsImpl() {
    slashJob?.cancel()
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
    _slashCommands.value = emptyList()
    slashJob = backendScope.launch {
        delay(300)
        try {
            val location = slashLocation(conv)
            val inventory = readSlashInventory(location)
            client.verifyLocation(location)
            val current = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
            if (current?.id != conv?.id || current?.workspaceUri != conv?.workspaceUri) return@launch
            val compact = if (conv != null && conv.id in created && location.isNativeConnected)
                listOf(ai.antigem.data.remote.SlashCommandItem("compact", "/compact", "原生上下文压缩", "command"))
                else emptyList()
            _slashCommands.value = (compact + inventory.items).distinctBy { it.command }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Do not advertise stale commands after a failed native catalogue read.
        }
    }
}

internal suspend fun OpenCodeChatBackend.resolveRustPermissionRules(mode: String, agent: String): Result<JsonArray?> =
    RustPermissionManager.openCodePermissionRules(application, mode, agent).mapCatching { array ->
        array?.let { Json.parseToJsonElement(it.toString()).jsonArray }
    }

internal fun OpenCodeChatBackend.selectAgentImpl(agentId: String) {
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
    if (conv == null || conv.id !in created) {
        _agent.value = agentId
        prefs.setAgent(agentId)
        if (draftVariantChoice.value == "inherit-model-variant") _variant.value = rememberedVariant(_selectedModelId.value)
        return
    }
    updateNativeControls(conv.id) { location ->
        // Preserve the real current permission preset from this native session.
        val mode = readNativeControlState(conv.id, location)?.mode ?: return@updateNativeControls
        val hasPreset = defaultPermissionChoice(mode) != null
        val sessionRules = if (hasPreset) {
            resolveRustPermissionRules(mode, agentId).getOrElse { err ->
                _toasts.tryEmit("无法解析 OpenCode 权限规则：${err.message}")
                return@updateNativeControls
            }
        } else null
        if (!isCurrentNativeSession(conv.id) || !ownsFocusedSession(location)) return@updateNativeControls
        val result = client.post("/session/${conv.id}/agent", buildJsonObject { put("agent", agentId) }, location)
        if (result.isFailure) {
            _toasts.tryEmit("无法切换到 $agentId：${result.exceptionOrNull()?.message}")
            return@updateNativeControls
        }
        // Complete the same native action on its pinned route; no permission command can interleave.
        if (hasPreset) {
            client.api("PATCH", "/session/${conv.id}", buildJsonObject {
                put("permissions", sessionRules ?: JsonArray(emptyList()))
            }, location).onFailure { _toasts.tryEmit("无法同步审批设置：${it.message}") }
        }
        if (!refreshEffectivePermission(conv.id, location) && isCurrentNativeSession(conv.id))
            _toasts.tryEmit("Agent 已切换，实际会话设置暂未确认。")
    }
}

private data class OpenCodeControlState(val agent: String, val mode: String)

private suspend fun OpenCodeChatBackend.readNativeControlState(
    id: String, location: OpenCodeBridgeClient.McpLocation, confirmed: JsonObject? = null,
): OpenCodeControlState? {
    val session = confirmed ?: client.get("/session/$id", location).getOrNull().obj().o("data") ?: return null
    if (session.str("id") != id) return null
    val agent = session.str("agent")?.takeIf { it.isNotBlank() } ?: return null
    val rules = (session["permissions"] as? JsonArray)?.let { org.json.JSONArray(it.toString()) }
    val mode = RustPermissionManager.openCodeEffectiveMode(application, rules, agent).getOrElse { return null }
    return OpenCodeControlState(agent, mode.orEmpty())
}

internal suspend fun OpenCodeChatBackend.refreshEffectivePermission(id: String, location: OpenCodeBridgeClient.McpLocation,
    confirmed: JsonObject? = null): Boolean {
    val sequence = ++permissionReadSequence
    val native = readNativeControlState(id, location, confirmed) ?: return false
    currentCoroutineContext().ensureActive()
    if (sequence == permissionReadSequence && isCurrentNativeSession(id) && ownsFocusedSession(location)) {
        _agent.value = native.agent
        effectivePermissionMode.value = native.mode
    }
    return true
}

internal fun OpenCodeChatBackend.scheduleEffectivePermission(id: String, scope: OpenCodeBridgeClient.McpLocation,
    confirmed: JsonObject? = null) {
    effectivePermissionJob?.cancel()
    permissionReadSequence++
    effectivePermissionJob = backendScope.launch(worker) {
        if (isCurrentNativeSession(id) && ownsFocusedSession(scope))
            refreshEffectivePermission(id, scope, confirmed)
    }
}

internal fun OpenCodeChatBackend.setPermissionModeImpl(mode: String) {
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
    if (conv == null || conv.id !in created) {
        val agent = _agent.value
        backendScope.launch(worker) {
            if (resolveRustPermissionRules(mode, agent).isSuccess) {
                prefs.setPermissionMode(mode)
                if (store.currentConversation.value?.id == conv?.id) effectivePermissionMode.value = mode
            } else _toasts.tryEmit("无法解析审批规则。")
        }
        return
    }
    updateNativeControls(conv.id) { location ->
        // Resolve the preset against the agent that won the preceding native setting change.
        val agent = readNativeControlState(conv.id, location)?.agent ?: return@updateNativeControls
        val sessionRules = resolveRustPermissionRules(mode, agent).getOrElse { err ->
            _toasts.tryEmit("无法解析审批规则：${err.message}")
            return@updateNativeControls
        }
        if (!isCurrentNativeSession(conv.id) || !ownsFocusedSession(location)) return@updateNativeControls
        val result = client.api("PATCH", "/session/${conv.id}", buildJsonObject {
            put("permissions", sessionRules ?: JsonArray(emptyList()))
        }, location)
        if (result.isSuccess) {
            val confirmed = result.getOrNull().obj().o("data")?.takeIf {
                it.str("id") == conv.id && it.str("agent") != null && it["permissions"] is JsonArray
            }
            if (!refreshEffectivePermission(conv.id, location, confirmed) && isCurrentNativeSession(conv.id))
                _toasts.tryEmit("审批设置已提交，实际权限暂未确认。")
        } else _toasts.tryEmit("无法更改审批设置：${result.exceptionOrNull()?.message}")
    }
}

/** [decision]: "once", "always" or "reject". */
internal fun OpenCodeChatBackend.replyPermissionImpl(requestId: String, decision: String, message: String? = null) {
    backendScope.launch(worker) {
        val perm = transcript.pendingPermissions[requestId] ?: return@launch
        val sid = perm.sessionId
        val scope = permissionScope
        if (scope == null || !isCurrentNativeSession(sid) || decision !in setOf("once", "always", "reject")) {
            _toasts.tryEmit("审批状态尚未同步，请刷新后再操作。")
            if (isCurrentNativeSession(sid)) reload(sid)
            return@launch
        }
        val key = sid to requestId
        if (!pendingInteractionRequests.add(key)) return@launch
        try {
            val pending = client.get("/session/$sid/permission", scope).getOrThrow().obj().a("data")
                ?: error("无法确认待审批请求。")
            check(pending.any { it.obj()?.let({ permissionOf(it) }) == perm } &&
                isCurrentNativeSession(sid) && permissionScope == scope &&
                transcript.pendingPermissions[requestId] == perm) { "审批请求已变化，请重新审阅。" }
            client.post("/session/$sid/permission/$requestId/reply", buildJsonObject {
                put("decision", decision)
                if (!message.isNullOrBlank()) put("message", message)
            }, scope).getOrThrow()
            if (isCurrentNativeSession(sid) && permissionScope == scope) {
                transcript.removePermission(requestId, rejected = decision == "reject")
                emitNow()
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            _toasts.tryEmit("审批结果未确认：${e.message}。请检查状态，不会自动重试。")
        } finally {
            pendingInteractionRequests.remove(key)
            if (isCurrentNativeSession(sid) && permissionScope == scope) reload(sid, scope)
        }
    }
}

internal fun OpenCodeChatBackend.permissionForTool(toolCallId: String, action: (String) -> Unit) {
    backendScope.launch(worker) {
        transcript.pendingPermissions.values
            .firstOrNull { it.toolCallId != null && OpenCodeTranscript.safeId(it.toolCallId) == toolCallId }
            ?.let { action(it.id) }
    }
}

internal fun OpenCodeChatBackend.submitChoicesImpl(toolCall: ToolCall, responses: List<AskQuestionResponseItemDto>) {
    backendScope.launch(worker) {
        val form = transcript.pendingForms.values.firstOrNull { OpenCodeTranscript.formToolId(it.id) == toolCall.id } ?: return@launch
        if (!form.isQuestion) return@launch
        val questions = toolCall.questionnaire?.questions.orEmpty()
        if (questions.map { it.id } != form.questionKeys ||
            questions.size != responses.size ||
            questions.zip(responses).any { (q, r) -> q.prompt != r.question }) {
            _toasts.tryEmit("表单已变化，请重新审阅。")
            return@launch
        }
        val answer = buildJsonObject {
            for ((q, r) in questions.zip(responses)) {
                if (r.skipped == true) continue
                val key = q.id
                val field = form.fields.firstOrNull { it.str("key") == key } ?: return@launch
                val picked = r.selectedOptionIds.orEmpty()
                val write = r.writeInResponse?.trim().orEmpty()
                // OpenCode's native question dock omits unanswered fields and deduplicates custom choices.
                if (picked.isEmpty() && write.isBlank()) continue
                when (field.str("type")) {
                    "multiselect" -> put(key, buildJsonArray {
                        (picked + listOfNotNull(write.takeIf { it.isNotBlank() })).distinct()
                            .forEach { add(JsonPrimitive(it)) }
                    })
                    "boolean" -> picked.firstOrNull()?.let { put(key, it == "true") }
                    "integer" -> {
                        val number = write.toLongOrNull()
                        if (number == null) {
                            _toasts.tryEmit("请输入有效的整数：${q.prompt}")
                            return@launch
                        }
                        put(key, number)
                    }
                    "number" -> {
                        val number = write.toDoubleOrNull()?.takeIf { it.isFinite() }
                        if (number == null) {
                            _toasts.tryEmit("请输入有效的数字：${q.prompt}")
                            return@launch
                        }
                        put(key, number)
                    }
                    else -> {
                        val v = write.ifBlank { picked.joinToString(", ") }
                        if (v.isNotBlank()) put(key, v)
                    }
                }
            }
        }
        settleForm(form, answer)
    }
}

internal fun OpenCodeChatBackend.cancelChoicesImpl(toolCall: ToolCall) {
    backendScope.launch(worker) {
        val form = transcript.pendingForms.values.firstOrNull { OpenCodeTranscript.formToolId(it.id) == toolCall.id } ?: return@launch
        settleForm(form, null)
    }
}

internal fun OpenCodeChatBackend.replyNativeFormImpl(form: OpenCodeTranscript.Form, answer: JsonObject?) {
    backendScope.launch(worker) {
        if (form.isQuestion || transcript.pendingForms[form.id] !== form) return@launch
        if (answer != null && ai.antigem.data.agent.acp.AcpElicitationForm.fromOpenCode(form.title, form.fields)?.accepts(answer) != true) {
            _toasts.tryEmit("表单内容无效，请检查原生字段。")
            return@launch
        }
        settleForm(form, answer)
    }
}

internal suspend fun OpenCodeChatBackend.settleForm(form: OpenCodeTranscript.Form, answer: JsonObject?) {
    val sid = form.sessionId
    val scope = formScope
    if (scope == null || !isCurrentNativeSession(sid)) {
        _toasts.tryEmit("表单状态尚未同步，请等待原生事件重新连接。")
        return
    }
    if (transcript.pendingForms[form.id] !== form) return
    val key = sid to OpenCodeTranscript.formToolId(form.id)
    if (key in _submittingForms.value) return
    _submittingForms.value += key
    try {
        // The native form ID, session and captured generation identify the write.
        // Native reply/cancel validates the pending form; do not reread the whole session.
        val route = "/session/$sid/form/${form.id}"
        if (answer == null) client.api("DELETE", route, location = scope).getOrThrow()
        else client.post("$route/reply", buildJsonObject { put("answer", answer) }, scope).getOrThrow()
        if (isCurrentNativeSession(sid) && formScope == scope && transcript.pendingForms[form.id] === form) {
            transcript.removeForm(form.id)
            emitNow()
        }
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        if (!isCurrentNativeSession(sid) || formScope != scope || transcript.pendingForms[form.id] !== form) return
        // A failed HTTP reply may have been accepted before the connection broke.
        // Recover only the native form state, and never replay a write automatically.
        val pending = client.get("/session/$sid/form", scope).getOrNull().obj().a("data")
        if (!isCurrentNativeSession(sid) || formScope != scope || transcript.pendingForms[form.id] !== form) return
        if (pending != null) {
            val item = pending.mapNotNull { it.obj() }.firstOrNull {
                it.str("id") == form.id && it.str("sessionID") == sid &&
                    it.o("state").str("status") == "pending"
            }
            if (item == null) {
                transcript.removeForm(form.id)
                emitNow()
                return
            }
            val fields = item.a("fields").orEmpty().mapNotNull { it.obj() }
            if (fields != form.fields) {
                transcript.addForm(OpenCodeTranscript.Form(form.id, sid, item.str("title").orEmpty(),
                    fields, item.o("metadata") ?: JsonObject(emptyMap())))
                emitNow()
            }
        }
        _toasts.tryEmit("OpenCode 表单操作未确认：${e.message}。不会自动重试。")
    } finally {
        _submittingForms.value -= key
    }
}
