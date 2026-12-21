package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountClientMetadata
import ai.antigem.protocol.dsh.DshAccountNotification
import ai.antigem.protocol.dsh.DshAccountProfile
import ai.antigem.protocol.dsh.DshAccountView
import ai.antigem.protocol.dsh.DshActionCardResult
import ai.antigem.protocol.dsh.DshAgentPreset
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshCredentialInfo
import ai.antigem.protocol.dsh.DshDiscoveredModel
import ai.antigem.protocol.dsh.DshGoalState
import ai.antigem.protocol.dsh.DshJobOutputFrame
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshMcpProbeResult
import ai.antigem.protocol.dsh.DshMcpServerView
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshModelSelection
import ai.antigem.protocol.dsh.DshPermissionPreset
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginEntry
import ai.antigem.protocol.dsh.DshPluginOperationResult
import ai.antigem.protocol.dsh.DshPluginRegistries
import ai.antigem.protocol.dsh.DshPromptImage
import ai.antigem.protocol.dsh.DshProviderInfo
import ai.antigem.protocol.dsh.DshQuestionAnswer
import ai.antigem.protocol.dsh.DshRpcOutcome
import ai.antigem.protocol.dsh.DshScheduleDelivery
import ai.antigem.protocol.dsh.DshScheduleEntry
import ai.antigem.protocol.dsh.DshSessionCreated
import ai.antigem.protocol.dsh.DshSessionReadFrame
import ai.antigem.protocol.dsh.DshSessionRefCandidate
import ai.antigem.protocol.dsh.DshSessionSummary
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.protocol.dsh.DshSkillInfo
import ai.antigem.protocol.dsh.DshSlashCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import java.io.IOException
import java.util.UUID

/**
 * Typed client over [DshConnection] (unary RPC) and [DshMuxClient] (multiplexed WS streams)
 * covering official `@deepseek-ai/dsh` endpoints:
 * - Official DeepSeek Account OAuth (`account/` methods)
 * - Sessions & Prompting (`session/` methods, `workspace/` methods)
 * - Models & Credentials (`session/modelCatalog`, `session/selectModel`, `credentials/` methods)
 * - Approvals & User Questions (`$events/result`, `userQuestions/answer`)
 */
class DshRpcClient(
    internal val connection: DshConnection,
    internal val mux: DshMuxClient,
    internal val metadataProvider: () -> DshAccountClientMetadata = { DshAccountClientMetadata() }
) {
    @Volatile
    internal var streamedUploadMissing = false

    @Volatile
    internal var preferredModelCatalogMethod: String? = null

    suspend fun call(
        endpoint: String,
        args: JsonObject = buildJsonObject {},
        replaySafe: Boolean = true
    ): JsonElement {
        return when (val outcome = connection.callRpc(endpoint, args, replaySafe)) {
            is DshRpcOutcome.Ok -> outcome.value
            is DshRpcOutcome.Error -> throw outcome.error
        }
    }

    /**
     * Subscribes to a stream on `/api/remote.mux`. Automatically re-subscribes
     * across socket generations until cancelled.
     */
    internal fun <T> watchStream(
        endpoint: String,
        args: JsonObject? = null,
        initialBackoffMs: Long = 500L,
        maxBackoffMs: Long = 8_000L,
        decode: (JsonElement) -> T?
    ): Flow<T> = flow {
        var backoffMs = initialBackoffMs
        while (true) {
            var receivedFrame = false
            try {
                val handle = if (args != null) mux.openStream(endpoint, args) else mux.openStream(endpoint)
                handle.asFlow().collect { item ->
                    receivedFrame = true
                    backoffMs = initialBackoffMs
                    decode(item)?.let { emit(it) }
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                // Reconnect timeout: retry with bounded exponential backoff below.
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: IOException) {
                if (mux.state.value == DshMuxClient.ConnectionState.UNAUTHORIZED ||
                    mux.state.value == DshMuxClient.ConnectionState.CLOSED) throw failure
                // Reconnect with bounded exponential backoff below.
            }
            delay(backoffMs)
            backoffMs = if (receivedFrame) initialBackoffMs else (backoffMs * 2).coerceAtMost(maxBackoffMs)
        }
    }

    internal fun clientArgs(block: JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
        put("client", metadataProvider().toJson())
        block()
    }

    internal fun requestArgs(block: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        put("request", buildJsonObject(block))
    }

    // ── Official DeepSeek Account OAuth (`account/*`) ───────────────────────

    suspend fun getAccountState(): DshAccountView = getAccountStateImpl()

    /**
     * Subscribes to `account/watch` on `/api/remote.mux`. Automatically re-subscribes
     * across socket generations until cancelled.
     */
    fun watchAccount(): Flow<DshAccountView> = watchAccountImpl()

    /**
     * Starts an official DeepSeek browser OAuth PKCE sign-in attempt (supports
     * WeChat / Phone / Password on `platform.deepseek.com`).
     * Requires a loopback [callbackOrigin] (`http://127.0.0.1:<port>`).
     */
    suspend fun startSignIn(
        callbackOrigin: String,
        loginSource: String = "web"
    ): DshAccountView = startSignInImpl(callbackOrigin, loginSource)

    suspend fun cancelSignIn(attemptId: String): DshAccountView = cancelSignInImpl(attemptId)

    suspend fun signOut(): DshAccountView = signOutImpl()

    suspend fun getAccountProfile(): DshAccountProfile? = getAccountProfileImpl()

    suspend fun getAccountBalance(): DshAccountBalance? = getAccountBalanceImpl()

    /** Sets the first available `deepseek-account` model as default after OAuth sign-in. */
    suspend fun initializeDefaultModel() = initializeDefaultModelImpl()

    // ── Sessions & Prompting ────────────────────────────────────────────────

    suspend fun listSessions(): List<DshSessionSummary> = listSessionsImpl()

    suspend fun createSession(
        cwd: String? = null,
        workspaceId: String? = null,
        agentPreset: String? = null,
        sessionId: String? = null
    ): DshSessionCreated = createSessionImpl(cwd, workspaceId, agentPreset, sessionId)

    suspend fun renameSession(sessionId: String, title: String): String =
        renameSessionImpl(sessionId, title)

    suspend fun forkSession(sessionId: String, atSeq: Int? = null): String =
        forkSessionImpl(sessionId, atSeq)

    suspend fun archiveSession(sessionId: String, stopActivity: Boolean = true) =
        archiveSessionImpl(sessionId, stopActivity)

    suspend fun unarchiveSession(sessionId: String) = unarchiveSessionImpl(sessionId)

    suspend fun prompt(
        sessionId: String,
        text: String,
        mode: String = "queue",
        images: List<DshPromptImage> = emptyList(),
        fileReceiptIds: List<String> = emptyList(),
        requestId: String = UUID.randomUUID().toString()
    ): String = promptImpl(sessionId, text, mode, images, fileReceiptIds, requestId)

    suspend fun cancelSession(sessionId: String) = cancelSessionImpl(sessionId)

    /** Edits, removes, or steers a queued prompt (`session/updateQueue`). */
    suspend fun updateQueue(
        sessionId: String,
        itemId: String,
        editText: String? = null,
        remove: Boolean = false,
        steer: Boolean = false
    ) = updateQueueImpl(sessionId, itemId, editText, remove, steer)

    /**
     * Stages a non-image file for a prompt, returning its `receiptId`.
     * Prefers `POST /api/session/uploadFileBinary` and falls back to `fileUploads/upload`
     * when the Host predates the binary streaming route (404).
     */
    suspend fun uploadFile(sessionId: String, bytes: ByteArray, name: String? = null): String =
        uploadFileImpl(sessionId, bytes, name)

    /** Resolve an image from this session's durable user-message reference. */
    suspend fun readAttachment(sessionId: String, ref: DshHistoryImage): ByteArray? =
        readAttachmentImpl(sessionId, ref)

    /**
     * Switches a session's permission preset.
     *
     * Prefers the official `/permission <preset>` host command (which also emits the model-visible
     * policy notice through `ctx.approval.setPolicy`), strictly verifies `result.kind == "success"`,
     * and falls back to the typed `permissionPresets/set` Remote if the command path is unavailable
     * or returns a non-success result. An empty confirmation leaves the Session projection authoritative.
     */
    suspend fun setPermissionPreset(sessionId: String, preset: String): String? =
        setPermissionPresetImpl(sessionId, preset)

    /**
     * Opens `session/follow` on `/api/remote.mux` for [sessionId].
     * Emits raw follow frames (`snapshot`, `event`, `assistant-stream`).
     */
    suspend fun openSessionFollow(
        sessionId: String,
        assistantStream: Boolean = true,
        activate: Boolean = true,
        minMessages: Int = 50,
        minTurns: Int = 2,
        maxMessages: Int = 500
    ): DshMuxClient.StreamHandle =
        openSessionFollowImpl(sessionId, assistantStream, activate, minMessages, minTurns, maxMessages)

    // ── Models & Optional API-Key Credentials ───────────────────────────────

    suspend fun listModels(): DshModelCatalog = listModelsImpl()

    suspend fun selectModel(
        sessionId: String,
        provider: String,
        model: String,
        reasoningEffort: String? = null
    ): DshModelSelection = selectModelImpl(sessionId, provider, model, reasoningEffort)

    suspend fun setProviderKey(apiKey: String, ref: String = "DEEPSEEK_API_KEY") =
        setProviderKeyImpl(apiKey, ref)

    suspend fun describeCredentials(refs: List<String>): Map<String, DshCredentialInfo> =
        describeCredentialsImpl(refs)

    suspend fun listProviders(): List<DshProviderInfo> = listProvidersImpl()

    suspend fun listConfigurableProviders(): List<DshConfigurableProvider> =
        listConfigurableProvidersImpl()

    suspend fun discoverModels(
        settingsNs: String,
        provider: String? = null,
        baseURL: String? = null,
        api: String? = null,
        apiKey: String? = null
    ): List<DshDiscoveredModel> = discoverModelsImpl(settingsNs, provider, baseURL, api, apiKey)

    suspend fun clearProviderKey(ref: String = "DEEPSEEK_API_KEY") = clearProviderKeyImpl(ref)

    // ── Approvals & User Questions ──────────────────────────────────────────

    /**
     * Responds to a waterfall `approval/request` via `$events/result`.
     * Official wire values: `"allowed-once"`, `"rejected"`, or `"next"` (pass).
     */
    suspend fun respondApproval(eventId: String, decision: String) =
        respondApprovalImpl(eventId, decision)

    /** Answers an open `user-questions/request` waterfall via `$events/result`. */
    suspend fun answerUserQuestionWaterfall(
        eventId: String,
        answers: List<DshQuestionAnswer>
    ) = answerUserQuestionWaterfallImpl(eventId, answers)

    /** Rejects/dismisses an open `user-questions/request` waterfall via `$events/result`. */
    suspend fun rejectUserQuestionWaterfall(
        eventId: String,
        message: String = "declined"
    ) = rejectUserQuestionWaterfallImpl(eventId, message)

    /** Answers a timed-out `continued` question via `userQuestions/answer`. */
    suspend fun answerContinuedUserQuestion(
        sessionId: String,
        callId: String,
        answers: List<DshQuestionAnswer>
    ) = answerContinuedUserQuestionImpl(sessionId, callId, answers)

    suspend fun respondHostEvent(eventId: String, outcome: JsonObject) =
        respondHostEventImpl(eventId, outcome)

    // ── Plugins & Plugin Market (`pluginManager/*`, `pluginMarket/*`) ───────

    suspend fun listPluginBundles(): List<DshPluginBundle> = listPluginBundlesImpl()

    suspend fun listPluginEntries(): List<DshPluginEntry> = listPluginEntriesImpl()

    suspend fun setPluginBundleEnabled(name: String, enabled: Boolean): DshPluginOperationResult =
        setPluginBundleEnabledImpl(name, enabled)

    suspend fun setPluginEntryEnabled(entryId: String, enabled: Boolean): DshPluginOperationResult =
        setPluginEntryEnabledImpl(entryId, enabled)

    suspend fun installPluginBundle(
        spec: String,
        enabled: Boolean = true,
        registry: String? = null,
        requestId: String = UUID.randomUUID().toString()
    ): DshPluginOperationResult = installPluginBundleImpl(spec, enabled, registry, requestId)

    suspend fun cancelPluginInstall(requestId: String) = cancelPluginInstallImpl(requestId)

    suspend fun removePluginBundle(name: String): DshPluginOperationResult =
        removePluginBundleImpl(name)

    suspend fun updatePluginBundle(name: String, version: String): DshPluginOperationResult =
        updatePluginBundleImpl(name, version)

    suspend fun pluginRegistries(): DshPluginRegistries = pluginRegistriesImpl()

    suspend fun listMarketIndexes(): List<DshMarketIndexSummary> = listMarketIndexesImpl()

    suspend fun searchMarket(
        url: String,
        text: String = "",
        offset: Int = 0,
        limit: Int = 50
    ): List<DshMarketPlugin> = searchMarketImpl(url, text, offset, limit)

    // ── MCP Manager & Settings (`mcpManager/*`, `settings/*`) ───────────────

    /** Subscribes to `mcpManager/watch` on `/api/remote.mux`. */
    fun watchMcpServers(): Flow<List<DshMcpServerView>> = watchMcpServersImpl()

    // ── Goals, Agent Teams, Background Jobs, Connector Accounts & @session ──

    suspend fun goalGet(sessionId: String): DshGoalState? = goalGetImpl(sessionId)

    suspend fun goalEdit(sessionId: String, id: String, revision: Int, objective: String): DshGoalState? =
        goalEditImpl(sessionId, id, revision, objective)

    suspend fun goalPause(sessionId: String, id: String, revision: Int): DshGoalState? =
        goalPauseImpl(sessionId, id, revision)

    suspend fun goalResume(sessionId: String, id: String, revision: Int): DshGoalState? =
        goalResumeImpl(sessionId, id, revision)

    suspend fun goalClear(sessionId: String, id: String, revision: Int) =
        goalClearImpl(sessionId, id, revision)

    suspend fun setAgentTeamEnabled(sessionId: String, enabled: Boolean) =
        setAgentTeamEnabledImpl(sessionId, enabled)

    fun followJobOutput(sessionId: String?, jobId: String, from: Long? = null): Flow<DshJobOutputFrame> =
        followJobOutputImpl(sessionId, jobId, from)

    suspend fun killJob(sessionId: String, jobId: String): String = killJobImpl(sessionId, jobId)

    fun watchConnectorAccounts(): Flow<List<DshConnectorAccount>> = watchConnectorAccountsImpl()

    suspend fun startConnectorOperation(key: String, operation: String): String =
        startConnectorOperationImpl(key, operation)

    suspend fun cancelConnectorOperation(key: String, id: String) =
        cancelConnectorOperationImpl(key, id)

    suspend fun sessionRefCandidates(sessionId: String, query: String): List<DshSessionRefCandidate> =
        sessionRefCandidatesImpl(sessionId, query)

    suspend fun probeMcpServer(name: String): DshMcpProbeResult = probeMcpServerImpl(name)

    suspend fun restartMcpServer(name: String) = restartMcpServerImpl(name)

    suspend fun describeSettings(): List<DshSettingsNamespace> = describeSettingsImpl()

    suspend fun mutateSettings(
        ns: String,
        ops: List<DshSettingsOp>,
        expectedRevision: Int? = null
    ): JsonElement = mutateSettingsImpl(ns, ops, expectedRevision)

    // ── Skills, Slash Commands & Presets ────────────────────────────────────

    suspend fun listSkills(sessionId: String): List<DshSkillInfo> = listSkillsImpl(sessionId)

    suspend fun listCommands(sessionId: String?): List<DshSlashCommand> = listCommandsImpl(sessionId)

    suspend fun executeCommand(sessionId: String, commandLine: String): JsonElement =
        executeCommandImpl(sessionId, commandLine)

    suspend fun listPermissionPresetsWithDefault(): Pair<List<DshPermissionPreset>, String?> =
        listPermissionPresetsWithDefaultImpl()

    suspend fun listAgentPresets(): List<DshAgentPreset> = listAgentPresetsImpl()

    suspend fun selectAgentPreset(agentId: String, presetId: String) = selectDshAgentPreset(agentId, presetId, ::call)

    /** Dispatches a user verb (`enable`, `approve`, `dismiss`, etc.) on a DSH action card. */
    suspend fun actOnActionCard(
        sessionId: String,
        cardId: String,
        verb: String,
        payload: JsonObject? = null
    ): DshActionCardResult = actOnActionCardImpl(sessionId, cardId, verb, payload)

    // ── Schedules (`schedule/*`), Account Notifications & Session Status ─────

    suspend fun listSchedules(): List<DshScheduleEntry> = listSchedulesImpl()

    suspend fun createSchedule(
        title: String,
        prompt: String,
        timing: JsonObject,
        targetSessionId: String? = null
    ): DshScheduleEntry? = createScheduleImpl(title, prompt, timing, targetSessionId)

    suspend fun setScheduleActive(
        id: String,
        active: Boolean,
        expectedUpdatedAt: String? = null
    ): DshScheduleEntry? = setScheduleActiveImpl(id, active, expectedUpdatedAt)

    suspend fun deleteSchedule(id: String, expectedUpdatedAt: String? = null) =
        deleteScheduleImpl(id, expectedUpdatedAt)

    suspend fun runScheduleNow(id: String) = runScheduleNowImpl(id)

    suspend fun deleteInactiveSchedules(): Int = deleteInactiveSchedulesImpl()

    suspend fun scheduleHistory(id: String, limit: Int = 15): List<DshScheduleDelivery> =
        scheduleHistoryImpl(id, limit)

    suspend fun getAccountNotifications(): List<DshAccountNotification> =
        getAccountNotificationsImpl()

    fun followSessionStatus(): Flow<DshSessionReadFrame> = followSessionStatusImpl()

    suspend fun markSessionRead(sessionId: String, throughTurn: Int) =
        markSessionReadImpl(sessionId, throughTurn)

    suspend fun markSessionUnread(sessionId: String) = markSessionUnreadImpl(sessionId)
}
