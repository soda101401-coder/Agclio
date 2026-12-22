package ai.antigem.data.agent.paseo

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlType
import ai.antigem.data.agent.paseo.PaseoChatBackend.*
import ai.antigem.data.agent.updateConversationRow
import ai.antigem.data.agent.updateFocusedConversation
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.ModelQuota
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.WebSocket
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

internal fun paseoTimelineItemPhase(item: JSONObject): AgentRunPhase? {
    val type = item.optString("type").lowercase()
    return when (type) {
        "reasoning", "thinking", "thought" -> AgentRunPhase.THINKING
        "assistant_message" -> AgentRunPhase.GENERATING
        "compaction" -> {
            val status = item.optString("status").lowercase()
            if (status == "completed" || status == "done" || status == "failed") AgentRunPhase.IDLE
            else AgentRunPhase.COMPACTING
        }
        "tool_call" -> {
            val status = item.optString("status").lowercase()
            if (status == "completed" || status == "failed" || status == "canceled" || status == "cancelled" || status == "rejected") {
                AgentRunPhase.WAITING_MODEL
            } else {
                val detail = item.optJSONObject("detail")
                val kind = detail?.optString("type").orEmpty().lowercase()
                val name = item.optString("name").lowercase()
                when (kind) {
                    "read" -> AgentRunPhase.READING
                    "edit", "write" -> AgentRunPhase.EDITING
                    "search", "fetch" -> AgentRunPhase.SEARCHING
                    "shell", "worktree_setup" -> AgentRunPhase.RUNNING_COMMAND
                    "sub_agent" -> AgentRunPhase.DELEGATING
                    else -> if (name.startsWith("mcp__")) AgentRunPhase.CALLING_MCP else AgentRunPhase.RUNNING_COMMAND
                }
            }
        }
        else -> null
    }
}

internal fun PaseoChatBackend.applyTurnPhase(id: String, phase: AgentRunPhase, event: JSONObject): Boolean {
    if (id.isBlank()) return false
    val actualTurn = event.optString("turnId").takeIf { it.isNotBlank() }?.let { "native:$it" }
    val previous = turnPhases.value[id]
    val previousTurn = previous?.turnId
    if (phase.isTerminal && actualTurn != null && previousTurn?.startsWith("native:") == true &&
        actualTurn != previousTurn) return false
    val nextTurnPending = event.optBoolean("nextTurnPending")
    val visiblePhase = if (nextTurnPending) AgentRunPhase.GENERATING else phase
    val startedAt = if (phase.isActive) System.currentTimeMillis() else previous?.startedAtMs
    val turnId = if (phase.isActive) actualTurn ?: java.util.UUID.randomUUID().toString()
        else previousTurn ?: actualTurn
    turnPhases.update { it + (id to AgentRunSnapshot(
        conversationId = id,
        phase = visiblePhase,
        turnId = turnId,
        startedAtMs = startedAt,
        terminalConfirmed = phase.isTerminal && !nextTurnPending && turnId != null,
    )) }
    setAgentRunning(id, visiblePhase.isActive)
    return true
}

internal fun PaseoChatBackend.draftControlsKey(conv: Conversation?, config: PaseoConnectionConfig): DraftControlsKey? {
    if (conv?.paseo != true || !conv.id.startsWith("paseo-draft:")) return null
    val provider = conv.paseoProvider ?: return null
    val cwd = conv.workspaceUri.removePrefix("file://").ifBlank { return null }
    return DraftControlsKey(conv.id, provider, conv.modelId.orEmpty(), cwd, config)
}

internal fun PaseoChatBackend.observeChatOptionsImpl(modelId: String): Flow<List<AgentControl>> =
    combine(store.currentConversation, providers, connectionConfig, sessionControls, draftProviderControls) { conv, providers, config, sessions, draftOptions ->
        if (conv?.paseo != true) return@combine emptyList()
        val selection = config.selection
        val providerId = conv.paseoProvider ?: return@combine emptyList()
        val provider = providers.firstOrNull { it.id == providerId }
        val draft = conv.id.startsWith("paseo-draft:")
        val native = sessions[conv.id].takeUnless { draft }
        val activeModel = if (draft) conv.modelId else native?.model
        val model = provider?.models?.firstOrNull { it.id == activeModel && it.id == modelId }
        val thinking = if (draft) selection.thinkingOptionId.takeIf {
            selection.provider == providerId && selection.model == activeModel
        } ?: model?.defaultThinkingOptionId else native?.thinkingOptionId
        val mode = if (draft) selection.modeId.takeIf { selection.provider == providerId }
            ?: provider?.defaultModeId else native?.modeId
        val modes = if (draft) provider?.modes.orEmpty().map {
            AgentControlChoice(it.id, it.label, it.description.orEmpty())
        } else native?.modeChoices.orEmpty()
        buildList {
            // OpenCode's native variants can contain settings other than reasoning effort.
            val agentKind = paseoAgentKind(providerId)
            val modelVariant = agentKind == AgentKind.OPENCODE
            add(AgentControl("reasoning", if (modelVariant) "模型变体" else "推理", thinking,
                model?.thinkingOptions.orEmpty().map { AgentControlChoice(it.id, it.label, it.description.orEmpty()) },
                category = if (modelVariant) "model_config" else "thought_level",
                placement = AgentControlPlacement.QUICK))
            val permissionMode = agentKind in setOf(AgentKind.CLAUDE, AgentKind.CODEX, AgentKind.AGY)
            add(AgentControl("mode", if (permissionMode) "权限" else "模式", mode, modes,
                category = if (permissionMode) "permission" else "mode"))
            val optionControls = if (draft) draftOptions?.takeIf { it.first == draftControlsKey(conv, config) }?.second.orEmpty()
                else native?.options.orEmpty()
            optionControls.forEach { control ->
                val option = control.toAgentControl(AgentControlScope.SESSION) ?: return@forEach
                val categorized = when {
                    agentKind == AgentKind.CODEX && control.key == "plan_mode" && option.type == AgentControlType.TOGGLE ->
                        option.copy(
                            label = "Mode",
                            choices = option.choices.map { choice ->
                                choice.copy(label = if (choice.id == "true") "Plan" else "Execute")
                            },
                            category = "mode",
                            placement = AgentControlPlacement.QUICK,
                            type = AgentControlType.SELECT,
                        )
                    (agentKind == AgentKind.CODEX && control.key == "service_tier") ||
                        (agentKind == AgentKind.CLAUDE && control.key == "fast_mode") ->
                        option.copy(category = "speed", placement = AgentControlPlacement.QUICK)
                    else -> option
                }
                add(categorized.copy(id = "feature:${option.id}"))
            }
        }.filter { it.choices.isNotEmpty() }
    }

internal fun PaseoChatBackend.selectChatOptionImpl(conversationId: String?, modelId: String, optionId: String, choiceId: String) {
    val conv = store.currentConversation.value?.takeIf { it.paseo && it.id == conversationId } ?: return
    when (optionId) {
        "reasoning" -> {
            val activeModel = if (conv.id.startsWith("paseo-draft:")) conv.modelId else sessionControls.value[conv.id]?.model
            if (activeModel == modelId) selectPaseoThinking(choiceId)
        }
        "mode" -> selectPaseoMode(choiceId)
        else -> if (optionId.startsWith("feature:")) {
            val key = optionId.removePrefix("feature:")
            if (conv.id.startsWith("paseo-draft:")) {
                val catalog = draftProviderControls.value ?: return
                if (catalog.first != draftControlsKey(conv, connectionConfig.value) || conv.modelId != modelId) return
                val value = catalog.second.firstOrNull { it.key == key }?.nativeChoiceValue(choiceId) ?: return
                setDefaultProviderOption(catalog.first.provider, modelId, key, value)
            } else {
                val native = sessionControls.value[conv.id] ?: return
                if (native.model.orEmpty() != modelId) return
                val value = native.options.firstOrNull { it.key == key }?.nativeChoiceValue(choiceId) ?: return
                selectSessionProviderOption(conv.id, key, value)
            }
        }
    }
}

internal suspend fun PaseoChatBackend.loadChatQuotaImpl(agentId: String, modelId: String): ModelQuota? {
    if (agentId.startsWith("paseo-draft:")) return null
    val serverId = client.serverId?.takeIf { client.connected } ?: return null
    val features = client.serverInfo?.features.orEmpty()
    if ("usageSources" !in features && "providerUsageList" !in features) return null
    val reports = client.listAgentUsage(agentId)
    if (!client.connected || client.serverId != serverId) return null
    val windows = reports.flatMap { entry ->
        val report = entry.optJSONObject("report")?.takeIf { it.optString("status") == "available" }
        val items = report?.optJSONArray("windows") ?: return@flatMap emptyList()
        (0 until items.length()).mapNotNull { items.optJSONObject(it) }
    }
    val window = windows.firstOrNull { it.optBoolean("summary") && it.remainingFraction() != null }
        ?: windows.firstOrNull { it.remainingFraction() != null } ?: return null
    return ModelQuota(
        modelId = modelId,
        remainingFraction = window.remainingFraction(),
        resetTime = window.optString("resetsAt").takeIf { !window.isNull("resetsAt") && it.isNotBlank() },
        pillIsWeekly = window.optLong("durationSeconds") == 7 * 24 * 60 * 60L
    )
}

private fun JSONObject.remainingFraction(): Float? =
    (optDouble("remainingPct").takeIf(Double::isFinite)
        ?: optDouble("usedPct").takeIf(Double::isFinite)?.let { 100.0 - it })
        ?.takeIf { it in 0.0..100.0 }?.div(100.0)?.toFloat()

internal fun PaseoChatBackend.selectPaseoProviderImpl(provider: String, model: String?) {
    val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
    if (!conv.id.startsWith("paseo-draft:")) {
        // agent.config.apply cannot replace the native provider.
        if (provider == conv.paseoProvider && model != null) selectPaseoModel(model)
        return
    }
    val catalog = _providers.value.firstOrNull { it.id == provider && it.available } ?: return
    if (!model.isNullOrBlank() && catalog.models.none { it.id == model && it.isSelectable }) return
    val resolvedModel = model.orEmpty()
    val previous = selection
    val providerChanged = previous.provider != provider
    val modelChanged = providerChanged || previous.model != model
    store.currentConversation.value = conv.copy(paseoProvider = provider, modelId = resolvedModel)
    persistSelection(previous.copy(
        provider = provider, model = model, profileId = null,
        modeId = if (providerChanged) _providers.value.firstOrNull { it.id == provider }?.defaultModeId else previous.modeId,
        thinkingOptionId = if (modelChanged) null else previous.thinkingOptionId,
        featuresJson = if (providerChanged) "{}" else previous.featuresJson
    ))
}

internal fun PaseoChatBackend.selectPaseoModelImpl(model: String) {
    val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
    val provider = _providers.value.firstOrNull { it.id == conv.paseoProvider } ?: return
    if (provider.models.none { it.id == model && it.isSelectable }) return
    if (conv.id.startsWith("paseo-draft:")) {
        val previous = selection
        val sameProvider = previous.provider == provider.id
        store.currentConversation.value = conv.copy(modelId = model)
        persistSelection(previous.copy(
            provider = provider.id, model = model, profileId = null,
            modeId = previous.modeId.takeIf { sameProvider },
            thinkingOptionId = previous.thinkingOptionId.takeIf { sameProvider && previous.model == model },
            featuresJson = previous.featuresJson.takeIf { sameProvider } ?: "{}",
        ))
    } else {
        applySessionControls(conv, PaseoAgentSettings(provider.id, model = model))
    }
}

internal fun PaseoChatBackend.selectPaseoModeImpl(modeId: String?) {
    val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
    val providerId = conv.paseoProvider ?: return
    val draft = conv.id.startsWith("paseo-draft:")
    val availableModes = if (draft) _providers.value.firstOrNull { it.id == providerId }?.modes.orEmpty().map { it.id }
        else _sessionControls.value[conv.id]?.availableModes.orEmpty()
    if (modeId == null || modeId !in availableModes) return
    if (draft) {
        val previous = selection
        val settings = selectedSettings(providerId, conv.modelId)
        persistSelection(previous.copy(
            provider = providerId, model = settings.model, profileId = null, modeId = modeId,
            thinkingOptionId = settings.thinkingOptionId,
            featuresJson = previous.featuresJson.takeIf { previous.provider == providerId } ?: "{}",
        ))
    } else applySessionControls(conv, PaseoAgentSettings(providerId, modeId = modeId))
}

internal fun PaseoChatBackend.selectPaseoThinkingImpl(thinkingOptionId: String?) {
    val conv = store.currentConversation.value?.takeIf { it.paseo } ?: return
    val provider = _providers.value.firstOrNull { it.id == conv.paseoProvider } ?: return
    val draft = conv.id.startsWith("paseo-draft:")
    val modelId = if (draft) conv.modelId else _sessionControls.value[conv.id]?.model ?: return
    val model = provider.models.firstOrNull { it.id == modelId } ?: return
    if (thinkingOptionId == null || model.thinkingOptions.none { it.id == thinkingOptionId }) return
    if (draft) {
        val previous = selection
        val sameProvider = previous.provider == provider.id
        persistSelection(previous.copy(
            provider = provider.id, model = model.id, profileId = null,
            modeId = previous.modeId.takeIf { sameProvider },
            thinkingOptionId = thinkingOptionId,
            featuresJson = previous.featuresJson.takeIf { sameProvider } ?: "{}",
        ))
    } else applySessionControls(conv, PaseoAgentSettings(provider.id, thinkingOptionId = thinkingOptionId))
}

internal fun PaseoChatBackend.applySessionControls(conv: Conversation, settings: PaseoAgentSettings) {
    val target = client.captureConnectedSocket() ?: run {
        _error.value = "Paseo 未连接，无法修改会话设置。"
        return
    }
    scope.launch {
        runCatching {
            client.updateAgent(conv.id, settings = settings, expectedSocket = target).forEach { response ->
                val payload = response.optJSONObject("payload") ?: response
                check(payload.optBoolean("accepted")) {
                    payload.optString("error").takeUnless { it.isBlank() || it == "null" } ?: "Paseo 未接受设置修改"
                }
            }
            val response = client.request("fetch_agent_request", JSONObject().put("agentId", conv.id), expectedSocket = target)
            val agent = (response.optJSONObject("payload") ?: response).optJSONObject("agent")
            if (client.ownsSocket(target) && agent?.optString("id") == conv.id) applySnapshot(agent)
        }.onFailure {
            if (it is CancellationException) throw it
            _error.value = it.message ?: "Paseo 会话设置修改失败"
        }
    }
}

internal fun PaseoChatBackend.selectSessionProviderOptionImpl(agentId: String, key: String, value: Any) {
    val conv = store.currentConversation.value?.takeIf { it.paseo && it.id == agentId && !it.id.startsWith("paseo-draft:") } ?: return
    val provider = conv.paseoProvider ?: return
    applySessionControls(conv, PaseoAgentSettings(provider, features = mapOf(key to value)))
}

/** Native daemon resolves the available controls and effective options for new agents. */
internal suspend fun PaseoChatBackend.readDefaultProviderControlsImpl(provider: String, model: String?, cwd: String): List<PaseoOptionControl> {
    val serverId = client.serverId?.takeIf { client.connected } ?: error("请先连接 Paseo Daemon。")
    val settings = selectedSettings(provider, model)
    val target = client.captureConnectedSocket() ?: error("请先连接 Paseo Daemon。")
    val response = client.request(PaseoProtocol.providerControls(settings, cwd), expectedSocket = target)
    check(client.ownsSocket(target) && client.serverId == serverId) { "Paseo Daemon 已切换。" }
    val payload = response.optJSONObject("payload") ?: response
    if (!payload.isNull("error")) error(payload.optString("error"))
    check(payload.optString("provider") == provider) { "Provider 已切换。" }
    return paseoOptionControls(payload)
}

internal fun PaseoChatBackend.setDefaultProviderOptionImpl(provider: String, model: String?, key: String, value: Any) {
    val settings = selectedSettings(provider, model)
    val options = JSONObject(settings.features).put(key, value)
    persistSelection(selection.copy(
        provider = settings.provider, model = settings.model,
        modeId = settings.modeId, thinkingOptionId = settings.thinkingOptionId,
        featuresJson = options.toString(), profileId = null
    ))
}

internal fun PaseoChatBackend.setDefaultPaseoSelectionImpl(provider: String?, model: String?, profileId: String?) {
    val profile = profileId?.let { id -> _profiles.value.firstOrNull { it.id == id } }
    val defaultProvider = profile?.provider ?: provider?.takeIf(String::isNotBlank)
    val defaultModel = profile?.model?.takeIf(String::isNotBlank) ?: model?.takeIf(String::isNotBlank)
    val previous = selection
    val sameProvider = previous.provider == defaultProvider
    val sameModel = sameProvider && previous.model == defaultModel
    persistSelection(
        previous.copy(
            provider = defaultProvider,
            model = defaultModel,
            profileId = profile?.id,
            modeId = if (profile != null) profile.modeId else previous.modeId.takeIf { sameProvider }
                ?: _providers.value.firstOrNull { it.id == defaultProvider }?.defaultModeId,
            thinkingOptionId = if (profile != null) profile.thinkingOptionId else previous.thinkingOptionId.takeIf { sameModel },
            featuresJson = if (profile != null) profile.options?.let(::JSONObject)?.toString() ?: "{}"
                else previous.featuresJson.takeIf { sameProvider } ?: "{}"
        )
    )
    store.currentConversation.value?.takeIf { it.paseo && it.id.startsWith("paseo-draft:") }?.let { draft ->
        store.currentConversation.value = draft.copy(
            paseoProvider = defaultProvider ?: draft.paseoProvider,
            modelId = defaultModel ?: draft.modelId.takeIf { defaultProvider == null || defaultProvider == draft.paseoProvider }.orEmpty()
        )
    }
}

internal suspend fun PaseoChatBackend.loadMessagesImpl(id: String): List<ChatMessage> {
    refreshTimeline(id)
    return timelineReplicas[id]?.publishedMessages.orEmpty()
}

internal fun PaseoChatBackend.selectedProvider(): String = _providers.value.firstOrNull { it.available }?.id
    ?: throw IllegalStateException("Paseo 没有可用 Provider，请先在设置页测试连接")

internal fun PaseoChatBackend.selectedSettings(provider: String?, model: String?): PaseoAgentSettings {
    val selected = selection
    val resolvedProvider = provider?.takeIf(String::isNotBlank)
        ?: selected.provider
        ?: selectedProvider()
    val sameProvider = selected.provider == resolvedProvider
    val resolvedModel = model?.takeIf(String::isNotBlank) ?: selected.model.takeIf { sameProvider }
    val features = if (sameProvider) runCatching { JSONObject(selected.featuresJson) }.getOrNull()?.let { jsonObjectToMap(it) }.orEmpty() else emptyMap()
    return PaseoAgentSettings(
        provider = resolvedProvider,
        model = resolvedModel,
        modeId = selected.modeId.takeIf { sameProvider },
        thinkingOptionId = selected.thinkingOptionId.takeIf { sameProvider && selected.model == resolvedModel },
        features = features
    )
}

internal fun PaseoChatBackend.persistSelection(value: PaseoSelectionState) {
    val config = _connectionConfig.value.copy(selection = value)
    connectionPreferences.save(config)
    _connectionConfig.value = config
}

internal fun PaseoChatBackend.acceptTimelineEvent(id: String, payload: JSONObject, event: JSONObject) {
    val replica = timelineReplicas.computeIfAbsent(id) { TimelineReplica() }
    val epoch = payload.optString("epoch")
    val seq = payload.optLong("seq", -1)
    val item = event.optJSONObject("item")
    if (epoch.isBlank() || seq < 1 || item == null) {
        legacyTimelineRefreshes.trySend(id)
        return
    }
    val row = PaseoTimelineRow(PaseoTimelinePosition(epoch, seq), item, payload.optString("timestamp").ifBlank { event.optString("timestamp") })
    val deferredAttachmentIds = mutableListOf<String>()
    var deferredServer: String? = null
    var deferredGeneration = 0L
    var phaseTransition: AgentRunPhase? = null
    var clearRunning = false
    val needsRecovery = synchronized(replica) {
        val decision = replica.position?.classify(row.position) ?: TimelineDelivery.RECOVER
        if (replica.recovering || decision == TimelineDelivery.RECOVER) {
            if (replica.pending.size == 256) replica.pending.removeFirst()
            replica.pending.addLast(row)
            !replica.recovering
        } else {
            if (decision == TimelineDelivery.APPLY) {
                applyTimelineRow(id, replica.messages, row, live = true, deferredAttachmentIds = deferredAttachmentIds)
                if (deferredAttachmentIds.isNotEmpty()) {
                    deferredServer = client.serverId
                    deferredGeneration = replica.generation
                }
                if (turnPhases.value[id]?.isActive == true) {
                    paseoTimelineItemPhase(item)?.let { nextPhase ->
                        phaseTransition = nextPhase
                        if (nextPhase == AgentRunPhase.IDLE) {
                            val responding = _conversations.value.firstOrNull { it.id == id }?.isRunning == true
                            if (!responding) {
                                clearRunning = true
                            }
                        }
                    }
                }
                replica.revision++
                replica.position = row.position
                dirtyTimelines.add(id)
                timelinePublications.trySend(Unit)
            }
            false
        }
    }
    phaseTransition?.let { nextPhase ->
        if (nextPhase == AgentRunPhase.IDLE) {
            if (!clearRunning) {
                turnPhases.update { current ->
                    current[id]?.takeIf { it.phase == AgentRunPhase.COMPACTING }?.let {
                        current + (id to it.copy(phase = AgentRunPhase.IDLE))
                    } ?: current
                }
            } else {
                turnPhases.update { current ->
                    current[id]?.takeIf { it.isActive }?.let {
                        current + (id to it.copy(phase = AgentRunPhase.IDLE))
                    } ?: current
                }
                setAgentRunning(id, false)
            }
        } else {
            turnPhases.update { current ->
                current[id]?.takeIf { it.isActive }?.let {
                    current + (id to it.copy(phase = nextPhase))
                } ?: current
            }
        }
    }
    deferredServer?.let { server ->
        scheduleAttachmentRestore(id, replica, deferredGeneration, server, deferredAttachmentIds)
    }
    if (needsRecovery) timelineRefreshes.trySend(id)
}

internal fun PaseoChatBackend.scheduleAttachmentRestore(
    id: String,
    replica: PaseoChatBackend.TimelineReplica,
    generation: Long,
    server: String,
    nativeIds: List<String>,
) {
    if (nativeIds.isEmpty()) return
    scope.launch(Dispatchers.IO) {
        val restored = nativeIds.asSequence()
            .map { restoreAttachments(server, id, it) }
            .firstOrNull { it.isNotEmpty() }
            ?: return@launch
        val nativeIdSet = nativeIds.toSet()
        val updated = synchronized(replica) {
            if (timelineReplicas[id] !== replica || replica.generation != generation) return@synchronized false
            var changed = false
            for (index in replica.messages.indices) {
                val message = replica.messages[index]
                if (message.role == MessageRole.USER && message.id in nativeIdSet && message.attachments.isEmpty()) {
                    replica.messages[index] = message.copy(attachments = restored)
                    changed = true
                }
            }
            if (changed) {
                replica.revision++
                dirtyTimelines.add(id)
            }
            changed
        }
        if (updated) timelinePublications.trySend(Unit)
    }
}

internal fun PaseoChatBackend.applyTimelineRow(
    id: String,
    messages: MutableList<ChatMessage>,
    row: PaseoTimelineRow,
    live: Boolean,
    deferredAttachmentIds: MutableList<String>? = null,
) {
    val attachments = if (row.item.optString("type") == "user_message") {
        val clientId = (row.item.opt("clientMessageId") as? String).orEmpty()
        val messageId = (row.item.opt("messageId") as? String).orEmpty()
        val nativeIds = listOf(clientId, messageId).filter(String::isNotBlank).distinct()
        val server = client.serverId
        val submissions = _submissions.value
        val pending = nativeIds.asSequence().mapNotNull { submissions[it] }
            .firstOrNull { server != null && it.serverId == server && it.conversationId == id }
        val cached = timelineReplicas[id]?.publishedMessages
            ?.firstOrNull { it.role == MessageRole.USER && it.id in nativeIds }?.attachments.orEmpty()
        if (server != null && pending != null) {
            // Confirm native delivery before asynchronous storage so dismissing a failed RPC cannot remove its files.
            _submissions.update { current ->
                val latest = current[pending.id] ?: return@update current
                if (latest.serverId != server || latest.conversationId != id) current
                else current + (pending.id to latest.copy(accepted = true, failed = false))
            }
            if (pending.attachments.isNotEmpty()) scope.launch(Dispatchers.IO) {
                nativeIds.forEach { retainAttachments(server, id, it, pending.attachments) }
            }
        }
        val known = pending?.attachments?.takeIf { it.isNotEmpty() } ?: cached.takeIf { it.isNotEmpty() }
            ?: if (server != null) {
                if (deferredAttachmentIds != null) {
                    deferredAttachmentIds.addAll(nativeIds)
                    null
                } else {
                    nativeIds.asSequence().map { restoreAttachments(server, id, it) }
                        .firstOrNull { it.isNotEmpty() }
                }
            } else null
        // Only older initial echoes without a client ID need the existing text-based display fallback.
        // Never persist that guess under a native ID.
        known ?: if (clientId.isBlank() && messages.none { it.role == MessageRole.USER }) {
            _submissions.value.values.firstOrNull {
                it.serverId == server && it.conversationId == id && it.initial &&
                    it.text == row.item.optString("text")
            }?.attachments.orEmpty()
        } else emptyList()
    } else emptyList()
    projectPaseoRow(messages, id, row, live, attachments)
}

internal fun PaseoChatBackend.publishTimeline(id: String) {
    val replica = timelineReplicas[id] ?: return
    val messages = synchronized(replica) {
        if (timelineReplicas[id] !== replica) return@synchronized null
        if (replica.publishedRevision == replica.revision) return@synchronized null
        replica.publishedRevision = replica.revision
        val snapshot = replica.messages.toList()
        replica.publishedMessages = snapshot
        snapshot
    } ?: return
    if (store.currentConversation.value?.id == id) store.messages.value = messages
    if (_submissions.value.values.any { it.conversationId == id }) {
        val echoed = messages.asSequence().filter { it.role == MessageRole.USER }.map { it.id }.toSet()
        val first = messages.firstOrNull { it.role == MessageRole.USER }?.content
        _submissions.update { current ->
            current.filterValues {
                it.serverId != client.serverId || it.conversationId != id ||
                    (it.id !in echoed && !(it.initial && it.text == first))
            }
        }
    }
}

internal fun PaseoChatBackend.finishTimelineTurn(id: String) {
    val replica = timelineReplicas[id] ?: return
    synchronized(replica) {
        var changed = false
        for (index in replica.messages.indices) {
            val message = replica.messages[index]
            val finished = finishPaseoNarration(message)
            if (finished !== message) {
                replica.messages[index] = finished
                changed = true
            }
        }
        if (changed) replica.revision++
    }
    publishTimeline(id)
}

/** The daemon replaces its entire subscription; serialize writes and read the focus at send time. */
internal suspend fun PaseoChatBackend.subscribeFocusedTimeline(
    originSocket: WebSocket?, requestedId: String? = null,
): String? {
    if (originSocket == null) client.awaitHandshake()
    val target = originSocket ?: client.captureConnectedSocket() ?: return null
    return timelineSubscriptionMutex.withLock {
        if (!client.ownsSocket(target)) return@withLock null
        val id = store.currentConversation.value?.takeIf { it.paseo }?.id
            ?.takeIf { candidate -> _conversations.value.any { it.id == candidate } }
        if (requestedId != null && requestedId != id) return@withLock null
        client.request(
            "agent.timeline.set_subscription.request",
            JSONObject().put("agentIds", if (id == null) JSONArray() else JSONArray(listOf(id))),
            expectedSocket = target,
        )
        id?.takeIf { client.ownsSocket(target) &&
            store.currentConversation.value?.let { it.paseo && it.id == id } == true }
    }
}

internal suspend fun PaseoChatBackend.refreshTimeline(id: String) = withContext(Dispatchers.IO) {
    val replica = timelineReplicas.computeIfAbsent(id) { TimelineReplica() }
    val generation = synchronized(replica) {
        if (replica.recovering) return@withContext
        replica.recovering = true
        replica.generation
    }
    var retry = false
    var released = false
    try {
        var cursor = synchronized(replica) { replica.position }
        val messages = synchronized(replica) { if (cursor == null) mutableListOf() else replica.messages.toMutableList() }
        var payload: JSONObject
        var epoch: String
        var end: Long
        var phaseBeforePage: AgentRunSnapshot?
        while (true) {
            val after = cursor
            val request = JSONObject().put("agentId", id).put("direction", if (after == null) "tail" else "after")
                .put("limit", if (after == null) 0 else 200).put("projection", "projected")
            after?.let { request.put("cursor", JSONObject().put("epoch", it.epoch).put("seq", it.seq)) }
            phaseBeforePage = turnPhases.value[id]
            val response = client.request("fetch_agent_timeline_request", request)
            payload = response.optJSONObject("payload") ?: response
            check(payload.isNull("error")) { payload.optString("error") }
            epoch = payload.optString("epoch")
            if (after != null && (payload.optBoolean("reset") || epoch != after.epoch)) {
                cursor = null
                messages.clear()
                continue
            }
            end = payload.optJSONObject("endCursor")?.optLong("seq", 0)
                ?: payload.optJSONObject("window")?.optLong("maxSeq", 0) ?: after?.seq ?: 0L
            val entries = payload.optJSONArray("entries") ?: JSONArray()
            for (index in 0 until entries.length()) {
                val entry = entries.optJSONObject(index) ?: continue
                val item = entry.optJSONObject("item") ?: continue
                val start = entry.optLong("seqStart", index.toLong())
                if (after != null && entry.optLong("seqEnd", start) <= after.seq) continue
                applyTimelineRow(id, messages, PaseoTimelineRow(
                    PaseoTimelinePosition(epoch, start), item, entry.optString("timestamp"), overlaps = after != null && start <= after.seq,
                ), live = false)
            }
            if (!payload.optBoolean("hasNewer")) break
            check(epoch.isNotBlank() && end > (after?.seq ?: 0L)) { "Paseo 时间线游标未向前移动" }
            cursor = PaseoTimelinePosition(epoch, end)
        }
        val deferredAttachmentIds = mutableListOf<String>()
        val installed = synchronized(replica) {
            if (timelineReplicas[id] !== replica || replica.generation != generation) {
                retry = true
                return@synchronized false
            }
            replica.messages.clear()
            replica.messages.addAll(messages)
            replica.revision++
            // Settled history can replace a cached live tail, including when a terminal event
            // arrived after that cache was copied. Prefer the newer live observation.
            val phase = turnPhases.value[id]
            val settled = (if (phase !== phaseBeforePage) phase?.terminalConfirmed == true
                else payload.optJSONObject("agent")?.let {
                    it.optString("id") == id && isSettledPaseoSnapshot(it)
                } == true) && replica.pending.none { it.position.epoch != epoch || it.position.seq > end }
            if (settled) {
                replica.messages.replaceAll(::finishPaseoNarration)
            } else if (isAgentRunning(id) && replica.messages.lastOrNull()?.role == MessageRole.ASSISTANT) {
                val last = replica.messages.lastIndex
                replica.messages[last] = replica.messages[last].copy(isStreaming = true)
            }
            replica.position = epoch.takeIf(String::isNotBlank)?.let { PaseoTimelinePosition(it, end) }
            val pending = replica.pending.toList()
            replica.pending.clear()
            for (row in pending) {
                when (replica.position?.classify(row.position)) {
                    TimelineDelivery.APPLY -> {
                        applyTimelineRow(id, replica.messages, row, live = isAgentRunning(id), deferredAttachmentIds = deferredAttachmentIds)
                        replica.position = row.position
                    }
                    TimelineDelivery.RECOVER -> if (row.position.epoch == epoch) {
                        retry = true
                        replica.pending.addLast(row)
                    }
                    else -> Unit
                }
            }
            replica.recovering = false
            released = true
            true
        }
        if (installed) {
            publishTimeline(id)
            if (deferredAttachmentIds.isNotEmpty()) {
                client.serverId?.let { server ->
                    scheduleAttachmentRestore(id, replica, generation, server, deferredAttachmentIds)
                }
            }
            if (turnPhases.value[id] === phaseBeforePage) {
                payload.optJSONObject("agent")?.let { applySnapshot(it) }
            }
        }
    } catch (timeout: TimeoutCancellationException) {
        if (store.currentConversation.value?.id == id) _error.value = "读取 Paseo 会话超时。"
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (store.currentConversation.value?.id == id) _error.value = error.message ?: "读取 Paseo 会话失败"
    } finally {
        if (!released) synchronized(replica) { replica.recovering = false }
        if (retry && store.currentConversation.value?.id == id) timelineRefreshes.trySend(id)
    }
}

internal fun PaseoChatBackend.applySnapshot(agent: JSONObject) {
    val existing = _conversations.value.firstOrNull { it.id == agent.optString("id") }
    val received = agent.toConversation(existing?.paseoParentAgentId)
    val conv = if (existing == null) received else received.copy(
        createdAt = if (agent.optString("createdAt").isBlank()) existing.createdAt else received.createdAt,
        updatedAt = if (agent.optString("updatedAt").isBlank()) existing.updatedAt else received.updatedAt,
        archived = if (!agent.has("archivedAt")) existing.archived else !agent.isNull("archivedAt") && agent.optString("archivedAt").isNotBlank(),
    )
    observeSessionControls(agent)
    updateUsage(conv.id, agent.optJSONObject("lastUsage"))
    upsert(conv)
    store.currentConversation.updateFocusedConversation(conv.id) { focused ->
        conv.copy(firstPromptHandoff = focused.firstPromptHandoff)
    }
    turnPhases.update { phases ->
        val previous = phases[conv.id]
        when {
            previous?.isActive == true && !conv.isRunning ->
                phases + (conv.id to previous.copy(phase = AgentRunPhase.IDLE))
            previous?.phase?.isTerminal == true && conv.isRunning ->
                phases + (conv.id to previous.copy(phase = AgentRunPhase.IDLE, terminalConfirmed = false))
            else -> phases
        }
    }
    val pending = agent.optJSONArray("pendingPermissions")
    val server = client.serverId
    if (pending != null && server != null) {
        val mapped = (0 until pending.length()).mapNotNull { pending.optJSONObject(it) }
            .filter { it.optString("id").isNotBlank() }
            .map { pendingPermission(conv.id, it, server) }
            .associateBy { it.key }
        _permissions.update { state -> state.filterValues { it.agentId != conv.id } + mapped }
    }
}

internal fun PaseoChatBackend.updateUsage(id: String, usage: JSONObject?) {
    if (id.isBlank() || usage == null) return
    fun tokens(field: String) = (usage.opt(field) as? Number)?.toLong()?.takeIf { it >= 0 }
    val next = PaseoChatUsage(
        contextUsed = tokens("contextWindowUsedTokens"),
        contextMax = tokens("contextWindowMaxTokens")?.takeIf { it > 0 },
        input = tokens("inputTokens"),
        output = tokens("outputTokens"),
        cacheRead = tokens("cachedInputTokens")
    )
    if (next != PaseoChatUsage()) _usage.update { state ->
        val previous = state[id]
        state + (id to next.copy(
            contextUsed = next.contextUsed ?: previous?.contextUsed,
            contextMax = next.contextMax ?: previous?.contextMax,
            input = next.input ?: previous?.input,
            output = next.output ?: previous?.output,
            cacheRead = next.cacheRead ?: previous?.cacheRead
        ))
    }
}

internal fun PaseoChatBackend.upsert(conv: Conversation) {
    _conversations.update { current ->
        val index = current.indexOfFirst { it.id == conv.id }
        val previous = current.getOrNull(index)
        when {
            previous == conv -> current
            previous != null && previous.updatedAt == conv.updatedAt -> current.toMutableList().apply { set(index, conv) }
            else -> (current.filterNot { it.id == conv.id } + conv).sortedByDescending { it.updatedAt }
        }
    }
}

internal fun PaseoChatBackend.isAgentRunning(id: String): Boolean =
    _conversations.value.firstOrNull { it.id == id }?.isRunning ?: (turnPhases.value[id]?.isActive == true)

internal fun PaseoChatBackend.setAgentRunning(id: String, running: Boolean) {
    _conversations.updateConversationRow(id) { if (it.isRunning == running) it else it.copy(isRunning = running) }
    store.currentConversation.updateFocusedConversation(id) { current ->
        if (current.paseo && current.isRunning != running) current.copy(isRunning = running) else current
    }
}

internal fun PaseoChatBackend.observeSessionControls(agent: JSONObject) {
    val id = agent.optString("id").takeIf(String::isNotBlank) ?: return
    val runtime = agent.optJSONObject("runtimeInfo")
    val available = agent.optJSONArray("availableModes")
    fun JSONObject?.nativeString(key: String): String? =
        this?.takeUnless { it.isNull(key) }?.optString(key)?.takeIf(String::isNotBlank)
    val controls = SessionControls(
        model = runtime.nativeString("model"),
        modeId = agent.nativeString("currentModeId"),
        thinkingOptionId = runtime.nativeString("thinkingOptionId")
            ?: agent.nativeString("effectiveThinkingOptionId"),
        modeChoices = (0 until (available?.length() ?: 0)).mapNotNull {
            val mode = available?.optJSONObject(it) ?: return@mapNotNull null
            val modeId = mode.nativeString("id") ?: return@mapNotNull null
            val catalogMode = _providers.value.firstOrNull { it.id == agent.nativeString("provider") }
                ?.modes?.firstOrNull { it.id == modeId }
            AgentControlChoice(modeId,
                mode.nativeString("label") ?: catalogMode?.label ?: modeId,
                mode.nativeString("description") ?: catalogMode?.description.orEmpty())
        }.distinctBy { it.id },
        options = paseoOptionControls(agent),
    )
    _sessionControls.update { it + (id to controls) }
}

internal fun JSONObject.toConversation(parent: String? = null): Conversation {
    val id = optString("id")
    val labels = optJSONObject("labels") ?: JSONObject()
    val parentId = parent ?: labels.optString("paseo.parent-agent-id").takeIf(String::isNotBlank)
    val status = optString("status", "idle")
    val timestamp = parseTime(optString("updatedAt"))
    return Conversation(id = id, sessionId = id, title = optString("title").ifBlank { "Paseo Agent" }, modelId = optJSONObject("runtimeInfo")?.optString("model")?.takeIf { it.isNotBlank() && it != "null" }
        ?: optString("model").takeUnless { it == "null" }.orEmpty(),
        createdAt = parseTime(optString("createdAt")), updatedAt = timestamp,
        isRunning = status in setOf("initializing", "running") || !isNull("activeTurn"),
        runStatus = status, workspaceUri = optString("cwd").takeIf(String::isNotBlank)?.let { "file://$it" } ?: "", parentConversationId = parentId,
        agent = AgentKind.AGY, paseo = true, paseoParentAgentId = parentId, paseoWorkspaceId = optString("workspaceId").takeIf(String::isNotBlank),
        paseoProvider = optString("provider").takeIf(String::isNotBlank))
}

private fun parseTime(value: String): Long = runCatching { Instant.parse(value).toEpochMilli() }.getOrDefault(System.currentTimeMillis())
