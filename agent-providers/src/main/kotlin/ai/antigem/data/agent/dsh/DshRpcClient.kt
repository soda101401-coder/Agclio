package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountClientMetadata
import ai.antigem.protocol.dsh.DshAccountProfile
import ai.antigem.protocol.dsh.DshAccountView
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshModelSelection
import ai.antigem.protocol.dsh.DshPromptImage
import ai.antigem.protocol.dsh.DshProtocol
import ai.antigem.protocol.dsh.DshProtocolException
import ai.antigem.protocol.dsh.DshQuestionAnswer
import android.util.Base64
import kotlinx.serialization.json.booleanOrNull
import ai.antigem.protocol.dsh.DshRemoteException
import ai.antigem.protocol.dsh.DshRpcOutcome
import ai.antigem.protocol.dsh.DshSessionCreated
import ai.antigem.protocol.dsh.DshAccountNotification
import ai.antigem.protocol.dsh.DshActionCardResult
import ai.antigem.protocol.dsh.DshScheduleDelivery
import ai.antigem.protocol.dsh.DshScheduleEntry
import ai.antigem.protocol.dsh.DshSessionReadFrame
import ai.antigem.protocol.dsh.DshAgentPreset
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshCredentialInfo
import ai.antigem.protocol.dsh.DshDiscoveredModel
import ai.antigem.protocol.dsh.DshExtensionsProtocol
import ai.antigem.protocol.dsh.DshBackgroundJob
import ai.antigem.protocol.dsh.DshConnectorAccount
import ai.antigem.protocol.dsh.DshGoalState
import ai.antigem.protocol.dsh.DshJobOutputFrame
import ai.antigem.protocol.dsh.DshProviderInfo
import ai.antigem.protocol.dsh.DshSessionRefCandidate
import ai.antigem.protocol.dsh.DshMarketIndexSummary
import ai.antigem.protocol.dsh.DshMarketPlugin
import ai.antigem.protocol.dsh.DshMcpProbeResult
import ai.antigem.protocol.dsh.DshMcpServerView
import ai.antigem.protocol.dsh.DshPermissionPreset
import ai.antigem.protocol.dsh.DshPluginBundle
import ai.antigem.protocol.dsh.DshPluginEntry
import ai.antigem.protocol.dsh.DshPluginOperationResult
import ai.antigem.protocol.dsh.DshPluginRegistries
import ai.antigem.protocol.dsh.DshSessionSummary
import ai.antigem.protocol.dsh.DshSettingsNamespace
import ai.antigem.protocol.dsh.DshSettingsOp
import ai.antigem.protocol.dsh.DshSkillInfo
import ai.antigem.protocol.dsh.DshSlashCommand
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.util.TimeZone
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
    private val connection: DshConnection,
    private val mux: DshMuxClient,
    private val metadataProvider: () -> DshAccountClientMetadata = { DshAccountClientMetadata() }
) {
    @Volatile
    private var streamedUploadMissing = false

    suspend fun call(endpoint: String, args: JsonObject = buildJsonObject {}): JsonElement {
        return when (val outcome = connection.callRpc(endpoint, args)) {
            is DshRpcOutcome.Ok -> outcome.value
            is DshRpcOutcome.Error -> throw outcome.error
        }
    }

    // ── Official DeepSeek Account OAuth (`account/*`) ───────────────────────

    suspend fun getAccountState(): DshAccountView =
        DshProtocol.decodeAccountView(call("account/getState"))

    /**
     * Subscribes to `account/watch` on `/api/remote.mux`. Automatically re-subscribes
     * across socket generations until cancelled.
     */
    private fun <T> watchStream(
        endpoint: String,
        args: JsonObject? = null,
        initialBackoffMs: Long = 500L,
        maxBackoffMs: Long = 8_000L,
        decode: (JsonElement) -> T?
    ): Flow<T> = flow {
        var backoffMs = initialBackoffMs
        while (true) {
            val handle = if (args != null) mux.openStream(endpoint, args) else mux.openStream(endpoint)
            var receivedFrame = false
            try {
                handle.asFlow().collect { item ->
                    receivedFrame = true
                    backoffMs = initialBackoffMs
                    decode(item)?.let { emit(it) }
                }
            } catch (_: IOException) {
                // Reconnect with bounded exponential backoff below.
            }
            delay(backoffMs)
            backoffMs = if (receivedFrame) initialBackoffMs else (backoffMs * 2).coerceAtMost(maxBackoffMs)
        }
    }

    fun watchAccount(): Flow<DshAccountView> =
        watchStream("account/watch", initialBackoffMs = 500L) { DshProtocol.decodeAccountView(it) }

    /**
     * Starts an official DeepSeek browser OAuth PKCE sign-in attempt (supports
     * WeChat / Phone / Password on `platform.deepseek.com`).
     * Requires a loopback [callbackOrigin] (`http://127.0.0.1:<port>`).
     */
    suspend fun startSignIn(
        callbackOrigin: String,
        loginSource: String = "web"
    ): DshAccountView = DshProtocol.decodeAccountView(
        call(
            "account/startSignIn",
            clientArgs {
                put("callbackOrigin", JsonPrimitive(callbackOrigin))
                put("loginSource", JsonPrimitive(loginSource))
            }
        )
    )

    suspend fun cancelSignIn(attemptId: String): DshAccountView = DshProtocol.decodeAccountView(
        call("account/cancelSignIn", buildJsonObject { put("attemptId", JsonPrimitive(attemptId)) })
    )

    suspend fun signOut(): DshAccountView =
        DshProtocol.decodeAccountView(call("account/signOut", clientArgs()))

    suspend fun getAccountProfile(): DshAccountProfile? =
        DshProtocol.decodeAccountProfile(call("account/getProfile", clientArgs()))

    suspend fun getAccountBalance(): DshAccountBalance? =
        DshProtocol.decodeAccountBalance(call("account/getBalance", clientArgs()))

    /** Sets the first available `deepseek-account` model as default after OAuth sign-in. */
    suspend fun initializeDefaultModel() {
        call("session/initializeDefaultModel")
    }

    // ── Sessions & Prompting ────────────────────────────────────────────────

    suspend fun listSessions(): List<DshSessionSummary> {
        val obj = call(
            "session/list",
            buildJsonObject { put("_request", buildJsonObject {}) }
        ) as? JsonObject ?: return emptyList()
        val items = obj["items"] as? JsonArray ?: return emptyList()
        return items.mapNotNull { DshProtocol.decodeSessionSummary(it) }
    }

    suspend fun createSession(
        cwd: String? = null,
        workspaceId: String? = null,
        agentPreset: String? = null,
        sessionId: String? = null
    ): DshSessionCreated {
        val obj = call(
            "session/create",
            requestArgs {
                cwd?.let { put("cwd", JsonPrimitive(it)) }
                workspaceId?.let { put("workspaceId", JsonPrimitive(it)) }
                agentPreset?.let { put("agentPreset", JsonPrimitive(it)) }
                sessionId?.let { put("sessionId", JsonPrimitive(it)) }
            }
        ).jsonObject
        return DshSessionCreated(
            sessionId = obj.str("sessionId").orEmpty(),
            agentPreset = obj.str("agentPreset")
        )
    }

    suspend fun renameSession(sessionId: String, title: String): String {
        val obj = call(
            "session/rename",
            requestArgs {
                put("sessionId", JsonPrimitive(sessionId))
                put("title", JsonPrimitive(title))
            }
        ) as? JsonObject
        return obj?.str("title") ?: title
    }

    suspend fun forkSession(sessionId: String, atSeq: Int? = null): String {
        val obj = call(
            "session/fork",
            requestArgs {
                put("sessionId", JsonPrimitive(sessionId))
                atSeq?.let { put("atSeq", JsonPrimitive(it)) }
            }
        ).jsonObject
        return obj.str("sessionId").orEmpty()
    }

    suspend fun archiveSession(sessionId: String, stopActivity: Boolean = true) {
        call(
            "workspace/archiveSession",
            requestArgs {
                put("sessionId", JsonPrimitive(sessionId))
                put("stopActivity", JsonPrimitive(stopActivity))
            }
        )
    }

    suspend fun unarchiveSession(sessionId: String) {
        call("workspace/unarchiveSession", requestArgs { put("sessionId", JsonPrimitive(sessionId)) })
    }

    suspend fun prompt(
        sessionId: String,
        text: String,
        mode: String = "queue",
        images: List<DshPromptImage> = emptyList(),
        fileReceiptIds: List<String> = emptyList(),
        requestId: String = UUID.randomUUID().toString()
    ): String {
        val args = DshProtocol.encodePromptArgs(
            sessionId = sessionId,
            text = text,
            requestId = requestId,
            mode = mode,
            images = images,
            fileReceiptIds = fileReceiptIds,
            clientTimeZone = TimeZone.getDefault().id
        )
        call("session/prompt", args)
        return requestId
    }

    suspend fun cancelSession(sessionId: String) {
        call("session/cancel", requestArgs { put("sessionId", JsonPrimitive(sessionId)) })
    }

    /** Edits, removes, or steers a queued prompt (`session/updateQueue`). */
    suspend fun updateQueue(
        sessionId: String,
        itemId: String,
        editText: String? = null,
        remove: Boolean = false,
        steer: Boolean = false
    ) {
        val action = when {
            remove -> buildJsonObject { put("kind", JsonPrimitive("remove")) }
            steer -> buildJsonObject { put("kind", JsonPrimitive("steer")) }
            else -> buildJsonObject {
                put("kind", JsonPrimitive("edit"))
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", JsonPrimitive("text"))
                        put("text", JsonPrimitive(editText.orEmpty()))
                    })
                })
            }
        }
        call(
            "session/updateQueue",
            requestArgs {
                put("sessionId", JsonPrimitive(sessionId))
                put("itemId", JsonPrimitive(itemId))
                put("action", action)
            }
        )
    }

    /**
     * Stages a non-image file for a prompt, returning its `receiptId`.
     * Prefers `POST /api/session/uploadFileBinary` and falls back to `fileUploads/upload`
     * when the Host predates the binary streaming route (404).
     */
    suspend fun uploadFile(sessionId: String, bytes: ByteArray, name: String? = null): String {
        if (!streamedUploadMissing) {
            val query = buildMap {
                put("sessionId", sessionId)
                name?.takeIf { it.isNotBlank() }?.let { put("name", it) }
            }
            val (statusCode, body) = connection.postBytes("/api/session/uploadFileBinary", bytes, query)
            if (statusCode == 404) {
                streamedUploadMissing = true
            } else if (statusCode !in 200..299) {
                throw DshConnection.HttpStatusException(statusCode, body.take(240).ifBlank { "文件上传失败" })
            } else {
                val root = runCatching { DshProtocol.json.parseToJsonElement(body).jsonObject }.getOrNull()
                    ?: throw DshProtocolException("session/uploadFileBinary: invalid response")
                if ((root["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
                    val err = root["error"] as? JsonObject
                    throw DshRemoteException(
                        code = err?.str("code") ?: "upload/failed",
                        remoteMessage = err?.str("message") ?: "文件上传失败",
                        details = err?.get("details")
                    )
                }
                val receiptId = (root["value"] as? JsonObject)?.str("receiptId")
                if (!receiptId.isNullOrBlank()) return receiptId
                throw DshProtocolException("session/uploadFileBinary: missing receiptId")
            }
        }
        val res = call(
            "fileUploads/upload",
            buildJsonObject {
                put("agentId", JsonPrimitive(sessionId))
                put("request", buildJsonObject {
                    put("data", JsonPrimitive(Base64.encodeToString(bytes, Base64.NO_WRAP)))
                    name?.takeIf { it.isNotBlank() }?.let { put("name", JsonPrimitive(it)) }
                })
            }
        ) as? JsonObject
        return res?.str("receiptId")?.takeIf { it.isNotBlank() }
            ?: throw DshProtocolException("fileUploads/upload: missing receiptId")
    }

    /**
     * Reads a durable historical image attachment (`session/attachment`).
     * Sends `{ request: { sessionId, attachmentId } }` first (official DSH contract)
     * and falls back to the nested `attachment` ref only if a host rejects bare `attachmentId`.
     */
    suspend fun readAttachment(
        sessionId: String,
        attachmentId: String,
        mediaType: String? = null,
        name: String? = null
    ): ByteArray? {
        suspend fun fetch(fullRef: Boolean): JsonElement = call(
            "session/attachment",
            requestArgs {
                put("sessionId", JsonPrimitive(sessionId))
                if (fullRef) {
                    put("attachment", buildJsonObject {
                        put("attachmentId", JsonPrimitive(attachmentId))
                        mediaType?.takeIf { it.isNotBlank() }?.let { put("mediaType", JsonPrimitive(it)) }
                        name?.takeIf { it.isNotBlank() }?.let { put("name", JsonPrimitive(it)) }
                    })
                } else {
                    put("attachmentId", JsonPrimitive(attachmentId))
                }
            }
        )
        val res = try {
            fetch(fullRef = false)
        } catch (e: DshRemoteException) {
            if (e.code == "gateway/arguments-invalid" || e.code == "gateway/input-invalid") {
                fetch(fullRef = true)
            } else {
                throw e
            }
        } as? JsonObject ?: return null
        val nested = (res["attachment"] as? JsonObject) ?: (res["result"] as? JsonObject)
        val rawData = listOfNotNull(
            res.str("data"),
            res.str("base64"),
            res.str("content"),
            res.str("dataUrl"),
            nested?.str("data"),
            nested?.str("base64"),
            nested?.str("content"),
            nested?.str("dataUrl")
        ).firstOrNull { it.isNotBlank() } ?: return null
        val b64 = if (rawData.startsWith("data:") && rawData.contains("base64,")) {
            rawData.substringAfter("base64,")
        } else {
            rawData
        }
        return runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
    }

    /**
     * Switches a session's permission preset.
     *
     * Prefers the official `/permission <preset>` host command (which also emits the model-visible
     * policy notice through `ctx.approval.setPolicy`), strictly verifies `result.kind == "success"`,
     * and falls back to the typed `permissionPresets/set` Remote if the command path is unavailable
     * or returns a non-success result. Returns the effective preset name confirmed by the host.
     */
    suspend fun setPermissionPreset(sessionId: String, preset: String): String {
        val trimmed = preset.trim()
        val commandObj = runCatching {
            executeCommand(sessionId, "/permission $trimmed")
        }.getOrNull() as? JsonObject
        val resultObj = commandObj?.get("result") as? JsonObject
        if (resultObj?.str("kind") == "success") {
            return trimmed
        }
        val res = try {
            call(
                "permissionPresets/set",
                requestArgs {
                    put("sessionId", JsonPrimitive(sessionId))
                    put("preset", JsonPrimitive(trimmed))
                }
            )
        } catch (e: DshRemoteException) {
            if (e.code == "gateway/arguments-invalid" || e.code == "gateway/input-invalid") {
                call(
                    "permissionPresets/set",
                    buildJsonObject {
                        put("sessionId", JsonPrimitive(sessionId))
                        put("preset", JsonPrimitive(trimmed))
                    }
                )
            } else {
                throw e
            }
        } as? JsonObject
        val effective = (res?.str("currentValue") ?: res?.str("preset"))?.takeIf { it.isNotBlank() }
        if (effective != null) return effective
        val cmdErr = resultObj?.takeIf { it.str("kind") == "error" }?.str("text")
        if (!cmdErr.isNullOrBlank()) throw IllegalStateException(cmdErr)
        return trimmed
    }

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
    ): DshMuxClient.StreamHandle {
        val args = requestArgs {
            put("address", buildJsonObject {
                put("kind", JsonPrimitive("session"))
                put("sessionId", JsonPrimitive(sessionId))
            })
            if (activate) {
                put("activate", JsonPrimitive(true))
            }
            if (assistantStream) {
                put("assistantStream", JsonPrimitive(true))
            }
            put("turnWindow", buildJsonObject {
                put("minMessages", JsonPrimitive(minMessages))
                put("minTurns", JsonPrimitive(minTurns))
            })
            put("maxMessages", JsonPrimitive(maxMessages))
        }
        return mux.openStream("session/follow", args)
    }

    // ── Models & Optional API-Key Credentials ───────────────────────────────

    @Volatile
    private var preferredModelCatalogMethod: String? = null

    suspend fun listModels(): DshModelCatalog {
        val primary = preferredModelCatalogMethod ?: "session/modelCatalog"
        val secondary = if (primary == "session/modelCatalog") "models/catalog" else "session/modelCatalog"
        val first = runCatching { DshProtocol.decodeModelCatalog(call(primary)) }
        if (first.isSuccess && first.getOrThrow().providers.isNotEmpty()) {
            preferredModelCatalogMethod = primary
            return first.getOrThrow()
        }
        val second = runCatching { DshProtocol.decodeModelCatalog(call(secondary)) }
        if (second.isSuccess && second.getOrThrow().providers.isNotEmpty()) {
            preferredModelCatalogMethod = secondary
            return second.getOrThrow()
        }
        return first.getOrElse { second.getOrThrow() }
    }

    suspend fun selectModel(
        sessionId: String,
        provider: String,
        model: String,
        reasoningEffort: String? = null
    ): DshModelSelection {
        val res = call(
            "session/selectModel",
            requestArgs {
                put("sessionId", JsonPrimitive(sessionId))
                put("provider", JsonPrimitive(provider))
                put("model", JsonPrimitive(model))
                reasoningEffort?.takeIf { it.isNotBlank() }?.let {
                    put("reasoningEffort", JsonPrimitive(it))
                }
            }
        ) as? JsonObject
        val selected = res?.get("selected") as? JsonObject
        return DshModelSelection(
            provider = selected?.str("provider") ?: provider,
            model = selected?.str("model") ?: model,
            reasoningEffort = selected?.str("reasoningEffort") ?: reasoningEffort
        )
    }

    suspend fun setProviderKey(apiKey: String, ref: String = "DEEPSEEK_API_KEY") {
        require(apiKey.isNotBlank()) { "API key must not be blank" }
        call(
            "credentials/set",
            buildJsonObject {
                put("ref", JsonPrimitive(ref))
                put("value", JsonPrimitive(apiKey.trim()))
            }
        )
    }

    suspend fun describeCredentials(refs: List<String>): Map<String, DshCredentialInfo> {
        if (refs.isEmpty()) return emptyMap()
        val res = call(
            "credentials/describe",
            buildJsonObject {
                put("refs", buildJsonArray { refs.forEach { add(JsonPrimitive(it)) } })
            }
        )
        return DshExtensionsProtocol.decodeCredentialMap(res)
    }

    suspend fun listProviders(): List<DshProviderInfo> =
        DshExtensionsProtocol.decodeProviderList(call("llm/listProviders"))

    suspend fun listConfigurableProviders(): List<DshConfigurableProvider> =
        DshExtensionsProtocol.decodeConfigurableProviders(call("llm/listConfigurableProviders"))

    suspend fun discoverModels(
        settingsNs: String,
        provider: String? = null,
        baseURL: String? = null,
        api: String? = null,
        apiKey: String? = null
    ): List<DshDiscoveredModel> {
        val res = call(
            "llm/discoverModels",
            buildJsonObject {
                put("settingsNs", JsonPrimitive(settingsNs))
                put("request", buildJsonObject {
                    provider?.takeIf { it.isNotBlank() }?.let { put("provider", JsonPrimitive(it)) }
                    baseURL?.takeIf { it.isNotBlank() }?.let { put("baseURL", JsonPrimitive(it)) }
                    api?.takeIf { it.isNotBlank() }?.let { put("api", JsonPrimitive(it)) }
                    apiKey?.takeIf { it.isNotBlank() }?.let { put("apiKey", JsonPrimitive(it)) }
                })
            }
        )
        return DshExtensionsProtocol.decodeDiscoveredModels(res)
    }

    suspend fun clearProviderKey(ref: String = "DEEPSEEK_API_KEY") {
        call("credentials/unset", buildJsonObject { put("ref", JsonPrimitive(ref)) })
    }

    // ── Approvals & User Questions ──────────────────────────────────────────

    /**
     * Responds to a waterfall `approval/request` via `$events/result`.
     * Official wire values: `"allowed-once"`, `"rejected"`, or `"next"` (pass).
     */
    suspend fun respondApproval(eventId: String, decision: String) {
        val outcome = if (decision == "next") {
            buildJsonObject { put("kind", JsonPrimitive("next")) }
        } else {
            buildJsonObject {
                put("kind", JsonPrimitive("result"))
                put("value", JsonPrimitive(decision))
            }
        }
        respondHostEvent(eventId, outcome)
    }

    /** Answers an open `user-questions/request` waterfall via `$events/result`. */
    suspend fun answerUserQuestionWaterfall(
        eventId: String,
        answers: List<DshQuestionAnswer>
    ) {
        val outcome = buildJsonObject {
            put("kind", JsonPrimitive("result"))
            put("value", buildJsonObject {
                put("answers", buildJsonArray { answers.forEach { add(it.toJson()) } })
            })
        }
        respondHostEvent(eventId, outcome)
    }

    /** Rejects/dismisses an open `user-questions/request` waterfall via `$events/result`. */
    suspend fun rejectUserQuestionWaterfall(
        eventId: String,
        message: String = "declined"
    ) {
        val outcome = buildJsonObject {
            put("kind", JsonPrimitive("rejected"))
            put("error", buildJsonObject {
                put("name", JsonPrimitive("UserQuestionError"))
                put("message", JsonPrimitive(message))
            })
        }
        respondHostEvent(eventId, outcome)
    }

    /** Answers a timed-out `continued` question via `userQuestions/answer`. */
    suspend fun answerContinuedUserQuestion(
        sessionId: String,
        callId: String,
        answers: List<DshQuestionAnswer>
    ) {
        call(
            "userQuestions/answer",
            buildJsonObject {
                put("agentId", JsonPrimitive(sessionId))
                put("callId", JsonPrimitive(callId))
                put("answer", buildJsonObject {
                    put("answers", buildJsonArray { answers.forEach { add(it.toJson()) } })
                })
            }
        )
    }

    suspend fun respondHostEvent(eventId: String, outcome: JsonObject) {
        for (attempt in 0..2) {
            val gen = mux.awaitReady()
            try {
                call(
                    DshProtocol.HOST_EVENTS_RESULT_ENDPOINT,
                    buildJsonObject {
                        put("clientId", JsonPrimitive(gen.clientId))
                        put("eventId", JsonPrimitive(eventId))
                        put("outcome", outcome)
                    }
                )
                mux.markWaterfallResolved(eventId)
                return
            } catch (e: DshRemoteException) {
                val stale = e.remoteMessage.contains("identifies no active event stream")
                if (!stale || attempt >= 2) throw e
                delay(300L)
            }
        }
    }

    // ── Plugins & Plugin Market (`pluginManager/*`, `pluginMarket/*`) ───────

    suspend fun listPluginBundles(): List<DshPluginBundle> =
        DshExtensionsProtocol.decodePluginBundles(call("pluginManager/listBundles"))

    suspend fun listPluginEntries(): List<DshPluginEntry> =
        DshExtensionsProtocol.decodePluginEntries(call("pluginManager/listPlugins"))

    suspend fun setPluginBundleEnabled(name: String, enabled: Boolean): DshPluginOperationResult =
        DshExtensionsProtocol.decodePluginOperationResult(
            call(
                "pluginManager/setBundleEnabled",
                buildJsonObject {
                    put("name", JsonPrimitive(name))
                    put("enabled", JsonPrimitive(enabled))
                }
            )
        )

    suspend fun setPluginEntryEnabled(entryId: String, enabled: Boolean): DshPluginOperationResult =
        DshExtensionsProtocol.decodePluginOperationResult(
            call(
                "pluginManager/setPluginEnabled",
                buildJsonObject {
                    put("id", JsonPrimitive(entryId))
                    put("enabled", JsonPrimitive(enabled))
                }
            )
        )

    suspend fun installPluginBundle(
        spec: String,
        enabled: Boolean = true,
        registry: String? = null,
        requestId: String = UUID.randomUUID().toString()
    ): DshPluginOperationResult {
        val options = buildJsonObject {
            put("enabled", JsonPrimitive(enabled))
            put("requestId", JsonPrimitive(requestId))
            registry?.takeIf { it.isNotBlank() }?.let { put("registry", JsonPrimitive(it)) }
        }
        return DshExtensionsProtocol.decodePluginOperationResult(
            call(
                "pluginManager/installBundle",
                buildJsonObject {
                    put("spec", JsonPrimitive(spec.trim()))
                    put("options", options)
                }
            )
        )
    }

    suspend fun cancelPluginInstall(requestId: String) {
        call("pluginManager/cancelInstall", buildJsonObject { put("requestId", JsonPrimitive(requestId)) })
    }

    suspend fun removePluginBundle(name: String): DshPluginOperationResult =
        DshExtensionsProtocol.decodePluginOperationResult(
            call("pluginManager/removeBundle", buildJsonObject { put("name", JsonPrimitive(name)) })
        )

    suspend fun updatePluginBundle(name: String, version: String): DshPluginOperationResult =
        DshExtensionsProtocol.decodePluginOperationResult(
            call(
                "pluginManager/updateBundle",
                buildJsonObject {
                    put("name", JsonPrimitive(name))
                    put("version", JsonPrimitive(version))
                }
            )
        )

    suspend fun pluginRegistries(): DshPluginRegistries =
        DshExtensionsProtocol.decodePluginRegistries(call("pluginManager/registries"))

    suspend fun listMarketIndexes(): List<DshMarketIndexSummary> =
        DshExtensionsProtocol.decodeMarketIndexes(call("pluginMarket/listIndexes"))

    suspend fun searchMarket(
        url: String,
        text: String = "",
        offset: Int = 0,
        limit: Int = 50
    ): List<DshMarketPlugin> = DshExtensionsProtocol.decodeMarketSearchResults(
        call(
            "pluginMarket/search",
            buildJsonObject {
                put("url", JsonPrimitive(url))
                put("query", buildJsonObject {
                    if (text.isNotBlank()) put("text", JsonPrimitive(text.trim()))
                    put("offset", JsonPrimitive(offset))
                    put("limit", JsonPrimitive(limit))
                })
            }
        )
    )

    // ── MCP Manager & Settings (`mcpManager/*`, `settings/*`) ───────────────

    /** Subscribes to `mcpManager/watch` on `/api/remote.mux`. */
    fun watchMcpServers(): Flow<List<DshMcpServerView>> =
        watchStream("mcpManager/watch", initialBackoffMs = 1_000L) { DshExtensionsProtocol.decodeMcpServerViews(it) }

    // ── Goals, Agent Teams, Background Jobs, Connector Accounts & @session ──

    suspend fun goalGet(sessionId: String): DshGoalState? =
        DshExtensionsProtocol.decodeGoalState(
            call("goals/get", buildJsonObject { put("sessionId", JsonPrimitive(sessionId)) })
        )

    suspend fun goalEdit(sessionId: String, id: String, revision: Int, objective: String): DshGoalState? =
        DshExtensionsProtocol.decodeGoalState(
            call(
                "goals/edit",
                buildJsonObject {
                    // Goal mutations are agent-scoped on the wire: the gateway descriptor
                    // expects `agentId` (the live agent, i.e. this session id) and rejects `sessionId`.
                    put("agentId", JsonPrimitive(sessionId))
                    put("ref", buildJsonObject {
                        put("id", JsonPrimitive(id))
                        put("revision", JsonPrimitive(revision))
                    })
                    put("request", buildJsonObject {
                        put("objective", JsonPrimitive(objective))
                    })
                }
            )
        )

    suspend fun goalPause(sessionId: String, id: String, revision: Int): DshGoalState? =
        goalSimpleTransition("goals/pause", sessionId, id, revision)

    suspend fun goalResume(sessionId: String, id: String, revision: Int): DshGoalState? =
        goalSimpleTransition("goals/resume", sessionId, id, revision)

    suspend fun goalClear(sessionId: String, id: String, revision: Int) {
        goalSimpleTransition("goals/clear", sessionId, id, revision)
    }

    private suspend fun goalSimpleTransition(
        method: String,
        sessionId: String,
        id: String,
        revision: Int
    ): DshGoalState? = DshExtensionsProtocol.decodeGoalState(
        call(
            method,
            buildJsonObject {
                // pause / resume / clear are agent-scoped: the descriptor requires `agentId`,
                // and an extra `sessionId` fails strict argument validation.
                put("agentId", JsonPrimitive(sessionId))
                put("ref", buildJsonObject {
                    put("id", JsonPrimitive(id))
                    put("revision", JsonPrimitive(revision))
                })
            }
        )
    )

    suspend fun setAgentTeamEnabled(sessionId: String, enabled: Boolean) {
        call(
            "agentTeams/setEnabled",
            buildJsonObject {
                put("sessionId", JsonPrimitive(sessionId))
                put("enabled", JsonPrimitive(enabled))
            }
        )
    }

    fun watchJobs(sessionId: String): Flow<List<DshBackgroundJob>> =
        watchStream(
            endpoint = "job/list",
            args = requestArgs { put("sessionId", JsonPrimitive(sessionId)) },
            initialBackoffMs = 1_000L
        ) { DshExtensionsProtocol.decodeJobListFrame(it) }

    fun followJobOutput(sessionId: String?, jobId: String, from: Long? = null): Flow<DshJobOutputFrame> = flow {
        val handle = mux.openStream(
            "job/follow",
            requestArgs {
                sessionId?.takeIf { it.isNotBlank() }?.let { put("sessionId", JsonPrimitive(it)) }
                put("jobId", JsonPrimitive(jobId))
                from?.let { put("from", JsonPrimitive(it)) }
            }
        )
        handle.asFlow().collect { item ->
            DshExtensionsProtocol.decodeJobOutputFrame(item)?.let { emit(it) }
        }
    }

    suspend fun killJob(sessionId: String, jobId: String): String {
        val res = call(
            "job/kill",
            requestArgs {
                put("sessionId", JsonPrimitive(sessionId))
                put("jobId", JsonPrimitive(jobId))
            }
        ) as? JsonObject
        return res?.str("outcome") ?: "requested"
    }

    fun watchConnectorAccounts(): Flow<List<DshConnectorAccount>> =
        watchStream("connectorAccounts/watch", initialBackoffMs = 1_000L) { DshExtensionsProtocol.decodeConnectorAccounts(it) }

    suspend fun startConnectorOperation(key: String, operation: String): String {
        val res = call(
            "connectorAccounts/start",
            buildJsonObject {
                put("key", JsonPrimitive(key))
                put("operation", JsonPrimitive(operation))
            }
        )
        return (res as? JsonPrimitive)?.contentOrNull
            ?: (res as? JsonObject)?.str("id")
            ?: ""
    }

    suspend fun cancelConnectorOperation(key: String, id: String) {
        call(
            "connectorAccounts/cancel",
            buildJsonObject {
                put("key", JsonPrimitive(key))
                put("id", JsonPrimitive(id))
            }
        )
    }

    suspend fun sessionRefCandidates(sessionId: String, query: String): List<DshSessionRefCandidate> =
        DshExtensionsProtocol.decodeSessionRefCandidates(
            call(
                "sessionReferenceResolver/candidates",
                buildJsonObject {
                    put("sessionId", JsonPrimitive(sessionId))
                    put("query", JsonPrimitive(query))
                }
            )
        )

    suspend fun probeMcpServer(name: String): DshMcpProbeResult =
        DshExtensionsProtocol.decodeMcpProbeResult(
            call("mcpManager/probe", buildJsonObject { put("name", JsonPrimitive(name)) })
        )

    suspend fun restartMcpServer(name: String) {
        call("mcpManager/restart", buildJsonObject { put("name", JsonPrimitive(name)) })
    }

    suspend fun describeSettings(): List<DshSettingsNamespace> =
        DshExtensionsProtocol.decodeSettingsNamespaces(call("settings/describe"))

    suspend fun mutateSettings(
        ns: String,
        ops: List<DshSettingsOp>,
        expectedRevision: Int? = null
    ): JsonElement = call(
        "settings/mutate",
        buildJsonObject {
            put("ns", JsonPrimitive(ns))
            put("ops", buildJsonArray { ops.forEach { add(it.toJson()) } })
            expectedRevision?.let { put("expectedRevision", JsonPrimitive(it)) }
        }
    )

    // ── Skills, Slash Commands & Presets ────────────────────────────────────

    suspend fun listSkills(sessionId: String): List<DshSkillInfo> =
        DshExtensionsProtocol.decodeSkills(
            call("skills/list", requestArgs { put("sessionId", JsonPrimitive(sessionId)) })
        )

    suspend fun listCommands(sessionId: String?): List<DshSlashCommand> =
        DshExtensionsProtocol.decodeCommands(
            call(
                "commands/list",
                buildJsonObject {
                    sessionId?.takeIf { it.isNotBlank() }?.let { put("agentId", JsonPrimitive(it)) }
                }
            )
        )

    suspend fun executeCommand(sessionId: String, commandLine: String): JsonElement {
        return try {
            call(
                "commands/execute",
                buildJsonObject {
                    put("agentId", JsonPrimitive(sessionId))
                    put("line", JsonPrimitive(commandLine))
                    put("submittedAttachments", JsonArray(emptyList()))
                }
            )
        } catch (e: DshRemoteException) {
            val msg = e.remoteMessage.lowercase()
            if ((e.code == "gateway/arguments-invalid" || e.code == "gateway/input-invalid") &&
                msg.contains("submittedattachments")
            ) {
                call(
                    "commands/execute",
                    buildJsonObject {
                        put("agentId", JsonPrimitive(sessionId))
                        put("line", JsonPrimitive(commandLine))
                        if (msg.contains("images")) {
                            put("images", JsonArray(emptyList()))
                        }
                    }
                )
            } else {
                throw e
            }
        }
    }

    suspend fun listPermissionPresetsWithDefault(): Pair<List<DshPermissionPreset>, String?> {
        val raw = call("permissionPresets/catalog")
        return DshExtensionsProtocol.decodePermissionPresets(raw) to
            DshExtensionsProtocol.decodeDefaultPermissionPreset(raw)
    }

    suspend fun listPermissionPresets(): List<DshPermissionPreset> =
        listPermissionPresetsWithDefault().first

    suspend fun listAgentPresets(): List<DshAgentPreset> =
        DshExtensionsProtocol.decodeAgentPresets(call("agentPresets/list"))

    suspend fun selectAgentPreset(presetId: String) {
        call("agentPresets/select", buildJsonObject { put("agentPreset", JsonPrimitive(presetId)) })
    }

    private fun clientArgs(block: JsonObjectBuilder.() -> Unit = {}): JsonObject = buildJsonObject {
        put("client", metadataProvider().toJson())
        block()
    }

    private fun requestArgs(block: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
        put("request", buildJsonObject(block))
    }

    /** Dispatches a user verb (`enable`, `approve`, `dismiss`, etc.) on a DSH action card. */
    suspend fun actOnActionCard(
        sessionId: String,
        cardId: String,
        verb: String,
        payload: JsonObject? = null
    ): DshActionCardResult {
        val res = call(
            "actionCards/act",
            buildJsonObject {
                put("agentId", JsonPrimitive(sessionId))
                put("cardId", JsonPrimitive(cardId))
                put("verb", JsonPrimitive(verb))
                payload?.let { put("payload", it) }
            }
        ) as? JsonObject
        val decision = res?.get("decision") as? JsonObject
        return DshActionCardResult(
            status = res?.str("status") ?: "settled",
            reason = res?.str("reason"),
            phase = decision?.str("phase")
        )
    }

    // ── Schedules (`schedule/*`), Account Notifications & Session Status ─────

    suspend fun listSchedules(): List<DshScheduleEntry> =
        DshExtensionsProtocol.decodeScheduleCatalog(call("schedule/catalog"))

    suspend fun createSchedule(
        title: String,
        prompt: String,
        timing: JsonObject,
        targetSessionId: String? = null
    ): DshScheduleEntry? {
        val res = call(
            "schedule/create",
            requestArgs {
                put("title", JsonPrimitive(title))
                put("prompt", JsonPrimitive(prompt))
                put("timing", timing)
                if (!targetSessionId.isNullOrBlank()) {
                    put("target", buildJsonObject {
                        put("kind", JsonPrimitive("session"))
                        put("sessionId", JsonPrimitive(targetSessionId))
                    })
                } else {
                    put("target", buildJsonObject { put("kind", JsonPrimitive("new")) })
                }
            }
        )
        return DshExtensionsProtocol.decodeScheduleEntry(res)
    }

    suspend fun setScheduleActive(
        id: String,
        active: Boolean,
        expectedUpdatedAt: String? = null
    ): DshScheduleEntry? {
        val res = call(
            "schedule/edit",
            requestArgs {
                put("id", JsonPrimitive(id))
                put("action", JsonPrimitive("update"))
                put("patch", buildJsonObject { put("active", JsonPrimitive(active)) })
                expectedUpdatedAt?.let { put("expectedUpdatedAt", JsonPrimitive(it)) }
            }
        )
        return DshExtensionsProtocol.decodeScheduleEntry(res)
    }

    suspend fun deleteSchedule(id: String, expectedUpdatedAt: String? = null) {
        call(
            "schedule/edit",
            requestArgs {
                put("id", JsonPrimitive(id))
                put("action", JsonPrimitive("delete"))
                expectedUpdatedAt?.let { put("expectedUpdatedAt", JsonPrimitive(it)) }
            }
        )
    }

    suspend fun runScheduleNow(id: String) {
        call("schedule/run", requestArgs { put("id", JsonPrimitive(id)) })
    }

    suspend fun deleteInactiveSchedules(): Int {
        return DshExtensionsProtocol.decodeScheduleCleanupCount(call("schedule/deleteInactive"))
            ?: error("DSH did not confirm how many schedules were deleted")
    }

    suspend fun scheduleHistory(id: String, limit: Int = 15): List<DshScheduleDelivery> =
        DshExtensionsProtocol.decodeScheduleHistory(
            call("schedule/history", requestArgs {
                put("id", JsonPrimitive(id))
                put("limit", JsonPrimitive(limit))
            })
        )

    suspend fun getAccountNotifications(): List<DshAccountNotification> =
        DshExtensionsProtocol.decodeAccountNotifications(call("account/getNotifications", clientArgs()))

    fun followSessionStatus(): Flow<DshSessionReadFrame> =
        watchStream("sessionStatus/follow", initialBackoffMs = 500L) { DshExtensionsProtocol.decodeSessionReadFrame(it) }

    suspend fun markSessionRead(sessionId: String, throughTurn: Int) {
        call(
            "sessionStatus/mark",
            buildJsonObject {
                put("sessionId", JsonPrimitive(sessionId))
                put("action", buildJsonObject {
                    put("type", JsonPrimitive("read"))
                    put("throughTurn", JsonPrimitive(throughTurn))
                })
            }
        )
    }

    suspend fun markSessionUnread(sessionId: String) {
        call(
            "sessionStatus/mark",
            buildJsonObject {
                put("sessionId", JsonPrimitive(sessionId))
                put("action", buildJsonObject { put("type", JsonPrimitive("unread")) })
            }
        )
    }

}
