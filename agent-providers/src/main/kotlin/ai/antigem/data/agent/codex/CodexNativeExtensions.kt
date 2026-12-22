package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.data.agent.codex.CodexChatBackend.*
import ai.antigem.data.agent.codex.CodexChatBackend.Companion.BUILTIN_COMMANDS

internal suspend fun CodexChatBackend.existingBackgroundTerminalBinding(threadId: String) : RustCodexRuntime.Binding? =
    if (!client.usesRustRuntime()) null else
        checkNotNull(RustCodexRuntime.existingBinding(application, checkNotNull(client.runtimeIdForThread(threadId)) {
            "无法确认 Codex 会话所属运行环境。"
        })) { "当前 Codex 实例未连接，无法查询后台终端。" }

internal suspend fun CodexChatBackend.nativeBackgroundTerminalsImpl(threadId: String, binding: RustCodexRuntime.Binding?) : Result<List<NativeBackgroundTerminal>> = runCatching {
    requireCurrentCodexThread(threadId)
    if (threadId !in created) return@runCatching emptyList()
    val pinned = binding ?: existingBackgroundTerminalBinding(threadId)
    val values = linkedMapOf<String, NativeBackgroundTerminal>()
    val seen = mutableSetOf<String>()
    var cursor: String? = null
    repeat(10) {
        val response = client.rpc("thread/backgroundTerminals/list", buildJsonObject {
            put("threadId", threadId)
            put("limit", 100)
            cursor?.let { put("cursor", it) }
        }, binding = pinned).getOrThrow().obj()
        requireCurrentCodexThread(threadId)
        val page = response.a("data") ?: error("Invalid background terminal response")
        check(page.size <= 100)
        for (entry in page.mapNotNull { it.obj() }) {
            val processId = entry.str("processId") ?: continue
            val itemId = entry.str("itemId") ?: continue
            values[processId] = NativeBackgroundTerminal(itemId, processId, entry.str("command").orEmpty(),
                entry.str("cwd").orEmpty(), entry.long("osPid"),
                entry.str("cpuPercent")?.toDoubleOrNull(), entry.long("rssKb"), pinned?.generation)
        }
        val next = response.str("nextCursor")
        if (next.isNullOrBlank() || next == "null") return@runCatching values.values.toList()
        check(seen.add(next)) { "Repeated background terminal cursor" }
        cursor = next
    }
    error("Background terminal discovery exceeded 10 pages")
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexChatBackend.terminateNativeBackgroundTerminalImpl(threadId: String, terminal: NativeBackgroundTerminal) : Result<Boolean> = runCatching {
    requireCurrentCodexThread(threadId)
    val binding = existingBackgroundTerminalBinding(threadId)
    check(terminal.generation == binding?.generation) { "Codex 实例已重启，请重新查询后台终端。" }
    val current = nativeBackgroundTerminals(threadId, binding).getOrThrow().singleOrNull {
        it.processId == terminal.processId && it.itemId == terminal.itemId && it.command == terminal.command
    } ?: error("后台终端已经结束或发生变化。")
    requireCurrentCodexThread(threadId)
    client.rpc("thread/backgroundTerminals/terminate", buildJsonObject {
        put("threadId", threadId)
        put("processId", current.processId)
    }, binding = binding).getOrThrow().obj().str("terminated")?.toBooleanStrictOrNull() ?: error("Invalid termination response")
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexChatBackend.cleanNativeBackgroundTerminalsImpl(threadId: String) : Result<Unit> = runCatching {
    requireCurrentCodexThread(threadId)
    check(threadId in created) { "当前会话尚未创建" }
    val binding = existingBackgroundTerminalBinding(threadId)
    client.rpc("thread/backgroundTerminals/clean", buildJsonObject {
        put("threadId", threadId)
    }, binding = binding).getOrThrow()
    Unit
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal fun CodexChatBackend.nativeChildStatus(status: JsonObject?, latestTurn: JsonObject? = null) : String =
    when (val type = status.str("type")) {
        "active" -> {
            val flags = status.a("activeFlags").orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
            when {
                "waitingOnApproval" in flags -> "waitingOnApproval"
                "waitingOnUserInput" in flags -> "waitingOnUserInput"
                else -> "active"
            }
        }
        "idle", "notLoaded" -> when (val outcome = latestTurn.str("status")) {
            "completed", "failed", "interrupted" -> outcome
            else -> type
        }
        else -> type ?: "unknown"
    }

internal fun CodexChatBackend.rememberNativeChild(id: String, parentId: String) {
    if (id != parentId && nativeChildParents.size < 2048) nativeChildParents[id] = parentId
}

internal fun CodexChatBackend.invalidateNativeChildren(parentId: String?) {
    if (parentId != null && parentId == wantedId)
        _nativeChildrenRevision.update { it + 1 }
}

internal fun CodexChatBackend.observeNativeChildEvent(method: String, p: JsonObject, tid: String?) {
    val parent = wantedId ?: return
    if (method == "thread/started") {
        val thread = p.o("thread")
        val id = thread.str("id")
        val owner = nativeParentId(thread)
        if (id != null && owner == parent) {
            rememberNativeChild(id, parent)
            invalidateNativeChildren(parent)
        }
    }
    if (tid == parent && method in setOf("item/started", "item/completed")) {
        val item = p.o("item")
        if (item.str("type") in setOf("collabAgentToolCall", "subAgentActivity")) {
            invalidateNativeChildren(parent)
        }
    }
    if (tid != null && nativeChildParents[tid] == parent &&
        method in setOf("thread/status/changed", "thread/archived", "thread/unarchived",
            "thread/deleted", "thread/name/updated", "turn/started", "turn/completed", "item/completed")) {
        invalidateNativeChildren(parent)
    }
}

internal suspend fun CodexChatBackend.nativeChildrenImpl(parentId: String) : Result<NativeChildInventory> = runCatching {
    requireCurrentCodexThread(parentId)
    if (parentId !in created) return@runCatching NativeChildInventory(emptyList(), false)
    val binding = client.captureLocalBinding(parentId)
    val children = linkedMapOf<String, NativeChild>()
    var truncated = false
    var nativeParentFilter = true
    for (archived in listOf(false, true)) {
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        suspend fun page() = client.rpc("thread/list", buildJsonObject {
            put("limit", 100)
            put("archived", archived)
            put("sourceKinds", buildJsonArray { add(JsonPrimitive("subAgentThreadSpawn")) })
            put("modelProviders", JsonArray(emptyList()))
            if (nativeParentFilter) put("parentThreadId", parentId)
            cursor?.let { put("cursor", it) }
        }, timeoutMs = 10_000, binding = binding)
        for (pageIndex in 0 until 10) {
            var response = page()
            // Older servers may reject the experimental relationship filter.
            // The existing ancestry check also covers servers that ignore it.
            if (nativeParentFilter && cursor == null &&
                (response.exceptionOrNull() as? CodexRpcException)?.code == -32602) {
                nativeParentFilter = false
                response = page()
            }
            val result = response.getOrThrow().obj()
            requireCurrentCodexThread(parentId)
            val page = result.a("data") ?: error("Invalid child thread list")
            check(page.size <= 100) { "Unexpected child thread page size" }
            for (thread in page.mapNotNull { it.obj() }) {
                if (nativeParentId(thread) != parentId) continue
                val child = conversationOf(thread, archived) ?: continue
                client.rememberThreadBinding(child.id, binding)
                rememberNativeChild(child.id, parentId)
                children[child.id] = NativeChild(child.id, child.title, child.subagentRole,
                    child.modelId.takeIf { it.isNotBlank() }, nativeChildStatus(thread.o("status")), archived)
            }
            val next = result.str("nextCursor")
            if (next.isNullOrBlank() || next == "null") break
            check(seen.add(next)) { "Repeated child thread cursor" }
            cursor = next
            if (pageIndex == 9) truncated = true
        }
    }
    NativeChildInventory(children.values.toList(), truncated)
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexChatBackend.nativeChildHistoryImpl(parentId: String, childId: String) : Result<NativeChildHistory> = runCatching {
    requireCurrentCodexThread(parentId)
    check(childId.isNotBlank() && childId != parentId)
    val binding = client.captureLocalBinding(parentId)
    val thread = client.rpc("thread/read", buildJsonObject {
        put("threadId", childId)
    }, timeoutMs = 10_000, binding = binding).getOrThrow().obj().o("thread")
    check(thread.str("id") == childId && nativeParentId(thread) == parentId) {
        "无法确认子 Agent 属于当前会话。"
    }
    client.rememberThreadBinding(childId, binding)
    rememberNativeChild(childId, parentId)
    val turns = mutableListOf<JsonObject>()
    var cursor: String? = null
    val seen = mutableSetOf<String>()
    var truncated = false
    for (pageIndex in 0 until 4) {
        requireCurrentCodexThread(parentId)
        val response = client.rpc("thread/turns/list", buildJsonObject {
            put("threadId", childId)
            put("limit", 30)
            put("itemsView", "full")
            put("sortDirection", "desc")
            cursor?.let { put("cursor", it) }
        }, timeoutMs = 10_000, binding = binding).getOrThrow().obj()
        val page = response.a("data") ?: error("Invalid child history")
        check(page.size <= 30)
        turns.addAll(page.mapNotNull { it.obj() })
        val next = response.str("nextCursor")
        if (next.isNullOrBlank() || next == "null") break
        check(seen.add(next)) { "Repeated child history cursor" }
        cursor = next
        if (pageIndex == 3) truncated = true
    }
    requireCurrentCodexThread(parentId)
    val transcript = CodexTranscript(childId, application)
    transcript.model = thread.str("model")
    transcript.loadHistory(turns.asReversed(), thread.o("status").str("type") == "active")
    NativeChildHistory(transcript.toChatMessages(childId, emptySet(), null), truncated,
        nativeChildStatus(thread.o("status"), turns.firstOrNull()))
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

/**
 * Inspect user/project rule files in the exact local Codex runtime.
 * This is a file inventory, not a claim to enumerate every managed policy.
 */
internal fun CodexChatBackend.ruleCwd() : String? = store.currentConversation.value
    ?.takeIf { it.agent == AgentKind.CODEX }?.let { executionDirectory(it) }

internal suspend fun <T : Any> CodexChatBackend.withRuleBinding(action: suspend (RustCodexRuntime.Binding) -> T) : T =
    kotlinx.coroutines.withTimeoutOrNull(30_000L) {
        RustCodexRuntime.withExistingBinding(application, action = action)
    } ?: error("规则操作超时，请刷新后重试。")

internal suspend fun CodexChatBackend.ruleDirectories(binding: RustCodexRuntime.Binding, cwd: String?) : Map<String, String> {
    val layers = client.readOnBinding(binding, "config/read", buildJsonObject {
        put("includeLayers", true)
        cwd?.let { put("cwd", it) }
    }, timeoutMs = 5_000).obj().a("layers") ?: error("当前服务未返回配置层。")
    val dirs = linkedMapOf<String, String>()
    for (layer in layers.mapNotNull { it.obj() }) {
        val name = layer.o("name")
        val type = name.str("type") ?: continue
        val folder = when (type) {
            "user" -> name.str("file")?.substringBeforeLast('/')
            "project" -> name.str("dotCodexFolder")
            else -> null
        }?.takeIf { it.startsWith("/") && it.isNotBlank() } ?: continue
        if (!layer.str("disabledReason").isNullOrBlank()) continue
        dirs[folder.trimEnd('/') + "/rules"] = type
    }
    return dirs
}

internal suspend fun CodexChatBackend.ruleInventory(binding: RustCodexRuntime.Binding) : NativeRuleInventory {
    val cwd = ruleCwd()
    val dirs = ruleDirectories(binding, cwd)
    val found = linkedMapOf<String, NativeRuleFile>()
    val diagnostics = mutableListOf<String>()
    var truncated = dirs.size > 4
    for ((dir, type) in dirs.entries.take(4)) {
        val response = runCatching {
            client.readOnBinding(binding, "fs/readDirectory", buildJsonObject { put("path", dir) }, timeoutMs = 4_000)
        }
        if (response.isFailure) {
            val error = response.exceptionOrNull()
            if (error is kotlinx.coroutines.CancellationException) throw error
            diagnostics.add("$dir：${error?.message ?: "无法读取目录"}")
            continue
        }
        val entries = response.getOrThrow().obj().a("entries") ?: error("Invalid rule directory response")
        for (entry in entries.mapNotNull { it.obj() }) {
            val fileName = entry.str("fileName") ?: continue
            if (!fileName.endsWith(".rules") || fileName.contains('/') || fileName.contains('\\') ||
                fileName.contains('\u0000') || entry.str("isFile") != "true") continue
            if (found.size >= 64) { truncated = true; break }
            val path = "$dir/$fileName"
            found[path] = NativeRuleFile(path, type, binding.bindingId, cwd)
        }
        if (found.size >= 64) break
    }
    check(ruleCwd() == cwd) { "工作目录已切换，请刷新。" }
    return NativeRuleInventory(found.values.toList(), diagnostics, truncated)
}

internal suspend fun CodexChatBackend.checkRuleFile(binding: RustCodexRuntime.Binding, file: NativeRuleFile) {
    check(file.bindingId == binding.bindingId && ruleCwd() == file.cwd) {
        "运行环境或工作目录已切换，请刷新。"
    }
    val name = file.path.substringAfterLast('/')
    val dir = file.path.substringBeforeLast('/')
    check(name.endsWith(".rules") && !name.contains('\\') && '\u0000' !in name &&
        ruleDirectories(binding, file.cwd)[dir] == file.layer) {
        "规则文件不再属于当前配置层，请刷新。"
    }
    val meta = client.readOnBinding(binding, "fs/getMetadata", buildJsonObject { put("path", file.path) },
        timeoutMs = 4_000).obj()
    check(meta.str("isFile") == "true" && meta.str("isSymlink") == "false") { "不读取非普通文件或符号链接。" }
    val size = meta.long("sizeBytes") ?: error("服务未返回文件大小，无法安全读取。")
    check(size in 0..262144) { "规则文件超过 256 KiB 的检查上限。" }
}

internal suspend fun CodexChatBackend.readRuleText(binding: RustCodexRuntime.Binding, file: NativeRuleFile) : String {
    val encoded = client.readOnBinding(binding, "fs/readFile", buildJsonObject { put("path", file.path) },
        timeoutMs = 4_000).obj().str("dataBase64") ?: error("Invalid rule file response")
    check(encoded.length <= 350000) { "规则文件过大。" }
    val bytes = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
    check(bytes.size <= 262144)
    // Do not silently replace invalid UTF-8: the displayed text must match the policy input.
    return Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
}

internal suspend fun CodexChatBackend.nativeRuleTextImpl(file: NativeRuleFile) : Result<String> = runCatching {
    withRuleBinding { binding ->
        checkRuleFile(binding, file)
        readRuleText(binding, file).also {
            check(ruleCwd() == file.cwd) { "工作目录已切换，请刷新。" }
        }
    }
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexChatBackend.evaluateNativeRuleImpl(file: NativeRuleFile, expectedText: String, tokens: List<String>) : Result<NativeRuleEvaluation> = runCatching {
    check(tokens.isNotEmpty() && tokens.size <= 64 && tokens.all { it.isNotEmpty() && it.length <= 4096 && '\u0000' !in it })
    withRuleBinding { binding ->
        checkRuleFile(binding, file)
        check(readRuleText(binding, file) == expectedText) { "规则内容已变化，请重新查看。" }
        val result = binding.runtime.executeArgv(
            listOf(binding.executable, "execpolicy", "check", "--rules", file.path, "--") + tokens,
            timeoutSeconds = 10, workingDir = file.cwd ?: binding.runtime.homePath, environment = binding.environment
        )
        check(ruleCwd() == file.cwd && readRuleText(binding, file) == expectedText) {
            "校验期间规则或工作目录发生变化，请刷新。"
        }
        check(result.exitCode == 0) { result.output.take(4096).ifBlank { "官方规则校验失败（${result.exitCode}）" } }
        val raw = kotlinx.serialization.json.Json.parseToJsonElement(result.output).obj() ?: error("Invalid execpolicy result")
        val matches = raw.a("matchedRules") ?: error("Missing matchedRules")
        NativeRuleEvaluation(raw.str("decision"), matches.toString())
    }
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexChatBackend.nativeExtensionScope(settingsTarget: String? = null) : Pair<RustCodexRuntime.Binding?, String?> {
    val conversation = if (settingsTarget == null) store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX && !it.paseo && it.acpProvider == null && !it.isCloud } else null
    val binding = if (settingsTarget != null) mcpBinding(null, settingsTarget) else client.captureLocalBinding(conversation?.id)
    val project = ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf { it.startsWith("/") }
    val cwd = conversation?.let { executionDirectory(it, binding?.runtime) }
        ?: project?.let { path -> binding?.runtime?.let { ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(application, it, path) } ?: path }
    return binding to cwd
}

internal fun CodexChatBackend.nativePluginSettingsCwdImpl(binding: RustCodexRuntime.Binding?) : String? {
    val path = ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")
        ?.takeIf { it.startsWith("/") } ?: return null
    return binding?.runtime?.let { ai.antigem.data.local.RuntimeEnvironments.projectPathForRuntime(application, it, path) } ?: path
}

internal suspend fun CodexChatBackend.nativeSkillsImpl(force: Boolean, settingsTarget: String?) : Result<List<NativeSkill>> = runCatching {
    val (binding, cwd) = nativeExtensionScope(settingsTarget)
    val res = client.rpc("skills/list", buildJsonObject {
        cwd?.let { put("cwds", JsonArray(listOf(JsonPrimitive(it)))) }
        if (force) put("forceReload", true)
    }, binding = binding).getOrThrow()
    if (settingsTarget != null) checkMcpSettingsBinding(binding, settingsTarget)
    val entries = res.obj().a("data") ?: error("Codex returned no skills inventory.")
    entries.mapNotNull { it.obj() }.flatMap { entry ->
        entry.a("skills").orEmpty().mapNotNull { it.obj() }
    }.mapNotNull { skill ->
        val name = skill.str("name") ?: return@mapNotNull null
        val path = skill.str("path") ?: return@mapNotNull null
        NativeSkill(name, path, skill.o("interface").str("shortDescription")?.ifBlank { null }
            ?: skill.str("shortDescription")?.ifBlank { null }
            ?: skill.str("description").orEmpty(), skill.str("scope"),
            skill.str("enabled")?.toBooleanStrictOrNull(), skill.str("pluginId"), skill.o("interface").str("defaultPrompt"))
    }.distinctBy { it.path }
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexChatBackend.setNativeSkillEnabledImpl(path: String, enabled: Boolean, settingsTarget: String) : Result<Unit> = runCatching {
    val binding = mcpBinding(null, settingsTarget)
    client.rpc("skills/config/write", buildJsonObject {
        put("path", path)
        put("enabled", enabled)
    }, binding = binding).getOrThrow()
    refreshSkills(force = true)
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

/** Native plugin IDs and configured MCP server names; no second plugin registry. */
internal suspend fun CodexChatBackend.nativeExtensionItems() : List<ai.antigem.data.remote.SlashCommandItem> {
    val (binding, cwd) = nativeExtensionScope()
    val params = buildJsonObject {
        cwd?.let { put("cwds", JsonArray(listOf(JsonPrimitive(it)))) }
    }
    val plugins = client.rpc("plugin/installed", params, binding = binding).getOrNull()?.obj()
        .a("marketplaces").orEmpty().flatMap { market ->
            market.obj().a("plugins").orEmpty().flatMap pluginEntry@ { entry ->
                val plugin = entry.obj() ?: return@pluginEntry emptyList()
                val id = plugin.str("id") ?: return@pluginEntry emptyList()
                val name = plugin.str("name") ?: return@pluginEntry emptyList()
                if (plugin.str("installed") != "true" || plugin.str("enabled") != "true" ||
                    plugin.str("availability") == "DISABLED_BY_ADMIN" ||
                    !CodexExtensionSelection.validPluginId(id)) return@pluginEntry emptyList()
                val item = ai.antigem.data.remote.SlashCommandItem(
                    name = name, command = "/plugin:$id",
                    description = plugin.o("interface").str("shortDescription").orEmpty(),
                    type = "plugin", pluginName = id, path = "plugin://$id"
                )
                val starters = plugin.o("interface").a("defaultPrompt").orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { prompt -> prompt.isNotBlank() } }
                listOf(item) + starters.mapIndexed { index, prompt ->
                    item.copy(command = "${item.command}:${index + 1}", argumentHint = prompt)
                }
            }
        }.distinctBy { it.command }
    val mcp = configuredMcpServers(binding, cwd).getOrNull().orEmpty().mapNotNull { (name, config) ->
        if (config.obj()?.get("enabled") == JsonPrimitive(false) ||
            !CodexExtensionSelection.validName(name)) return@mapNotNull null
        ai.antigem.data.remote.SlashCommandItem(
            name = name, command = "/mcp:$name", description = "Codex MCP 服务",
            type = "mcp", path = name
        )
    }
    return plugins + mcp
}

internal fun CodexChatBackend.refreshSkillsImpl(force: Boolean, includeExtensions: Boolean) {
    skillsJob?.cancel()
    skillPaths = emptyMap()
    _slashCommands.value = BUILTIN_COMMANDS
    val conversation = store.currentConversation.value
    val origin = modelCatalogScope()
    fun sameScope(): Boolean {
        val current = store.currentConversation.value
        return current?.id == conversation?.id && current?.workingDirectory == conversation?.workingDirectory &&
            current?.workspaceUri == conversation?.workspaceUri && modelCatalogScope() == origin
    }
    skillsJob = backendScope.launch {
        val skills = nativeSkills(force).getOrNull().orEmpty().filter { it.enabled != false }
        if (!sameScope()) return@launch
        // A typed shortcut is only safe when the native name is unambiguous.
        skillPaths = skills.groupBy { it.name }.filterValues { it.size == 1 }
            .mapValues { it.value.single().path }
        val commands = BUILTIN_COMMANDS + skills.map { skill ->
            ai.antigem.data.remote.SlashCommandItem(
                name = skill.name, command = "/${skill.name}",
                description = skill.description, pluginName = skill.pluginId, path = skill.path,
                type = "skill", argumentHint = skill.defaultPrompt.orEmpty()
            )
        }
        _slashCommands.value = commands
        if (includeExtensions) {
            val extensions = nativeExtensionItems()
            if (sameScope()) _slashCommands.value = commands + extensions
        }
    }
}

/** Runs a Codex command typed as a message ("/compact", "/review …", "/fork"); false when it is not one. */
internal fun CodexChatBackend.runCommand(conv: Conversation, text: String) : Boolean {
    if (!text.startsWith("/")) return false
    val name = text.substringBefore(' ').lowercase()
    val arg = text.substringAfter(' ', "").trim()
    when (name) {
        "/goal" -> runGoalCommand(conv, arg)
        "/compact" -> compact()
        "/review" -> startReview(arg.ifBlank { null })
        "/fork" -> if (conv.id in created) forkConversation(conv.id) else _toasts.tryEmit("请先发送消息：目前还没有内容可复制。")
        "/stop" -> stopStreaming()
        else -> return false
    }
    return true
}

internal fun CodexChatBackend.compactImpl() {
    val id = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.id ?: return
    backendScope.launch(worker) {
        if (id !in created) { _toasts.tryEmit("暂无可压缩的内容。"); return@launch }
        if (transcript.isTurnActive || transcript.isCompacting) { _toasts.tryEmit("请先等待回复完成"); return@launch }
        if (attachedId == id) {
            transcript.awaitingStart = true
            transcript.isCompacting = true
            emitNow()
        }
        _isStreaming.value = true
        client.rpc("thread/compact/start", buildJsonObject { put("threadId", id) })
            .onFailure {
                if (attachedId == id) {
                    transcript.awaitingStart = false
                    transcript.isCompacting = false
                    emitNow()
                }
                _isStreaming.value = false
                _toasts.tryEmit("无法压缩：${it.message}")
            }
    }
}

internal fun CodexChatBackend.startReviewImpl(instructions: String?) {
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return
    backendScope.launch(worker) {
        if (transcript.isTurnActive) { _toasts.tryEmit("请先等待回复完成"); return@launch }
        val id = if (conv.id in created) conv.id else createThread(conv) ?: return@launch
        if (attachedId == id) {
            transcript.awaitingStart = true
            emitNow()
        }
        _isStreaming.value = true
        client.rpc("review/start", buildJsonObject {
            put("threadId", id)
            put("target", if (instructions == null) buildJsonObject { put("type", "uncommittedChanges") }
            else buildJsonObject { put("type", "custom"); put("instructions", instructions) })
        }).onFailure {
            if (attachedId == id) {
                transcript.awaitingStart = false
                emitNow()
            }
            _isStreaming.value = false
            _toasts.tryEmit("无法启动审查：${it.message}")
        }
    }
}

internal suspend fun CodexChatBackend.mcpBinding(threadId: String?, expectedTarget: String) : RustCodexRuntime.Binding? {
    check(threadId == null || threadId in created) { "请先连接 Codex 会话。" }
    if (threadId == null || AuthPreferences.isRemoteEndpoint() || expectedTarget.startsWith("remote:")) {
        check(expectedTarget == mcpSettingsTarget()) { "MCP 设置环境已变化，请刷新。" }
    }
    val binding = client.captureLocalBinding(threadId)
    if (threadId == null || binding == null) checkMcpSettingsBinding(binding, expectedTarget)
    return binding
}

internal fun CodexChatBackend.checkMcpSettingsBinding(binding: RustCodexRuntime.Binding?, expectedTarget: String) {
    check(expectedTarget == mcpSettingsTarget() && (binding == null ||
        (binding.runtime.id == expectedTarget && RustCodexRuntime.isActiveBinding(application, binding)))) {
        "MCP 设置环境或服务已变化，请刷新。"
    }
}

internal suspend fun CodexChatBackend.mcpListImpl(threadId: String?, expectedTarget: String) : Result<List<McpServer>> = runCatching {
    val binding = mcpBinding(threadId, expectedTarget)
    val cwd = store.currentConversation.value?.takeIf { it.id == threadId }
        ?.let { executionDirectory(it, binding?.runtime) }
    val cfg = configuredMcpServers(binding, cwd).getOrThrow()
    val live = mutableMapOf<String, JsonObject>()
    val cursors = mutableSetOf<String>()
    var cursor: String? = null
    var statusError: String? = null
    try {
        do {
            val page = client.rpc("mcpServerStatus/list", buildJsonObject {
                put("detail", "toolsAndAuthOnly")
                threadId?.let { put("threadId", it) }
                cursor?.let { put("cursor", it) }
            }, timeoutMs = 60_000, binding = binding).getOrThrow().obj() ?: error("Invalid MCP status response")
            val rows = page.a("data") ?: error("Missing MCP status data")
            rows.mapNotNull { it.obj() }.forEach { row ->
                val name = row.str("name") ?: return@forEach
                // Multiple environment registrations with the same name are
                // ambiguous in this user-configuration view; don't claim a connection.
                if (name in live) live[name] = JsonObject(emptyMap()) else live[name] = row
            }
            cursor = page.str("nextCursor")?.takeIf { it.isNotBlank() }
            cursor?.let { check(cursors.size < 100 && cursors.add(it)) { "Invalid MCP status pagination" } }
        } while (cursor != null)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (cfg.isEmpty()) throw error
        statusError = error.message ?: "无法读取 Codex MCP 实时状态"
    }
    if (threadId == null) checkMcpSettingsBinding(binding, expectedTarget)
    else if (binding != null) check(RustCodexRuntime.isActiveBinding(application, binding)) { "Codex 服务已变化。" }
    (cfg.keys + live.keys).sorted().map { name ->
        val observed = live[name]
        val pluginId = observed.str("pluginId")
        val configurable = name in cfg && pluginId == null
        val config = if (configurable) cfg[name].obj() ?: JsonObject(emptyMap()) else JsonObject(emptyMap())
        val st = observed?.takeUnless { row ->
            // A full endpoint (including explicit null for stdio) can disprove this match; omission cannot.
            configurable && row["httpUrl"]?.let { it != (config["url"] ?: JsonNull) } == true
        }
        val toolCount = st.o("tools")?.size ?: st.a("tools")?.size ?: 0
        val toolsError = st.str("toolsError")?.takeIf { it.isNotBlank() }
        val status = st.str("runtimeStatus")
            ?: when {
                // A config entry or discovered tool catalog is not the thread's live connection.
                threadId != null -> null
                config["enabled"] == JsonPrimitive(false) -> "disabled"
                toolsError != null -> "failed"
                toolCount > 0 -> "connected"
                else -> null
            }
        McpServer(
            name = name,
            config = config,
            status = status,
            error = toolsError ?: statusError.takeIf { st == null },
            toolCount = toolCount,
            authStatus = st.str("authStatus"),
            configurable = configurable,
            pluginId = pluginId,
            httpOrigin = st.str("httpOrigin")
        )
    }
}

internal suspend fun CodexChatBackend.startMcpOAuthImpl(name: String, threadId: String?, expectedTarget: String) : Result<String> = runCatching {
    val binding = mcpBinding(threadId, expectedTarget)
    if (threadId == null) checkMcpSettingsBinding(binding, expectedTarget)
    val response = client.rpc("mcpServer/oauth/login", buildJsonObject {
        put("name", name)
        threadId?.let { put("threadId", it) }
    }, timeoutMs = 60_000, binding = binding).getOrThrow().obj() ?: error("Invalid MCP authorization response")
    val url = response.str("authorizationUrl") ?: response.str("authorization_url")
        ?: error("Codex did not return an authorization URL")
    val uri = java.net.URI(url)
    check(uri.scheme in listOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null) {
        "Invalid MCP authorization URL"
    }
    url
}

internal suspend fun CodexChatBackend.configuredMcpServersImpl(binding: RustCodexRuntime.Binding?, cwd: String?) : Result<JsonObject> = runCatching {
    client.rpc("config/read", buildJsonObject { put("includeLayers", false); cwd?.let { put("cwd", it) } }, binding = binding).getOrThrow().obj()
        .o("config").o("mcp_servers") ?: JsonObject(emptyMap())
}

internal suspend fun CodexChatBackend.writeMcp(name: String, value: JsonElement, expectedTarget: String, threadId: String?,
        editing: Boolean = false, phonePreset: Boolean = false) : Result<Unit> = runCatching {
    val binding = mcpBinding(threadId, expectedTarget)
    val response = client.rpc("config/read", buildJsonObject { put("includeLayers", true) },
        timeoutMs = 10_000, binding = binding).getOrThrow().obj() ?: error("Invalid config response")
    val user = response.a("layers").orEmpty().mapNotNull { it.obj() }.singleOrNull { layer ->
        val source = layer.o("name") ?: return@singleOrNull false
        source.str("type") == "user" && (source["profile"] == null || source["profile"] == JsonNull) &&
            layer.str("disabledReason").isNullOrBlank()
    } ?: error("当前服务未返回可确认的用户配置层。")
    val file = user.o("name").str("file")?.takeIf { it.startsWith("/") } ?: error("Invalid user config path")
    val version = user.str("version")?.takeIf { it.isNotBlank() } ?: error("Missing config version")
    val old = user.o("config").o("mcp_servers")?.get(name) as? JsonObject
    val effective = response.o("config").o("mcp_servers")?.get(name)
    if (phonePreset) {
        check(binding != null && !AuthPreferences.isRemoteEndpoint()) { "Local Codex required" }
        if (old != null) {
            val local = Regex("""http://127\.0\.0\.1:[0-9]+/android""")
            check(local.matches(old.str("url").orEmpty()) && "command" !in old &&
                old.o("http_headers").orEmpty().keys.all { it.equals("X-Device-Id", true) }) {
                "android_automation_mcp already has a custom configuration"
            }
        }
    }
    val replacement = if (value is JsonObject) {
        if (editing || old != null) check(old != null) { "该服务不属于用户配置层，请编辑其原生来源。" }
        else check(effective == null || effective == JsonNull) { "同名服务来自其他配置层，请使用不同名称。" }
        // Replace only fields owned by the shared editor; retain native timeouts,
        // tool filters, auth options and future extension fields.
        val owned = setOf("command", "args", "env", "url", "http_headers")
        JsonObject(old.orEmpty().filterKeys { it !in owned } + value)
    } else {
        check(old != null) { "该服务不属于用户配置层，请编辑其原生来源。" }
        value
    }
    if (threadId == null) checkMcpSettingsBinding(binding, expectedTarget)
    val result = client.rpc("config/batchWrite", buildJsonObject {
        put("filePath", file)
        put("expectedVersion", version)
        put("edits", JsonArray(listOf(buildJsonObject {
            put("keyPath", "mcp_servers.${JsonPrimitive(name)}")
            put("value", replacement)
            put("mergeStrategy", "replace")
        })))
        put("reloadUserConfig", true)
    }, binding = binding).getOrThrow().obj()
    check(result.str("status") in setOf("ok", "okOverridden")) { "配置写入结果未知，请刷新。" }
    client.rpc("config/mcpServer/reload", binding = binding).getOrThrow()
    Unit
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexChatBackend.addLocalMcpImpl(name: String, command: List<String>, env: Map<String, String>, expectedTarget: String, threadId: String?, enabled: Boolean?, editing: Boolean) : Result<Unit> {
    if (command.isEmpty()) return Result.failure(IllegalArgumentException("命令为空"))
    return writeMcp(name, buildJsonObject {
        put("command", command.first())
        if (command.size > 1) put("args", JsonArray(command.drop(1).map { JsonPrimitive(it) }))
        if (env.isNotEmpty()) put("env", JsonObject(env.mapValues { JsonPrimitive(it.value) }))
        enabled?.let { put("enabled", it) }
    }, expectedTarget, threadId, editing)
}

internal suspend fun CodexChatBackend.addRemoteMcpImpl(name: String, url: String, headers: Map<String, String>, expectedTarget: String, threadId: String?, enabled: Boolean?, editing: Boolean) : Result<Unit> =
    writeMcp(name, buildJsonObject {
        put("url", url)
        if (headers.isNotEmpty()) put("http_headers", JsonObject(headers.mapValues { JsonPrimitive(it.value) }))
        enabled?.let { put("enabled", it) }
    }, expectedTarget, threadId, editing)
