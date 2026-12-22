package ai.antigem.data.agent.opencode

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.ModelCatalogBridgeClient
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import ai.antigem.data.agent.opencode.OpenCodeChatBackend.*

internal fun OpenCodeChatBackend.requiresFocusedCatalog(conv: Conversation?): Boolean =
    !AuthPreferences.isRemoteEndpoint() && conv?.agent == AgentKind.OPENCODE &&
        conv.acpProvider == null && !conv.paseo &&
        (client.sessionRuntimeId(conv.id) != null || conv.id in created)

internal fun OpenCodeChatBackend.focusedCatalogFor(id: String?) = focusedCatalog.value?.takeIf { it.sessionId == id }

internal fun OpenCodeChatBackend.currentModelSpeeds(): Map<String, ModelSpeed> {
    val conv = store.currentConversation.value
    return if (!requiresFocusedCatalog(conv)) _modelSpeeds.value
    else focusedCatalogFor(conv?.id)?.speeds.orEmpty()
}

internal fun OpenCodeChatBackend.observeModelSpeeds() = combine(store.currentConversation, _modelSpeeds, focusedCatalog) { conv, defaults, focus ->
    if (!requiresFocusedCatalog(conv)) defaults
    else focus?.takeIf { it.sessionId == conv?.id }?.speeds.orEmpty()
}

internal fun OpenCodeChatBackend.speedChoices(modelId: String, speeds: Map<String, ModelSpeed>, models: List<AiModel>): List<AgentControlChoice> {
    val base = speeds[modelId]?.baseId ?: modelId
    val available = models.map { it.id }.toSet()
    if (base !in available) return emptyList()
    val related = speeds.filter { (id, speed) -> id in available && speed.baseId == base && id != base }
    if (related.isEmpty()) return emptyList()
    fun choices(faster: Boolean) = related.entries.filter { it.value.faster == faster }
        .map { AgentControlChoice(it.key, it.value.label) }
    return choices(false) + AgentControlChoice(base, "标准") + choices(true)
}

internal fun OpenCodeChatBackend.refreshChatModelsImpl() {
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE && it.acpProvider == null && !it.paseo } ?: return
    if (requiresFocusedCatalog(conv)) {
        if (client.sessionRuntimeId(conv.id) == null) {
            focusedCatalogRevision.incrementAndGet()
            focusedCatalogJob?.cancel()
            focusedCatalog.value = null
            focusedCatalogLoading.value = null
            focusedCatalogError.value = conv.id to "无法确认 OpenCode 会话所属环境，请刷新原生会话列表。"
            return
        }
        refreshModelCatalog(conv.id)
    } else refreshModelCatalog(null)
}

internal fun OpenCodeChatBackend.refreshModelCatalog(sessionId: String?, nativeUpdate: Boolean = false) {
    synchronized(this) {
        val revisionCounter = if (sessionId == null) settingsCatalogRevision else focusedCatalogRevision
        val origin = if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
            else client.sessionRuntimeId(sessionId) ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id
        val bridgeScope = ModelCatalogBridgeClient.storageScope()
        val key = sessionId to origin
        val settingsKey = origin to bridgeScope
        if (sessionId == null && settingsCatalogJob?.isActive == true && settingsCatalogKey == settingsKey ||
            sessionId != null && focusedCatalogJob?.isActive == true && focusedCatalogKey == key) {
            if (nativeUpdate) {
                if (sessionId == null) settingsCatalogPending = true else focusedCatalogPending = true
            }
            return
        }
        val revision = revisionCounter.incrementAndGet()
        fun current() = revisionCounter.get() == revision &&
            (!origin.startsWith("remote:") || ModelCatalogBridgeClient.storageScope() == bridgeScope) &&
            (if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
             else client.sessionRuntimeId(sessionId) ?: ai.antigem.data.local.RuntimeEnvironments.current(application).id) == origin &&
            (sessionId == null || store.currentConversation.value?.id == sessionId)
        if (sessionId == null) { settingsCatalogPending = false; settingsCatalogJob?.cancel() }
        else { focusedCatalogPending = false; focusedCatalogJob?.cancel() }
        val job = backendScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            if (!current()) return@launch
            if (!AuthPreferences.isRemoteEndpoint() && sessionId == null &&
                ai.antigem.data.local.RustOpenCodeRuntime.activeChatConnections(application).none { it.runtimeId == origin }
            ) return@launch
            if (sessionId == null) _isRefreshingModels.value = true else {
                focusedCatalogLoading.value = sessionId
                focusedCatalogError.value = null
            }
            fun fail(message: String?) {
                if (!current()) return
                if (sessionId == null) _modelsError.value = message
                else {
                    if (focusedCatalog.value?.let { it.sessionId == sessionId && it.location.runtimeId == origin } != true) focusedCatalog.value = null
                    focusedCatalogError.value = sessionId to (message ?: "无法查询会话模型。")
                }
            }
            try {
                val location = client.catalogLocation(sessionId,
                    expectedRuntimeId = origin.takeUnless { it.startsWith("remote:") }, existingOnly = sessionId == null)
                if (!current() || (location.native && location.runtimeId != origin)) return@launch
                coroutineScope {
                    val oldFocus = focusedCatalog.value?.takeIf { it.sessionId == sessionId && client.sameServer(it.location, location) }
                    val sameSettings = sessionId == null && client.sameServer(settingsCatalogLocation, location)
                    if (sessionId == null && !sameSettings) {
                        settingsCatalogLocation = null
                        _allModels.value = emptyList()
                        _availableModels.value = emptyList()
                        _providers.value = emptyList()
                        _connectedProviders.value = emptyList()
                        _agents.value = emptyList()
                        _modelSpeeds.value = emptyMap()
                        _modelVariants.value = emptyMap()
                        modelLimits = emptyMap()
                        defaultModelId = null
                    } else if (sessionId != null && oldFocus == null) focusedCatalog.value = null
                    val oldModels = if (sessionId == null && sameSettings) _allModels.value else oldFocus?.models.orEmpty()
                    val cachedNames = if (sameSettings) _providers.value.associate { it.id to it.name } else oldModels.associate { providerOf(it.id) to it.baseName }
                    val cachedDefault = if (sameSettings) defaultModelId else oldModels.firstOrNull { it.isDefault }?.id
                    // Auxiliary reads cannot gate the model catalogue or erase its last known metadata on failure.
                    val integrations = async { kotlinx.coroutines.withTimeoutOrNull(15_000L) { client.get("/integration", location).getOrNull() } }
                    val providers = async { kotlinx.coroutines.withTimeoutOrNull(15_000L) { client.get("/provider", location).getOrNull() } }
                    val defaultResponse = async { kotlinx.coroutines.withTimeoutOrNull(15_000L) { client.get("/model/default", location).getOrNull() } }
                    val modelResponse = async {
                        val first = client.get("/model", location)
                        // Cold plugin activation may initially return an empty catalogue. Events remain authoritative.
                        if (first.getOrNull().obj().a("data")?.isEmpty() == true) {
                            delay(250)
                            client.get("/model", location)
                        } else first
                    }
                    val agentsResponse = async { kotlinx.coroutines.withTimeoutOrNull(15_000L) { client.get("/agent", location).getOrNull() } }
                    val result = modelResponse.await()
                    if (!current()) return@coroutineScope
                    result.onSuccess { res ->
                        val names = cachedNames
                        val defaultId = if (defaultResponse.isCompleted) defaultResponse.await().obj().o("data")?.let { d ->
                            val provider = d.str("providerID") ?: return@let null
                            val model = d.str("id") ?: return@let null
                            "$provider/$model"
                        } ?: cachedDefault else cachedDefault
                        val entries = res.obj().a("data") ?: error("OpenCode 模型目录返回格式异常。")
                        if (entries.isEmpty() && oldModels.isNotEmpty()) {
                            fail("OpenCode 暂未返回模型目录，保留上次目录；请稍后刷新。")
                            return@onSuccess
                        }
                        val list = entries.mapNotNull { it.obj() }
                            .filter { (it.str("type") ?: "chat") == "chat" && it.bool("enabled") != false && it.str("status") != "deprecated" }
                            .mapNotNull { m ->
                                val provider = m.str("providerID")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                                val model = m.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                                val id = "$provider/$model"
                                val free = m.a("cost").orEmpty().firstOrNull().obj()?.let { c -> (c.dbl("input") ?: 1.0) == 0.0 && (c.dbl("output") ?: 1.0) == 0.0 } == true
                                val display = m.str("name") ?: m.str("id").orEmpty()
                                val family = when {
                                    id.contains("claude", ignoreCase = true) || display.contains("claude", ignoreCase = true) -> ai.antigem.domain.model.ModelFamily.CLAUDE
                                    id.contains("gemini", ignoreCase = true) || display.contains("gemini", ignoreCase = true) -> ai.antigem.domain.model.ModelFamily.GEMINI
                                    else -> ai.antigem.domain.model.ModelFamily.OTHER
                                }
                                AiModel(
                                    id = id,
                                    displayName = display,
                                    family = family,
                                    description = buildString {
                                        append(names[provider] ?: provider)
                                        m.o("limit").long("context")?.takeIf { it > 0 }?.let { append(" · ${it / 1000}K context") }
                                        if (free) append(" · free")
                                    },
                                    isDefault = id == defaultId,
                                    key = id,
                                    baseName = names[provider] ?: provider,
                                    supportsThinking = m.o("capabilities").bool("reasoning") == true || m.o("compatibility").str("reasoningField") != null,
                                    // OpenCode does not pass images to a model whose input lacks "image" (it tells the model it cannot read them)
                                    supportsImages = m.o("capabilities").a("input")?.let { input ->
                                        input.any { (it as? JsonPrimitive)?.content?.startsWith("image") == true }
                                    }
                                )
                            }
                            .sortedWith(compareBy({ !it.isDefault }, { it.baseName.lowercase() }, { it.displayName.lowercase() }))
                        val variants = res.obj().a("data").orEmpty().mapNotNull { it.obj() }.associate { m ->
                            "${m.str("providerID").orEmpty()}/${m.str("id")}" to m.a("variants").orEmpty().mapNotNull { v -> v.obj().str("id") }
                        }.filterValues { it.isNotEmpty() }
                        val speeds = res.obj().a("data").orEmpty().mapNotNull { raw ->
                            val m = raw.obj() ?: return@mapNotNull null
                            val speed = m.o("experimental").o("speed") ?: return@mapNotNull null
                            val provider = m.str("providerID") ?: return@mapNotNull null
                            val id = m.str("id") ?: return@mapNotNull null
                            val base = speed.str("base") ?: return@mapNotNull null
                            val label = speed.str("id") ?: return@mapNotNull null
                            val faster = speed.bool("faster") ?: return@mapNotNull null
                            "$provider/$id" to ModelSpeed("$provider/$base", label, faster)
                        }.toMap()
                        val limits = res.obj().a("data").orEmpty().mapNotNull { it.obj() }.mapNotNull { m ->
                            val limit = m.o("limit") ?: return@mapNotNull null
                            val context = limit.long("context")?.toInt()?.takeIf { it > 0 }
                            val input = limit.long("input")?.toInt()?.takeIf { it > 0 }
                            val output = limit.long("output")?.toInt()?.takeIf { it > 0 }
                            if (context == null && input == null && output == null) return@mapNotNull null
                            "${m.str("providerID").orEmpty()}/${m.str("id")}" to OpenCodeModelLimits(
                                context = context,
                                input = input,
                                output = output
                            )
                        }.toMap()
                        client.verifyLocation(location)
                        if (!current()) return@onSuccess
                        val connected = if (sameSettings) _connectedProviders.value else oldFocus?.connected.orEmpty()
                        val availableAgents = if (sameSettings) _agents.value else oldFocus?.agents.orEmpty()
                        if (sessionId != null) {
                            focusedCatalog.value = FocusedCatalog(sessionId, location, connected, list, variants, speeds, limits, availableAgents)
                            focusedCatalogError.value = if (list.isEmpty()) sessionId to "OpenCode 暂未返回可用模型。" else null
                            focusedCatalogLoading.value = null
                            backendScope.launch(worker) { if (attachedId == sessionId) emitNow() }
                        } else {
                            settingsCatalogLocation = location
                            if (!sameSettings) { _providers.value = emptyList(); _connectedProviders.value = emptyList(); _agents.value = emptyList() }
                            _modelSpeeds.value = speeds
                            _modelVariants.value = variants
                            modelLimits = limits
                            _allModels.value = list
                            defaultModelId = defaultId
                            publishModels()
                            saveCachedModels(origin, list, defaultId, bridgeScope)
                            _isRefreshingModels.value = false
                        }
                        // Publish optional native metadata independently of the initial model result.
                        val providerNames = providers.await().obj().a("data")?.mapNotNull { p -> p.obj()?.let { OpenCodeProviderInfo(it.str("id") ?: return@mapNotNull null, it.str("name") ?: it.str("id")!!) } }
                        val actualDefault = defaultResponse.await().obj().o("data")?.let { d ->
                            val provider = d.str("providerID") ?: return@let null
                            val model = d.str("id") ?: return@let null
                            "$provider/$model"
                        } ?: defaultId
                        val actualConnected = integrations.await().obj().a("data")?.mapNotNull { it.obj() }
                            ?.filter { it.a("connections").orEmpty().isNotEmpty() }?.map { it.str("name") ?: it.str("id").orEmpty() }
                        val actualAgents = agentsResponse.await().obj().a("data")?.mapNotNull { it.obj() }
                            ?.filter { it.bool("hidden") != true && it.str("mode") != "subagent" }
                            ?.map { OpenCodeAgent(it.str("id").orEmpty(), it.str("name") ?: it.str("id").orEmpty(),
                                it.str("description").orEmpty(), OpenCodeTranscript.modelRef(it.o("model")), it.o("model").str("variant")) }
                        client.verifyLocation(location)
                        if (!current()) return@onSuccess
                        val updatedNames = providerNames?.associate { it.id to it.name }.orEmpty()
                        val updatedModels = list.map { model ->
                            val name = updatedNames[providerOf(model.id)] ?: model.baseName
                            model.copy(baseName = name, description = name + model.description.removePrefix(model.baseName), isDefault = model.id == actualDefault)
                        }.sortedWith(compareBy({ !it.isDefault }, { it.baseName.lowercase() }, { it.displayName.lowercase() }))
                        if (sessionId != null) {
                            focusedCatalog.value = FocusedCatalog(sessionId, location, actualConnected ?: connected, updatedModels, variants, speeds, limits, actualAgents ?: availableAgents)
                            backendScope.launch(worker) { if (attachedId == sessionId) emitNow() }
                        } else {
                            if (providerNames != null) _providers.value = providerNames
                            if (actualConnected != null) _connectedProviders.value = actualConnected
                            if (actualAgents != null) _agents.value = actualAgents
                            _allModels.value = updatedModels
                            defaultModelId = actualDefault
                            publishModels()
                            saveCachedModels(origin, updatedModels, actualDefault, bridgeScope)
                        }
                    }
                    .onFailure { fail(it.message) }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                fail(error.message)
            } finally {
                if (revisionCounter.get() == revision) {
                    if (sessionId == null) _isRefreshingModels.value = false else focusedCatalogLoading.value = null
                }
            }
        }
        if (sessionId == null) { settingsCatalogKey = settingsKey; settingsCatalogJob = job }
        else { focusedCatalogKey = key; focusedCatalogJob = job }
        job.invokeOnCompletion { failure ->
            val rerun = synchronized(this) {
                val activeJob = if (sessionId == null) settingsCatalogJob else focusedCatalogJob
                if (activeJob !== job) false else {
                    val pending = if (sessionId == null) settingsCatalogPending else focusedCatalogPending
                    if (sessionId == null) { settingsCatalogJob = null; settingsCatalogPending = false }
                    else { focusedCatalogJob = null; focusedCatalogPending = false }
                    pending && failure == null && current()
                }
            }
            if (rerun) refreshModelCatalog(sessionId)
        }
        job.start()
    }
}

/** Turns one model on or off in the picker. */
internal fun OpenCodeChatBackend.setModelEnabledImpl(modelId: String, enabled: Boolean) {
    prefs.setHiddenModels(if (enabled) prefs.hiddenModels.value - modelId else prefs.hiddenModels.value + modelId)
    publishModels()
}

/** Turns a whole provider on or off in the picker; its models keep their own on/off for when it is back on. */
internal fun OpenCodeChatBackend.setProviderEnabledImpl(providerId: String, enabled: Boolean) {
    prefs.setHiddenProviders(if (enabled) prefs.hiddenProviders.value - providerId else prefs.hiddenProviders.value + providerId)
    publishModels()
}

/** Turns every model of a provider on or off at once. */
internal fun OpenCodeChatBackend.setProviderModelsEnabledImpl(providerId: String, enabled: Boolean) {
    val ids = _allModels.value.map { it.id }.filter { providerOf(it) == providerId }.toSet()
    prefs.setHiddenModels(if (enabled) prefs.hiddenModels.value - ids else prefs.hiddenModels.value + ids)
    publishModels()
}

/**
 * Puts the turned-on models of [allModels] in the picker, and picks the chat's model again when it is gone:
 * what was picked before (if still there), else OpenCode's default, else the first one.
 */
internal fun OpenCodeChatBackend.publishModels() {
    val all = _allModels.value
    val list = all.filter { isModelVisible(it.id) }
    _availableModels.value = list
    _modelsError.value = when {
        all.isEmpty() -> "OpenCode 暂未返回可用模型，请刷新模型目录或检查提供商。"
        list.isEmpty() -> "所有模型都已关闭：请到 设置 → OpenCode → 提供商 里开启一些。"
        else -> null
    }
    val cur = _selectedModelId.value
    if (cur.isBlank() || list.none { it.id == cur }) {
        val pick = prefs.model.value.takeIf { p -> list.any { it.id == p } }
            ?: defaultModelId?.takeIf { d -> list.any { it.id == d } }
            ?: list.firstOrNull()?.id.orEmpty()
        if (store.currentConversation.value?.agent != AgentKind.OPENCODE || store.currentConversation.value?.id !in created) {
            _selectedModelId.value = pick
            draftVariantChoice.value = preferredVariantChoice(pick)
            _variant.value = rememberedVariant(pick)
        }
    } else {
        val draft = store.currentConversation.value
        if (draft?.agent == kind && draft.acpProvider == null && !draft.paseo && draft.id !in created &&
            draftVariantChoice.value == "inherit-model-variant"
        ) {
            // A cached draft may already have the right model when the native Agent catalogue arrives.
            _variant.value = rememberedVariant(cur, honorPreference = false)
        }
    }
}

/** Reads OpenCode's server config (`compaction` buffer and official `warming` cache keepalive settings) if available. */
internal fun OpenCodeChatBackend.refreshConfigImpl() {
    backendScope.launch {
        val conversation = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
        val sessionId = conversation?.id?.takeIf { client.sessionRuntimeId(it) != null || it in created }
        val directory = mcpDirectory(conversation) ?: nativeTransferDirectory()
        val scope = try {
            client.mcpLocation(directory, sessionId)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@launch
        }
        val res = client.get("/config", scope).getOrNull() ?: return@launch
        // Config.latest chooses the last document declaring the requested field.
        val documents = (res as? JsonArray)?.mapNotNull { entry ->
            entry.obj()?.takeIf { it.str("type") == "document" }?.o("info")
        }
        val root = if (documents != null) buildJsonObject {
            for (key in listOf("compaction", "warming")) {
                documents.lastOrNull { it.containsKey(key) }?.get(key)?.let { put(key, it) }
            }
        } else res.obj()?.let { it.o("data") ?: it } ?: return@launch
        val current = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE }
        if (current?.id != conversation?.id ||
            (mcpDirectory(current) ?: nativeTransferDirectory()) != directory) return@launch
        if (scope.native && sessionId == null &&
            scope.runtimeId != ai.antigem.data.local.RuntimeEnvironments.current(application).id) return@launch
        compactionConfig = OpenCodeTranscript.parseCompactionConfig(root.o("compaction"))
        backendScope.launch(worker) { if (attachedId != null) emitNow() }
    }
}

internal fun OpenCodeChatBackend.currentCatalogOrigin(): String =
    if (AuthPreferences.isRemoteEndpoint()) "remote:" + AuthPreferences.currentBridgeHttpUrl
    else ai.antigem.data.local.RuntimeEnvironments.current(application).id

private fun OpenCodeChatBackend.saveCachedModels(
    origin: String,
    models: List<AiModel>,
    defaultId: String?,
    bridgeScope: String,
) {
    if (models.isEmpty()) return
    runCatching {
        val normalized = models.take(120).map { m ->
            if (defaultId != null) m.copy(isDefault = m.id == defaultId) else m
        }
        val encoded = ai.antigem.data.agent.AgentModelCatalogCache.encodeModels(normalized, maxCount = 120)
        val payload = kotlinx.serialization.json.buildJsonObject {
            put("defaultId", kotlinx.serialization.json.JsonPrimitive(defaultId ?: ""))
            put("models", encoded)
        }.toString()
        catalogCachePrefs.edit().putString("catalog:$origin", payload).apply()
        if (ModelCatalogBridgeClient.canAttempt(bridgeScope)) {
            val providerKey = ModelCatalogBridgeClient.sanitizeProviderKey("opencode", origin)
            val modelObjs = encoded.mapNotNull {
                with(ai.antigem.data.agent.AgentModelCatalogCache) { it.asJsonObjectOrNull() }
            }
            backendScope.launch(Dispatchers.IO) {
                runCatching {
                    ModelCatalogBridgeClient.upsertCatalog(
                        provider = providerKey,
                        models = modelObjs,
                        defaultModelId = defaultId?.takeIf { it.isNotBlank() },
                        defaultFamily = ai.antigem.domain.model.ModelFamily.OTHER.name,
                        maxCount = 120,
                        scope = bridgeScope,
                    )
                }
            }
        }
    }
}

internal fun OpenCodeChatBackend.restoreBridgeCatalogIfEmpty(origin: String) {
    if (_allModels.value.isNotEmpty()) return
    val scope = ModelCatalogBridgeClient.storageScope()
    if (!ModelCatalogBridgeClient.canAttempt(scope)) return
    val revision = settingsCatalogRevision.get()
    val providerKey = ModelCatalogBridgeClient.sanitizeProviderKey("opencode", origin)
    backendScope.launch(Dispatchers.Main.immediate) {
        val snapshot = ModelCatalogBridgeClient.getCatalog(providerKey, scope = scope).getOrNull()
            ?.takeIf { it.models.isNotEmpty() } ?: return@launch
        val restored = snapshot.models.map { dto ->
            dto.toAiModel(
                defaultFamily = ai.antigem.domain.model.ModelFamily.OTHER,
                defaultKey = { it },
                defaultModelId = snapshot.defaultModelId,
            )
        }
        if (currentCatalogOrigin() != origin || settingsCatalogRevision.get() != revision ||
            ModelCatalogBridgeClient.storageScope() != scope || _allModels.value.isNotEmpty()
        ) return@launch
        _allModels.value = restored
        if (defaultModelId == null) defaultModelId = snapshot.defaultModelId
        publishModels()
    }
}

internal fun OpenCodeChatBackend.restoreCachedModelsIfEmpty(origin: String) {
    if (_allModels.value.isNotEmpty()) return
    runCatching {
        val raw = catalogCachePrefs.getString("catalog:$origin", null) ?: return
        val root = ai.antigem.data.agent.AgentModelCatalogCache.parseElement(raw)
            ?.let { with(ai.antigem.data.agent.AgentModelCatalogCache) { it.asJsonObjectOrNull() } }
            ?: return
        val savedDefault = with(ai.antigem.data.agent.AgentModelCatalogCache) {
            root.stringValue("defaultId")?.takeIf { it.isNotBlank() }
        }
        val arr = with(ai.antigem.data.agent.AgentModelCatalogCache) { root.arrayValue("models") } ?: return
        val restored = arr.mapNotNull { item ->
            with(ai.antigem.data.agent.AgentModelCatalogCache) { item.asJsonObjectOrNull() }?.let { obj ->
                ai.antigem.data.agent.AgentModelCatalogCache.decodeModel(
                    obj = obj,
                    defaultFamily = ai.antigem.domain.model.ModelFamily.OTHER,
                    defaultKey = { it },
                    defaultModelId = savedDefault,
                )
            }
        }
        if (restored.isNotEmpty()) {
            _allModels.value = restored
            if (defaultModelId == null) defaultModelId = savedDefault
            publishModels()
        }
    }
}

internal fun OpenCodeChatBackend.selectModelImpl(modelId: String) {
    val variant = rememberedVariant(modelId)
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE } ?: return
    if (conv.id !in created) {
        draftControlRevision.incrementAndGet()
        _selectedModelId.value = modelId
        draftVariantChoice.value = preferredVariantChoice(modelId)
        _variant.value = variant
        prefs.setModel(modelId)
        store.currentConversation.value = conv.copy(modelId = modelId)
        return
    }
    updateSessionModel(conv, modelId, variant)
}

/** A variant is part of the native session's selected model. */
internal fun OpenCodeChatBackend.setVariantImpl(variant: String?) {
    val modelId = _selectedModelId.value
    val conv = store.currentConversation.value?.takeIf { it.agent == AgentKind.OPENCODE } ?: return
    if (conv.id !in created) {
        draftControlRevision.incrementAndGet()
        draftVariantChoice.value = variant ?: "default-model-variant"
        _variant.value = variant
        prefs.setVariant(modelId, variant)
        return
    }
    updateSessionModel(conv, modelId, variant, expectedModel = modelId)
}

internal fun OpenCodeChatBackend.updateSessionModel(
    conv: Conversation, modelId: String, variant: String?, expectedModel: String? = null,
) {
    val ref = modelRefJson(modelId, variant) ?: return
    updateNativeControls(conv.id, model = true) { location ->
        fun owns() = isCurrentNativeSession(conv.id) && ownsFocusedSession(location)
        if (expectedModel != null && _selectedModelId.value != expectedModel) return@updateNativeControls
        val result = client.post("/session/${conv.id}/model", buildJsonObject { put("model", ref) }, location)
        if (result.isFailure) {
            if (owns()) _toasts.tryEmit("无法切换模型或推理档位：${result.exceptionOrNull()?.message}")
            return@updateNativeControls
        }
        val readRevision = nativeControlLane.modelRevision
        val session = client.get("/session/${conv.id}", location).getOrElse {
            if (owns()) _toasts.tryEmit("模型设置已提交，当前状态暂未确认：${it.message}")
            return@updateNativeControls
        }.obj().o("data")
        // The native event delivered during the read is already the fresher projection.
        if (readRevision != nativeControlLane.modelRevision || !owns()) return@updateNativeControls
        val observed = session.o("model")
        when {
            session?.str("id") != conv.id || !publishNativeModelControl(conv.id, location, observed) ->
                _toasts.tryEmit("模型设置已提交，CLI 尚未返回实际模型。")
            OpenCodeTranscript.modelRef(observed) != modelId || observed.str("variant") != ref.str("variant") ->
                _toasts.tryEmit("OpenCode 回读的模型或推理档位与请求不一致。")
        }
    }
}

internal fun OpenCodeChatBackend.preferredVariantChoice(modelId: String): String =
    if (prefs.hasVariantPreference(modelId)) prefs.variantFor(modelId) ?: "default-model-variant"
    else "inherit-model-variant"

/** Read this model's saved choice unless the current draft explicitly inherits native configuration. */
internal fun OpenCodeChatBackend.rememberedVariant(modelId: String, honorPreference: Boolean = true): String? {
    val conversation = store.currentConversation.value
    val focused = if (requiresFocusedCatalog(conversation)) focusedCatalogFor(conversation?.id) else null
    val levels = (if (requiresFocusedCatalog(conversation)) focused?.variants.orEmpty() else _modelVariants.value)[modelId].orEmpty()
    if (honorPreference && prefs.hasVariantPreference(modelId)) return prefs.variantFor(modelId)?.takeIf { it in levels }
    val configured = (if (requiresFocusedCatalog(conversation)) focused?.agents.orEmpty() else _agents.value)
        .firstOrNull { it.id == _agent.value } ?: return null
    val base = currentModelSpeeds()[modelId]?.baseId ?: modelId
    return configured.modelVariant?.takeIf {
        (configured.modelId == modelId || configured.modelId == base) && it in levels
    }
}

internal fun OpenCodeChatBackend.providerSignInImpl(location: OpenCodeBridgeClient.McpLocation, integrationId: String,
    entries: List<ProviderLogin> = _providerSignIns.value): ProviderLogin? =
    entries.firstOrNull { it.integrationId == integrationId &&
        it.location.directory == location.directory && client.sameServer(it.location, location) }

internal fun OpenCodeChatBackend.putProviderLogin(login: ProviderLogin) {
    val previous = providerSignIn(login.location, login.integrationId)
    _providerSignIns.value = _providerSignIns.value.filterNot { it === previous } + login
}

internal fun OpenCodeChatBackend.startProviderSignInImpl(location: OpenCodeBridgeClient.McpLocation, integrationId: String,
    methodId: String, answer: Map<String, JsonElement>) {
    backendScope.launch(worker) {
        if (providerSignIn(location, integrationId)?.active == true) return@launch
        var login = ProviderLogin(location, integrationId, methodId,
            observation = currentCoroutineContext()[Job])
        putProviderLogin(login)
        val started = client.startOAuth(integrationId, methodId, answer, location)
        if (providerSignIn(location, integrationId) !== login) return@launch
        val attempt = started.getOrNull()
        if (attempt == null) {
            putProviderLogin(login.copy(starting = false, observation = null,
                error = started.exceptionOrNull()?.message ?: "无法发起登录。"))
            return@launch
        }
        login = login.copy(attempt = attempt, starting = false)
        putProviderLogin(login)
        while (providerSignIn(location, integrationId) === login) {
            // New Rust hosts wait for native changes. Older hosts return
            // immediately, so only short observations need a pacing delay.
            val began = System.nanoTime()
            val result = client.oauthStatus(integrationId, attempt.id, location)
            if (providerSignIn(location, integrationId) !== login) return@launch
            when (val status = result.getOrNull()) {
                OpenCodeAuth.AttemptStatus.Pending -> Unit
                OpenCodeAuth.AttemptStatus.Complete -> {
                    putProviderLogin(login.copy(completed = true, observation = null))
                    if (location.native && location.runtimeId == ai.antigem.data.local.RuntimeEnvironments.current(application).id ||
                        !location.native && AuthPreferences.isRemoteEndpoint() &&
                        location.base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/')) refreshModels()
                    return@launch
                }
                is OpenCodeAuth.AttemptStatus.Failed -> {
                    putProviderLogin(login.copy(error = status.message, observation = null))
                    return@launch
                }
                null -> {
                    // Transport failure is not an authentication failure.
                    // Retry observation without changing the CLI's login state.
                    val failure = result.exceptionOrNull()
                    if (failure is OpenCodeLocationChangedException) {
                        putProviderLogin(login.copy(error = failure.message, observation = null))
                        return@launch
                    }
                }
            }
            val elapsed = (System.nanoTime() - began) / 1_000_000
            val remaining = 3_000L - elapsed
            if (remaining > 0) delay(remaining)
        }
    }
}

internal fun OpenCodeChatBackend.forgetProviderSignInImpl(location: OpenCodeBridgeClient.McpLocation, integrationId: String) {
    backendScope.launch(worker) {
        val previous = providerSignIn(location, integrationId)
        if (previous != null && !previous.active) _providerSignIns.value = _providerSignIns.value.filterNot { it === previous }
    }
}

internal fun OpenCodeChatBackend.cancelProviderSignInImpl(location: OpenCodeBridgeClient.McpLocation, integrationId: String) {
    backendScope.launch(worker) {
        val login = providerSignIn(location, integrationId) ?: return@launch
        val attempt = login.attempt ?: return@launch
        val result = client.cancelOAuth(integrationId, attempt.id, location)
        if (providerSignIn(location, integrationId) !== login) return@launch
        if (result.isSuccess) {
            _providerSignIns.value = _providerSignIns.value.filterNot { it === login }
            // Cancel only the HTTP observer after the native attempt was cancelled.
            login.observation?.cancel()
        } else _toasts.tryEmit(result.exceptionOrNull()?.message ?: "无法取消登录。")
    }
}

/** Switches the model of any chat (open or not); applies to its next message. */
internal suspend fun OpenCodeChatBackend.switchModelOfImpl(sessionId: String, modelId: String): Result<Unit> {
    val variant = prefs.variantFor(modelId)?.takeIf { v -> focusedCatalogFor(sessionId)?.variants?.get(modelId)?.contains(v) == true }
    val ref = modelRefJson(modelId, variant) ?: return Result.failure(IllegalArgumentException("不是 OpenCode 模型 ID：$modelId"))
    return client.post("/session/$sessionId/model", buildJsonObject { put("model", ref) }).map { }
}

internal fun OpenCodeChatBackend.workspacePath(conv: Conversation): String? {
    val path = (conv.workingDirectory?.takeIf { it.isNotBlank() } ?: conv.workspaceUri.removePrefix("file://")).takeIf { it.startsWith("/") }
        ?: return null
    val environments = ai.antigem.data.local.RuntimeEnvironments
    val runtimeId = client.sessionRuntimeId(conv.id)
    if (runtimeId == null) return environments.projectPathForCurrent(application, path)
    val runtime = checkNotNull(environments.byId(application, runtimeId)) { "OpenCode 会话所属的运行环境不可用。" }
    return environments.projectPathForRuntime(application, runtime, path)
}

/** OpenCode's model reference: {id, providerID, variant}; no variant = the model's default thinking. */
internal fun OpenCodeChatBackend.modelRefJson(modelId: String, variant: String? = null): JsonObject? {
    val provider = modelId.substringBefore('/', "")
    val model = modelId.substringAfter('/', "")
    if (provider.isBlank() || model.isBlank()) return null
    return buildJsonObject {
        put("id", model)
        put("providerID", provider)
        if (!variant.isNullOrBlank()) put("variant", variant)
    }
}
