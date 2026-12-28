package com.agclio.data.agent.codex

import com.agclio.data.local.RustCodexRuntime
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.agent.opencode.a
import com.agclio.data.agent.opencode.long
import com.agclio.data.agent.opencode.o
import com.agclio.data.agent.opencode.obj
import com.agclio.data.agent.opencode.str
import com.agclio.domain.model.AgentKind
import kotlinx.coroutines.flow.map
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
import com.agclio.data.agent.codex.CodexSessionFacade.*
import com.agclio.data.agent.codex.CodexSessionFacade.Companion.BUILTIN_COMMANDS

// Compatibility only for independent older remote bridges that do not advertise the inventory contract.
internal suspend fun CodexSessionFacade.legacyBackgroundTerminals(threadId: String, binding: RustCodexRuntime.Binding?) : Result<List<NativeBackgroundTerminal>> = runCatching {
    requireCurrentCodexThread(threadId)
    if (isUncreatedDraft(threadId)) return@runCatching emptyList()
    check(isCurrentNativeThreadIntent(threadId)) { "请先连接当前原生 Codex 会话。" }
    val owner = existingBackgroundTerminalBinding(threadId)
    if (binding != null) check(owner?.bindingId == binding.bindingId) { "Codex 原生会话归属已变化。" }
    val pinned = binding ?: owner
    val scope = terminalOwnerScope(pinned)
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
        check(terminalOwnerScope(pinned) == scope) { "Codex 所属连接已切换。" }
        val page = response.a("data") ?: error("Invalid background terminal response")
        check(page.size <= 100)
        for (entry in page.mapNotNull { it.obj() }) {
            val processId = entry.str("processId") ?: continue
            val itemId = entry.str("itemId") ?: continue
            values[processId] = NativeBackgroundTerminal(itemId, processId, entry.str("command").orEmpty(),
                entry.str("cwd").orEmpty(), entry.long("osPid"),
                entry.str("cpuPercent")?.toDoubleOrNull(), entry.long("rssKb"), pinned?.generation, scope)
        }
        val next = response.str("nextCursor")
        if (next.isNullOrBlank() || next == "null") return@runCatching values.values.toList()
        check(seen.add(next)) { "Repeated background terminal cursor" }
        cursor = next
    }
    error("Background terminal discovery exceeded 10 pages")
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.legacyTerminateBackgroundTerminal(threadId: String, terminal: NativeBackgroundTerminal) : Result<Boolean> = runCatching {
    requireCurrentCodexThread(threadId)
    val binding = existingBackgroundTerminalBinding(threadId)
    check(terminal.generation == binding?.generation && terminal.ownerScope == terminalOwnerScope(binding)) { "Codex 实例已切换，请重新查询后台终端。" }
    val current = legacyBackgroundTerminals(threadId, binding).getOrThrow().singleOrNull {
        it.processId == terminal.processId && it.itemId == terminal.itemId && it.command == terminal.command
    } ?: error("后台终端已经结束或发生变化。")
    requireCurrentCodexThread(threadId)
    check(terminal.ownerScope == terminalOwnerScope(binding)) { "Codex 所属连接已切换。" }
    client.rpc("thread/backgroundTerminals/terminate", buildJsonObject {
        put("threadId", threadId)
        put("processId", current.processId)
    }, binding = binding).getOrThrow().obj().str("terminated")?.toBooleanStrictOrNull() ?: error("Invalid termination response")
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.legacyCleanBackgroundTerminals(threadId: String) : Result<Unit> = runCatching {
    requireCurrentCodexThread(threadId)
    check(isCurrentNativeThreadIntent(threadId)) { "当前会话尚未连接原生 Codex" }
    val binding = existingBackgroundTerminalBinding(threadId)
    client.rpc("thread/backgroundTerminals/clean", buildJsonObject {
        put("threadId", threadId)
    }, binding = binding).getOrThrow()
    Unit
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.legacyNativeChildren(parentId: String) : Result<NativeChildInventory> = runCatching {
    requireCurrentCodexThread(parentId)
    if (isUncreatedDraft(parentId)) return@runCatching NativeChildInventory(emptyList(), false)
    check(isCurrentNativeThreadIntent(parentId)) { "请先连接当前原生 Codex 会话。" }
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
                val childId = thread.str("id")?.takeIf { it.isNotBlank() } ?: continue
                val childTitle = thread.str("name")?.takeIf { it.isNotBlank() }
                    ?: thread.str("preview")?.takeIf { it.isNotBlank() }
                    ?: childId
                val childRole = thread.str("agentRole")?.takeIf { it.isNotBlank() }
                val childModel = thread.str("model")?.takeIf { it.isNotBlank() }
                client.rememberThreadBinding(childId, binding)
                children[childId] = NativeChild(childId, childTitle, childRole,
                    childModel, nativeChildStatus(thread.o("status")), archived)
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

