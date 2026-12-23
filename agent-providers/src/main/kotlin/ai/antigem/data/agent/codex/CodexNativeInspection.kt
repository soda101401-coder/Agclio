package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.data.agent.codex.CodexSessionFacade.*

internal fun CodexSessionFacade.parseGoal(raw: JsonObject?) : NativeGoal? {
    val id = raw.str("threadId") ?: return null
    val objective = raw.str("objective") ?: return null
    val status = raw.str("status") ?: return null
    return NativeGoal(id, objective, status, raw.long("tokenBudget"),
        raw.long("tokensUsed") ?: return null, raw.long("timeUsedSeconds") ?: return null)
}

internal fun CodexSessionFacade.publishGoal(id: String, value: NativeGoal?) {
    if (attachedId == id && wantedId == id && (value == null || value.threadId == id)) {
        goalRevision.incrementAndGet()
        _goal.value = value
        _goalLoaded.value = true
    }
}

internal suspend fun CodexSessionFacade.readGoal(id: String, binding: RustCodexRuntime.Binding? = null) : Result<NativeGoal?> {
    val revision = goalRevision.get()
    return client.rpc("thread/goal/get", buildJsonObject { put("threadId", id) }, timeoutMs = 8_000, binding = binding)
        .mapCatching { response ->
            val envelope = response.obj() ?: error("Invalid Codex goal response")
            val raw = envelope["goal"] ?: error("Missing Codex goal")
            if (raw == JsonNull) null else parseGoal(raw.obj())?.takeIf { it.threadId == id }
                ?: error("Invalid Codex goal")
        }.onSuccess {
            if (goalRevision.get() == revision) publishGoal(id, it)
        }.onFailure {
            if (it is kotlinx.coroutines.CancellationException) throw it
            if (attachedId == id && wantedId == id && goalRevision.get() == revision) {
                _goalLoaded.value = false
            }
        }
}

/** The local goal sheet and slash command use the same native command and owner. */
internal suspend fun CodexSessionFacade.dispatchBoundGoal(
    id: String, argument: String, objective: Boolean, budget: Long?,
    supplied: RustCodexRuntime.Binding? = null,
): Result<NativeGoal?> = runCatching {
    check(store.currentConversation.value?.id == id) { "Codex conversation changed" }
    val v2Ready = AuthPreferences.isRemoteEndpoint() ||
        ai.antigem.data.local.LocalServerManager.rustHostStatus.value is ai.antigem.data.local.LocalServerStatus.Running
    if (v2Ready) {
        val v2Result = ai.antigem.data.session.AgclioV2ServicesClient.forSharedBridge().dispatchCodexGoal(
            ai.antigem.data.session.CodexGoalV2Request(
                threadId = id,
                argument = argument,
                forceObjective = objective,
                tokenBudget = budget,
            )
        ).getOrNull()
        if (v2Result != null && v2Result.success) {
            return@runCatching v2Result.goal?.let { g ->
                NativeGoal(g.threadId, g.objective, g.status, g.tokenBudget, g.tokensUsed, g.timeUsedSeconds)
            }
        }
    }
    check(!AuthPreferences.isRemoteEndpoint()) { "Codex goal V2 unavailable" }
    val owner = supplied ?: checkNotNull(client.captureLocalBinding(id))
    check(RustCodexRuntime.isActiveBinding(application, owner) && store.currentConversation.value?.id == id) { "Codex runtime or conversation changed" }
    check(ai.antigem.data.session.AgclioSessionClient.CAPABILITY in owner.session.capabilities)
    val key = ai.antigem.data.session.SessionKey(owner.profile, ai.antigem.data.session.ProviderId.CODEX, id)
    val session = client.sessionClient(owner)
    val envelope = session.nativeAction(key, "thread/goal/dispatch", buildJsonObject {
        put("argument", argument)
        put("forceObjective", objective)
        budget?.let { put("tokenBudget", it) }
    }).getOrThrow().obj()?.o("result") ?: error("Invalid Codex goal response")
    val raw = if (envelope.containsKey("cleared")) {
        check(RustCodexRuntime.isActiveBinding(application, owner) && store.currentConversation.value?.id == id) { "Codex runtime or conversation changed" }
        val read = session.nativeAction(key, "thread/goal/get").getOrThrow().obj()?.o("result")
            ?: error("Goal clear result not confirmed")
        check(read["goal"] == JsonNull) { "Goal still exists" }
        JsonNull
    } else envelope["goal"] ?: error("Missing Codex goal")
    check(RustCodexRuntime.isActiveBinding(application, owner) && store.currentConversation.value?.id == id) { "Codex runtime or conversation changed" }
    if (raw == JsonNull) null else parseGoal(raw.obj())?.takeIf { it.threadId == id }
        ?: error("Invalid Codex goal")
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal fun CodexSessionFacade.goalActionImpl(argument: String, objective: Boolean, tokenBudget: Long?, quiet: Boolean) {
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX } ?: return
    runGoalCommand(conv, argument.trim(), objective, tokenBudget, quiet)
}

internal fun CodexSessionFacade.runGoalCommand(
        conv: Conversation, arg: String, forceObjective: Boolean = false,
        initialBudget: Long? = null, quiet: Boolean = false
    ) {
    backendScope.launch(worker) {
        if (!AuthPreferences.isRemoteEndpoint() && !isCodexDraftId(conv.id)) {
            if (store.currentConversation.value?.id != conv.id || _goalBusy.value) return@launch
            _goalBusy.value = true
            try {
                dispatchBoundGoal(conv.id, arg, forceObjective, initialBudget).onSuccess { goal ->
                    if (store.currentConversation.value?.id == conv.id && !quiet) {
                        _toasts.tryEmit(if (goal == null) "当前聊天没有目标" else
                            "${goal.status} · ${goal.tokensUsed}/${goal.tokenBudget ?: "不限"} Token · ${goal.timeUsedSeconds}s · ${goal.objective}")
                    }
                }.onFailure { if (store.currentConversation.value?.id == conv.id) _toasts.tryEmit(it.message ?: "Codex Goal 操作未确认") }
            } finally { _goalBusy.value = false }
            return@launch
        }
        if (wantedId != conv.id || store.currentConversation.value?.id != conv.id || _goalBusy.value) return@launch
        var id = conv.id
        fun fail(message: String) {
            if (wantedId == id) _goalError.value = message
            _toasts.tryEmit(message)
        }
        _goalBusy.value = true
        _goalError.value = null
        try {
            if (_state.value.isBlocking) {
                fail("Codex 不可用：${_state.value.label}")
                return@launch
            }
            val op = arg.substringBefore(' ').lowercase()
            val isStatus = !forceObjective && (arg.isBlank() || arg.equals("status", ignoreCase = true))
            val isPause = !forceObjective && arg.equals("pause", ignoreCase = true)
            val isResume = !forceObjective && arg.equals("resume", ignoreCase = true)
            val isClear = !forceObjective && arg.equals("clear", ignoreCase = true)
            val isBudget = !forceObjective && op == "budget"
            val budget = if (isBudget) arg.substringAfter(' ', "").trim().toLongOrNull() else initialBudget
            if ((isBudget && budget == null) || (budget != null && budget <= 0)) {
                fail("用法：/goal budget <正整数 Token>")
                return@launch
            }
            val isObjective = !isStatus && !isPause && !isResume && !isClear && !isBudget
            if (isObjective && arg.isBlank()) { fail("请输入目标"); return@launch }
            val binding = if (id in created) client.captureLocalBinding(id) else client.bindForNewSession(id)
            if (id !in created) {
                if (!isObjective) {
                    if (isStatus) publishGoal(id, null)
                    if (!quiet) _toasts.tryEmit("当前聊天没有目标。使用 /goal 目标 创建。")
                    return@launch
                }
                if (attachedId != id) rustBackend.selectConversation(id)
                id = createThread(conv, binding) ?: return@launch
            }
            if (wantedId != id || store.currentConversation.value?.id != id) return@launch
            if (isStatus) {
                readGoal(id, binding).onSuccess { goal ->
                    if (!quiet) _toasts.tryEmit(if (goal == null) "当前聊天没有目标" else
                        "${goal.status} · ${goal.tokensUsed}/${goal.tokenBudget ?: "不限"} Token · ${goal.timeUsedSeconds}s · ${goal.objective}")
                }.onFailure { fail("无法读取 Codex Goal：${it.message}") }
                return@launch
            }
            if (isClear) {
                val revision = goalRevision.get()
                client.rpc("thread/goal/clear", buildJsonObject { put("threadId", id); put("origin", "user") }, binding = binding)
                    .mapCatching { it.obj().str("cleared")?.toBooleanStrictOrNull() ?: error("Invalid clear response") }
                    .onSuccess { cleared ->
                        if (cleared && goalRevision.get() == revision) publishGoal(id, null)
                        readGoal(id, binding).onSuccess { remaining ->
                            if (remaining == null) _toasts.tryEmit(if (cleared) "目标已清除" else "当前没有可清除的目标")
                            else fail("目标仍存在，请检查当前状态。")
                        }.onFailure { fail("清除结果尚未确认，请刷新：${it.message}") }
                    }.onFailure { fail("无法清除目标：${it.message}") }
                return@launch
            }
                        val revision = goalRevision.get()
            client.rpc("thread/goal/set", buildJsonObject {
                put("threadId", id)
                put("origin", "user")
                if (isObjective) put("objective", arg)
                if (isObjective || isResume) put("status", "active")
                if (isPause) put("status", "paused")
                if (budget != null) put("tokenBudget", budget)
            }, binding = binding).mapCatching { result ->
                parseGoal(result.obj().o("goal"))?.takeIf { it.threadId == id } ?: error("Invalid Codex goal response")
            }.onSuccess {
                if (goalRevision.get() == revision) publishGoal(id, it)
                _toasts.tryEmit("Goal · ${it.status} · ${it.tokensUsed}/${it.tokenBudget ?: "不限"} Token")
            }.onFailure { fail("无法更新目标：${it.message}") }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fail(error.message ?: "Codex Goal 操作未确认，请刷新。")
        } finally { _goalBusy.value = false }
    }
}

internal suspend fun CodexSessionFacade.nativeHooksImpl(binding: RustCodexRuntime.Binding?) : Result<NativeHooks> = runCatching {
    val cwd = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX }?.let { executionDirectory(it) }
        ?: ai.antigem.data.daemon.IdeDaemonManager.activeProject.value?.path?.removePrefix("file://")?.takeIf { it.startsWith("/") }
    val response = client.rpc("hooks/list", buildJsonObject {
        cwd?.let { put("cwds", JsonArray(listOf(JsonPrimitive(it)))) }
    }, binding = binding).getOrThrow()
    val entries = response.obj().a("data") ?: error("Invalid Codex hooks inventory")
    val hooks = mutableListOf<NativeHook>()
    val diagnostics = mutableListOf<String>()
    for (entry in entries.mapNotNull { it.obj() }) {
        val directory = entry.str("cwd").orEmpty()
        entry.a("warnings").orEmpty().forEach { warning -> diagnostics.add(warning.toString()) }
        entry.a("errors").orEmpty().mapNotNull { it.obj() }.forEach {
            diagnostics.add(listOfNotNull(it.str("path"), it.str("message")).joinToString(": "))
        }
        for (hook in entry.a("hooks").orEmpty().mapNotNull { it.obj() }) {
            val key = hook.str("key") ?: continue
            val type = hook.str("handlerType").orEmpty()
            val handler = when (type) {
                "command" -> hook.str("command")
                "mcpTool" -> listOfNotNull(hook.str("server"), hook.str("tool")).joinToString(" / ")
                else -> null
            }
            hooks.add(NativeHook(key, hook.str("eventName").orEmpty(), type, handler,
                hook.str("source").orEmpty(), hook.str("sourcePath").orEmpty(), directory,
                hook.str("matcher"), hook.long("timeoutSec"), hook.str("enabled")?.toBooleanStrictOrNull(),
                hook.str("isManaged") != "false", hook.str("trustStatus").orEmpty(), hook.str("currentHash")))
        }
    }
    NativeHooks(hooks.distinctBy { it.cwd to it.key }, diagnostics)
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

/** Match official TUI hooks_rpc.rs: merge only the selected hook state, preserving all others. */
internal suspend fun CodexSessionFacade.writeNativeHookState(hook: NativeHook, field: String, value: JsonElement) : Result<Unit> = runCatching {
    val binding = client.captureLocalBinding()
    val current = nativeHooks(binding).getOrThrow().hooks.singleOrNull { it.cwd == hook.cwd && it.key == hook.key }
        ?: error("Hook is no longer present in the selected workspace.")
    check(!current.managed && current.currentHash == hook.currentHash && !current.currentHash.isNullOrBlank()) {
        "Hook has changed or is managed; refresh and review it again."
    }
    client.rpc("config/batchWrite", buildJsonObject {
        put("edits", buildJsonArray {
            add(buildJsonObject {
                put("keyPath", "hooks.state")
                put("value", buildJsonObject {
                    put(current.key, buildJsonObject { put(field, value) })
                })
                put("mergeStrategy", "upsert")
            })
        })
        put("reloadUserConfig", true)
    }, binding = binding).getOrThrow()
    Unit
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.trustNativeHookImpl(hook: NativeHook) : Result<Unit> {
    val hash = hook.currentHash
    if (hook.managed || hook.source == "plugin" || hook.handlerType != "command" ||
        hook.handler.isNullOrBlank() || hash.isNullOrBlank() ||
        hook.trustStatus !in setOf("untrusted", "modified")) {
        return Result.failure(IllegalArgumentException("Hook requires review in the official TUI."))
    }
    return writeNativeHookState(hook, "trusted_hash", JsonPrimitive(hash))
}

internal suspend fun CodexSessionFacade.nativeFeaturesImpl(binding: RustCodexRuntime.Binding?, settingsTarget: String?) : Result<List<NativeFeature>> = runCatching {
    val pinned = if (settingsTarget != null) mcpBinding(null, settingsTarget) else binding ?: client.captureLocalBinding()
    val result = linkedMapOf<String, NativeFeature>()
    val seen = mutableSetOf<String>()
    var cursor: String? = null
    repeat(10) {
        val response = client.rpc("experimentalFeature/list", buildJsonObject {
            put("limit", 100)
            cursor?.let { put("cursor", it) }
        }, binding = pinned).getOrThrow()
        val page = response.obj().a("data") ?: error("Invalid Codex features response")
        check(page.size <= 100) { "Unexpected feature page size" }
        for (entry in page.mapNotNull { it.obj() }) {
            val name = entry.str("name") ?: continue
            val enabled = entry.str("enabled")?.toBooleanStrictOrNull() ?: continue
            val defaultEnabled = entry.str("defaultEnabled")?.toBooleanStrictOrNull() ?: continue
            result[name] = NativeFeature(name, entry.str("stage").orEmpty(),
                entry.str("displayName") ?: name, entry.str("description").orEmpty(), enabled, defaultEnabled)
        }
        val next = response.obj().str("nextCursor")
        if (next.isNullOrBlank() || next == "null") return@runCatching result.values.toList()
        check(seen.add(next)) { "Repeated feature pagination cursor" }
        cursor = next
    }
    error("Feature discovery exceeded 10 pages")
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.setNativeFeatureImpl(name: String, enabled: Boolean, settingsTarget: String) : Result<NativeFeatureWrite> = runCatching {
    val binding = mcpBinding(null, settingsTarget)
    val feature = nativeFeatures(binding).getOrThrow().singleOrNull { it.name == name && it.stage == "beta" }
        ?: error("This feature is no longer advertised as beta.")
    val value = if (enabled || feature.defaultEnabled || name == "daemon_auto_start") JsonPrimitive(enabled) else JsonNull
    val response = client.rpc("config/batchWrite", buildJsonObject {
        put("edits", buildJsonArray {
            add(buildJsonObject {
                put("keyPath", "features." + JsonPrimitive(name).toString())
                put("value", value)
                put("mergeStrategy", "replace")
            })
        })
        put("reloadUserConfig", true)
    }, binding = binding).getOrThrow()
    val status = response.obj().str("status")
    check(status == "ok" || status == "okOverridden") { "Unknown config write outcome; refresh before retrying." }
    val features = nativeFeatures(binding).getOrThrow()
    if (name in setOf("fast_mode", "ultrafast_mode")) {
        publishNativeServiceTiers(emptyMap())
        refreshModels()
    }
    NativeFeatureWrite(features, status == "okOverridden" ||
        features.none { it.name == name && it.enabled == enabled })
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.resolvePermissionCatalogImpl(policy: NativePolicy, mode: String, needsReview: Boolean) : RustPermissionManager.CatalogResult? {
    val ctx = org.json.JSONObject().put("currentMode", mode).put("needsReview", needsReview)
        .put("diagnostics", org.json.JSONArray(policy.diagnostics))
        .put("restrictions", org.json.JSONObject().apply { policy.restrictions.forEach { (k, v) -> put(k, v) } })
        .apply {
            policy.profiles?.let { profiles ->
                put("profiles", org.json.JSONArray().apply {
                    profiles.forEach { profile ->
                        put(org.json.JSONObject().put("id", profile.id).put("allowed", profile.allowed)
                            .apply { profile.description?.let { put("description", it) } })
                    }
                })
            }
        }
    return try {
        RustPermissionManager.catalog(source = "codex", codexContext = ctx)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) { null }
}

internal suspend fun CodexSessionFacade.nativePolicyImpl(
    binding: RustCodexRuntime.Binding?, settingsTarget: String?, scope: PermissionScope? = null,
): Result<NativePolicy> = runCatching {
    val conversation = if (settingsTarget == null && scope == null) {
        store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX && !it.paseo && it.acpProvider == null }
    } else null
    val pinned = when {
        scope != null -> binding
        settingsTarget != null -> mcpBinding(null, settingsTarget)
        else -> binding ?: client.captureLocalBinding(conversation?.id?.takeIf { it in created })
    }
    val cwd = if (scope != null) scope.cwd else conversation?.let { executionDirectory(it, pinned?.runtime) }
    val remoteHost = scope?.host?.takeIf { pinned == null }
    val diagnostics = mutableListOf<String>()
    val restrictions = linkedMapOf<String, String>()
    val featureRequirements = linkedMapOf<String, Boolean>()
    val response = client.readPermissionPolicy("configRequirements/read", buildJsonObject {}, pinned, remoteHost)
    response.onSuccess { raw ->
        val requirements = raw.obj().o("requirements")
        listOf("allowedApprovalPolicies", "allowedSandboxModes", "allowedPermissionProfiles",
            "defaultPermissions", "allowManagedHooksOnly", "allowRemoteControl",
            "allowLoginShell", "allowedWebSearchModes", "allowBrowserAndComputerUse").forEach { key ->
            requirements?.get(key)?.takeUnless { it == JsonNull }?.let { restrictions[key] = it.toString() }
        }
        requirements?.o("featureRequirements")?.forEach { (key, value) ->
            (value as? JsonPrimitive)?.content?.toBooleanStrictOrNull()?.let { featureRequirements[key] = it }
        }
    }.onFailure { diagnostics.add("configRequirements/read: " + it.message) }
    val profiles = runCatching {
        val values = linkedMapOf<String, NativePermissionProfile>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        repeat(10) {
            val raw = client.readPermissionPolicy("permissionProfile/list", buildJsonObject {
                put("limit", 100)
                cwd?.let { put("cwd", it) }
                cursor?.let { put("cursor", it) }
            }, pinned, remoteHost).getOrThrow()
            val page = raw.obj().a("data") ?: error("Invalid permission profile response")
            check(page.size <= 100)
            for (item in page.mapNotNull { it.obj() }) {
                val id = item.str("id") ?: continue
                val allowed = item.str("allowed")?.toBooleanStrictOrNull() ?: continue
                values[id] = NativePermissionProfile(id, item.str("description"), allowed)
            }
            val next = raw.obj().str("nextCursor")
            if (next.isNullOrBlank() || next == "null") return@runCatching values.values.toList()
            check(seen.add(next)) { "Repeated permission profile cursor" }
            cursor = next
        }
        error("Permission profile discovery exceeded 10 pages")
    }.onFailure {
        if (it is kotlinx.coroutines.CancellationException) throw it
        diagnostics.add("permissionProfile/list: " + it.message)
    }.getOrNull()
    NativePolicy(profiles, restrictions, featureRequirements, diagnostics)
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal fun CodexSessionFacade.parseNativeRemoteStatus(raw: JsonElement) : NativeRemoteStatus {
    val status = raw.obj().str("status") ?: error("Invalid remote control status")
    return NativeRemoteStatus(status, raw.obj().str("serverName").orEmpty(), raw.obj().str("environmentId"))
}

internal suspend fun CodexSessionFacade.setNativeRemoteEnabledImpl(enabled: Boolean) : Result<NativeRemoteStatus> =
    client.rpc(if (enabled) "remoteControl/enable" else "remoteControl/disable",
        buildJsonObject { put("ephemeral", false) })
        .mapCatching { parseNativeRemoteStatus(it) }
        .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.nativeRemotePairingImpl() : Result<NativeRemotePairing> = runCatching {
    val binding = client.captureLocalBinding()
    val status = nativeRemoteStatus(binding).getOrThrow()
    check(status.status == "connected" && !status.environmentId.isNullOrBlank()) { "Remote control is not connected." }
    val raw = client.rpc("remoteControl/pairing/start", buildJsonObject { put("manualCode", true) }, binding = binding).getOrThrow().obj()
    val id = raw.str("environmentId") ?: error("Missing pairing environment")
    check(id == status.environmentId) { "Remote environment changed. Refresh and retry." }
    val code = raw.str("manualPairingCode")?.takeIf { it.isNotBlank() } ?: error("No manual pairing code returned.")
    val expires = raw.long("expiresAt") ?: error("Missing pairing expiration")
    check(expires > System.currentTimeMillis() / 1000) { "Pairing code has expired." }
    NativeRemotePairing(code, id, expires)
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.nativeRemotePairingClaimedImpl(pairing: NativeRemotePairing) : Result<Boolean> = runCatching {
    check(pairing.expiresAt > System.currentTimeMillis() / 1000) { "Pairing code has expired." }
    val binding = client.captureLocalBinding()
    val status = nativeRemoteStatus(binding).getOrThrow()
    check(status.status == "connected" && status.environmentId == pairing.environmentId) { "Remote environment changed." }
    client.rpc("remoteControl/pairing/status", buildJsonObject {
        put("manualPairingCode", pairing.manualCode)
    }, binding = binding).getOrThrow().obj().str("claimed")?.toBooleanStrictOrNull() ?: error("Invalid pairing status")
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.nativeRemoteClientsImpl(environmentId: String) : Result<List<NativeRemoteClient>> = runCatching {
    val binding = client.captureLocalBinding()
    val status = nativeRemoteStatus(binding).getOrThrow()
    check(status.status == "connected" && status.environmentId == environmentId) { "Remote environment changed." }
    val devices = linkedMapOf<String, NativeRemoteClient>()
    val seen = mutableSetOf<String>()
    var cursor: String? = null
    repeat(10) {
        val raw = client.rpc("remoteControl/client/list", buildJsonObject {
            put("environmentId", environmentId)
            put("limit", 100)
            cursor?.let { put("cursor", it) }
        }, binding = binding).getOrThrow().obj()
        val page = raw.a("data") ?: error("Invalid remote device list")
        check(page.size <= 100) { "Unexpected remote device page size" }
        for (entry in page.mapNotNull { it.obj() }) {
            val id = entry.str("clientId") ?: continue
            devices[id] = NativeRemoteClient(id, entry.str("displayName") ?: id,
                entry.str("deviceModel") ?: entry.str("deviceType"), entry.str("platform"), entry.long("lastSeenAt"))
        }
        val next = raw.str("nextCursor")
        if (next.isNullOrBlank() || next == "null") return@runCatching devices.values.toList()
        check(seen.add(next)) { "Repeated device pagination cursor" }
        cursor = next
    }
    error("Device discovery exceeded 10 pages")
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.revokeNativeRemoteClientImpl(environmentId: String, clientId: String) : Result<Unit> = runCatching {
    val binding = client.captureLocalBinding()
    val status = nativeRemoteStatus(binding).getOrThrow()
    check(status.status == "connected" && status.environmentId == environmentId) { "Remote environment changed." }
    client.rpc("remoteControl/client/revoke", buildJsonObject {
        put("environmentId", environmentId)
        put("clientId", clientId)
    }, binding = binding).getOrThrow()
    Unit
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.promptInputSectionsImpl(target: String?) : Result<List<PromptSection>> =
    withContext(Dispatchers.IO) {
        runCatching {
            val runtime = ai.antigem.data.local.RuntimeEnvironments.current(application)
            val exe = ai.antigem.data.local.RuntimeEnvironments.resolveManagedCli(runtime, "codex")
                ?: runtime.resolveExecutable("codex", runtime.homePath)
            val dir = target?.takeIf { it.startsWith("/") && java.io.File(it).isDirectory }
                ?: runtime.homePath
            val res = runtime.executeArgv(
                listOf(exe, "debug", "prompt-input"),
                timeoutSeconds = 90,
                workingDir = dir,
            )
            if (res.exitCode != 0) {
                error(res.output.trim().takeLast(400).ifBlank { "无法读取 Codex 内置指令" })
            }
            parsePromptSections(res.output)
        }
    }

internal fun CodexSessionFacade.parsePromptSections(raw: String) : List<PromptSection> {
    val start = raw.indexOf('[')
    val end = raw.lastIndexOf(']')
    require(start >= 0 && end > start) { "Codex 未返回可解析的指令内容" }
    val array = org.json.JSONArray(raw.substring(start, end + 1))
    val sections = ArrayList<PromptSection>(array.length())
    for (index in 0 until array.length()) {
        val item = array.optJSONObject(index) ?: continue
        if (item.optString("type") != "message") continue
        val content = item.opt("content")
        val text = when (content) {
            is String -> content
            is org.json.JSONArray -> (0 until content.length()).mapNotNull { i ->
                content.optJSONObject(i)?.optString("text")?.takeIf { part -> part.isNotBlank() }
            }.joinToString("\n")
            else -> ""
        }
        if (text.isNotBlank()) {
            sections += PromptSection(item.optString("role").ifBlank { "developer" }, text)
        }
    }
    return sections
}

internal suspend fun CodexSessionFacade.writeModelInstructionsImpl(text: String?, target: String) : Result<NativeInstructionWrite> = withContext(Dispatchers.IO) {
    runCatching {
        val settings = nativeInstructionSettings(target).getOrThrow()
        if (text == null) {
            return@runCatching writeNativeInstruction(settings, "model_instructions_file", null).getOrThrow()
        }
        val runtime = ai.antigem.data.local.RuntimeEnvironments.current(application)
        val dir = runtime.homePath.trimEnd('/') + "/.codex"
        val mkdir = runtime.executeArgv(listOf("mkdir", "-p", dir), timeoutSeconds = 20)
        check(mkdir.exitCode == 0) { "无法创建指令目录：${mkdir.output.take(200)}" }
        val path = "$dir/agclio-model-instructions.md"
        if (text.isEmpty()) {
            val truncate = runtime.executeArgv(listOf("sh", "-c", ": > \"$path\""), timeoutSeconds = 20)
            check(truncate.exitCode == 0) { "无法清空指令文件" }
        } else {
            val bytes = text.toByteArray(Charsets.UTF_8)
            var first = true
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(offset + 12_000, bytes.size)
                val command = if (first) "cat > \"$path\"" else "cat >> \"$path\""
                val written = runtime.executeArgvWithInput(
                    listOf("sh", "-c", command),
                    bytes.copyOfRange(offset, end),
                    timeoutSeconds = 30,
                )
                check(written.exitCode == 0) { "写入指令文件失败：${written.output.take(200)}" }
                first = false
                offset = end
            }
        }
        writeNativeInstruction(settings, "model_instructions_file", path).getOrThrow()
    }
}

internal suspend fun CodexSessionFacade.readInstructionSettings(binding: RustCodexRuntime.Binding?, target: String) : NativeInstructionSettings {
    checkMcpSettingsBinding(binding, target)
    val response = client.rpc("config/read", buildJsonObject { put("includeLayers", true) },
        timeoutMs = 10_000, binding = binding).getOrThrow().obj() ?: error("Invalid config response")
    val config = response["config"] as? JsonObject ?: error("Missing effective config")
    val layers = response.a("layers")?.mapNotNull { it.obj() }.orEmpty()
    val user = layers.singleOrNull { layer ->
        val name = layer.o("name") ?: return@singleOrNull false
        name.str("type") == "user" && (name["profile"] == null || name["profile"] == JsonNull) &&
            layer.str("disabledReason").isNullOrBlank()
    } ?: error("当前服务未返回可确认的用户配置层。")
    val file = user.o("name").str("file")?.takeIf { it.startsWith("/") } ?: error("Invalid user config path")
    val version = user.str("version")?.takeIf { it.isNotBlank() } ?: error("Missing config version")
    val userConfig = user["config"] as? JsonObject ?: error("Missing user config")
    fun value(raw: JsonElement?, flag: Boolean): String? {
        if (raw == null || raw == JsonNull) return null
        val primitive = raw as? JsonPrimitive ?: return null
        return if (flag) primitive.takeUnless { it.isString }?.content?.toBooleanStrictOrNull()?.toString()
            else primitive.takeIf { it.isString }?.content
    }
    val fields = nativeInstructionKeys.map { (key, flag) ->
        // A missing boolean is unknown, never silently displayed as off.
        val effective = value(config[key], flag)
        val own = value(userConfig[key], flag)
        NativeInstructionField(key, flag, if (flag) effective != null || own != null
            else config.containsKey(key) || userConfig.containsKey(key), effective, own)
    }
    checkMcpSettingsBinding(binding, target)
    return NativeInstructionSettings(fields, file, version, binding?.generation, target)
}

internal suspend fun CodexSessionFacade.writeNativeInstructionImpl(expected: NativeInstructionSettings, key: String, value: String?) :
        Result<NativeInstructionWrite> = runCatching {
    val flag = nativeInstructionKeys[key] ?: error("Unknown native instruction setting")
    val binding = mcpBinding(null, expected.settingsTarget)
    check(binding?.generation == expected.generation) { "Codex 服务已切换，请重新读取。" }
    val current = readInstructionSettings(binding, expected.settingsTarget)
    check(current == expected) { "原生配置已变化，请重新读取。" }
    val field = current.fields.single { it.key == key }
    check(!flag || field.reported) { "此版本未返回该开关的原生状态。" }
    val wireValue: JsonElement = if (value == null) JsonNull else if (flag)
        JsonPrimitive(value.toBooleanStrict()) else JsonPrimitive(value)
    val response = client.rpc("config/batchWrite", buildJsonObject {
        put("filePath", current.configFile)
        put("expectedVersion", current.version)
        put("reloadUserConfig", true)
        put("edits", buildJsonArray {
            add(buildJsonObject {
                put("keyPath", key)
                put("value", wireValue)
                put("mergeStrategy", "replace")
            })
        })
    }, timeoutMs = 10_000, binding = binding).getOrThrow().obj()
    val status = response.str("status")
    check(status == "ok" || status == "okOverridden") { "配置写入结果未知，请重新读取。" }
    val after = readInstructionSettings(binding, expected.settingsTarget)
    val updated = after.fields.single { it.key == key }
    check(updated.userValue == value) { "原生用户配置未确认写入，请重新读取。" }
    NativeInstructionWrite(after, status == "okOverridden" || (value != null && updated.effective != value))
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.memoryAccount(binding: RustCodexRuntime.Binding) : CodexAccount? {
    val response = client.rpc("account/read", buildJsonObject { put("refreshToken", false) },
        binding = binding).getOrThrow().obj() ?: error("Invalid Codex account response")
    return response.o("account")?.let { CodexAccount(it.str("type").orEmpty(), it.str("email"), it.str("planType")) }
}

internal suspend fun CodexSessionFacade.verifyMemoryBinding(binding: RustCodexRuntime.Binding, expectedAccount: CodexAccount?) {
    check(!AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
        RustCodexRuntime.isActiveBinding(application, binding) &&
        memoryAccount(binding) == expectedAccount &&
        RustCodexRuntime.isActiveBinding(application, binding)) {
        "Codex 账号或服务已切换，请重新读取。"
    }
}

internal suspend fun CodexSessionFacade.readMemorySettings(binding: RustCodexRuntime.Binding) : NativeMemorySettings {
    val expectedAccount = memoryAccount(binding)
    verifyMemoryBinding(binding, expectedAccount)
    val response = client.rpc("config/read", buildJsonObject { put("includeLayers", true) },
        timeoutMs = 10_000, binding = binding).getOrThrow().obj() ?: error("Invalid config response")
    val config = response["config"] as? JsonObject ?: error("Missing effective config")
    val memory = config["memories"] as? JsonObject
    val feature = nativeFeatures(binding).getOrThrow().singleOrNull { it.name == "memories" }
    check(memory != null || feature != null) { "当前 Codex 未声明原生记忆配置能力。" }
    val user = response.a("layers")?.mapNotNull { it.obj() }?.singleOrNull { layer ->
        val name = layer.o("name") ?: return@singleOrNull false
        name.str("type") == "user" && (name["profile"] == null || name["profile"] == JsonNull) &&
            layer.str("disabledReason").isNullOrBlank()
    } ?: error("当前服务未返回可确认的用户配置层。")
    val file = user.o("name").str("file")?.takeIf { it.startsWith("/") } ?: error("Invalid user config path")
    val version = user.str("version")?.takeIf { it.isNotBlank() } ?: error("Missing config version")
    fun flag(key: String): Boolean? {
        val value = memory?.get(key) ?: return null
        if (value == JsonNull) return null
        return (value as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toBooleanStrictOrNull()
            ?: error("Invalid memory config flag")
    }
    verifyMemoryBinding(binding, expectedAccount)
    return NativeMemorySettings(flag("use_memories"), flag("generate_memories"), feature?.enabled,
        file, version, binding.generation, expectedAccount)
}

internal suspend fun CodexSessionFacade.nativeMemorySettingsImpl() : Result<NativeMemorySettings> = runCatching {
    val binding = requireNotNull(client.captureLocalBinding()) { "原生记忆设置需要本地 Codex 服务。" }
    readMemorySettings(binding)
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.setNativeMemorySettingImpl(expected: NativeMemorySettings, generate: Boolean, enabled: Boolean) :
        Result<NativeMemorySettingsWrite> = runCatching {
    val binding = requireNotNull(client.captureLocalBinding()) { "原生记忆设置需要本地 Codex 服务。" }
    check(binding.generation == expected.generation) { "Codex 服务已切换，请重新读取。" }
    verifyMemoryBinding(binding, expected.account)
    val current = readMemorySettings(binding)
    check(current == expected) { "原生记忆配置已变化，请重新读取。" }
    val response = client.rpc("config/batchWrite", buildJsonObject {
        put("filePath", expected.configFile)
        put("expectedVersion", expected.version)
        put("reloadUserConfig", true)
        put("edits", buildJsonArray {
            add(buildJsonObject {
                put("keyPath", if (generate) "memories.generate_memories" else "memories.use_memories")
                put("value", enabled)
                put("mergeStrategy", "replace")
            })
        })
    }, timeoutMs = 10_000, binding = binding).getOrThrow().obj()
    val status = response.str("status")
    check(status == "ok" || status == "okOverridden") { "配置写入结果未知，请重新读取。" }
    verifyMemoryBinding(binding, expected.account)
    val after = readMemorySettings(binding)
    NativeMemorySettingsWrite(after, status == "okOverridden" ||
        (if (generate) after.generateMemories else after.useMemories) != enabled)
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.shareNativeMemoryExcerptImpl(expected: NativeMemorySummary, excerpt: String) : Result<Boolean> = runCatching {
    val memory = ai.antigem.data.memory.MemoryBridgeClient
    val text = excerpt.trim()
    require(text.isNotBlank() && text.toByteArray(Charsets.UTF_8).size <= 32 * 1024 &&
        expected.summary?.contains(text) == true) { "请选择原始摘要中的非空片段（最多 32 KiB）。" }
    val binding = requireNotNull(client.captureLocalBinding(expected.threadId))
    // The public store now supports explicit runtime and HOME identity.
    // Keep both the native summary and the import pinned to that store.
    val storage = ai.antigem.data.local.RustPublicServices.memoryScope(binding.runtime.id)
    check(expected.account != null && !AuthPreferences.isRemoteEndpoint() && !AuthPreferences.currentRemoteMode &&
        storage == expected.storageScope &&
        ai.antigem.data.local.RustPublicServices.isPersistenceScopeCurrent(storage)) {
        "此会话所属的公共记忆存储已变化或不可用，请重新读取。"
    }
    val fresh = nativeMemorySummary().getOrThrow()
    check(fresh == expected) { "原生摘要或会话已变化，请重新读取并确认。" }
    val notes = memory.list(expected.storageScope).getOrThrow().second
    check(binding.generation == expected.generation &&
        ai.antigem.data.local.RustPublicServices.isPersistenceScopeCurrent(expected.storageScope))
    verifyMemoryBinding(binding, expected.account)
    requireCurrentCodexThread(expected.threadId)
    val origin = ai.antigem.data.memory.NativeMemoryOrigin.capture(
        "codex", "summary", expected.threadId, checkNotNull(expected.summary), text)
    if (origin.alreadyImported(notes, null)) return@runCatching false
    val hash = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    val saved = memory.save(id = null, file = "codex-memory-" + hash.take(24) + ".md",
        scope = "global", project = null, mode = "passive",
        description = "Codex 原生记忆摘要 · 已审核片段 · 会话 ${expected.threadId}",
        text = text, storageScope = expected.storageScope,
        origin = origin).getOrThrow()
    check(!saved.isProject && !saved.isAlways && saved.text.trim() == text) { "公共记忆保存结果异常，请核对。" }
    ai.antigem.data.memory.AgentMemory.changed()
    true
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.nativeMemoryStatusImpl() : Result<NativeMemoryStatus> = runCatching {
    val binding = requireNotNull(client.captureLocalBinding()) { "原生记忆查询需要本地 Codex 服务。" }
    val accountBefore = memoryAccount(binding)
    verifyMemoryBinding(binding, accountBefore)
    val response = client.rpc("memory/status", buildJsonObject {}, timeoutMs = 10_000, binding = binding).getOrThrow()
    verifyMemoryBinding(binding, accountBefore)
    val raw = response.obj() ?: error("Invalid memory status response")
    val count = raw.long("v2ConsolidatedThreads")?.takeIf { it in 0..Int.MAX_VALUE.toLong() }
        ?: error("Invalid consolidated thread count")
    val ready = raw.str("v2Ready")?.toBooleanStrictOrNull() ?: error("Invalid memory readiness")
    NativeMemoryStatus(count.toInt(), ready)
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

internal suspend fun CodexSessionFacade.nativeMemorySummaryImpl() : Result<NativeMemorySummary> = runCatching {
    val id = store.currentConversation.value?.takeIf { it.agent == AgentKind.CODEX && !it.paseo }?.id
        ?: error("请先打开一个本地 Codex 会话。")
    requireCurrentCodexThread(id)
    check(attachedId == id) { "请先连接当前原生会话。" }
    val binding = requireNotNull(client.captureLocalBinding(id)) { "原生记忆查询需要本地 Codex 服务。" }
    val accountBefore = memoryAccount(binding)
    val storageScope = ai.antigem.data.local.RustPublicServices.memoryScope(binding.runtime.id)
    verifyMemoryBinding(binding, accountBefore)
    val response = client.rpc("thread/memory/read", buildJsonObject { put("threadId", id) },
        timeoutMs = 10_000, binding = binding).getOrThrow()
    requireCurrentCodexThread(id)
    verifyMemoryBinding(binding, accountBefore)
    check(attachedId == id && ai.antigem.data.local.RustPublicServices.memoryScope(binding.runtime.id) == storageScope) {
        "Codex 会话或公共记忆环境已切换，请重新查询。"
    }
    val raw = response.obj() ?: error("Invalid memory summary response")
    val value = raw["summary"] ?: error("Missing memory summary")
    val summary = if (value == JsonNull) null else (value as? JsonPrimitive)
        ?.takeIf { it.isString }?.content ?: error("Invalid memory summary")
    NativeMemorySummary(id, summary, binding.generation, accountBefore, storageScope)
}.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
