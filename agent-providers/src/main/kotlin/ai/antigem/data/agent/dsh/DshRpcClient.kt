package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountClientMetadata
import ai.antigem.protocol.dsh.DshAccountProfile
import ai.antigem.protocol.dsh.DshAccountView
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshModelSelection
import ai.antigem.protocol.dsh.DshPromptImage
import ai.antigem.protocol.dsh.DshProtocol
import ai.antigem.protocol.dsh.DshRemoteException
import ai.antigem.protocol.dsh.DshRpcOutcome
import ai.antigem.protocol.dsh.DshSessionCreated
import ai.antigem.protocol.dsh.DshSessionSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.TimeZone
import java.util.UUID

/**
 * Typed client over [DshConnection] (unary RPC) and [DshMuxClient] (multiplexed WS streams)
 * covering official `@deepseek-ai/dsh` endpoints:
 * - Official DeepSeek Account OAuth (`account/*`)
 * - Sessions & Prompting (`session/*`, `workspace/*`)
 * - Models & Credentials (`session/modelCatalog`, `session/selectModel`, `credentials/*`)
 * - Approvals & User Questions (`$events/result`, `userQuestions/answer`)
 */
class DshRpcClient(
    val connection: DshConnection,
    val mux: DshMuxClient,
    private val metadataProvider: () -> DshAccountClientMetadata = { DshAccountClientMetadata() }
) {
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
    fun watchAccount(): Flow<DshAccountView> = flow {
        while (true) {
            val handle = mux.openStream("account/watch")
            try {
                handle.asFlow().collect { item ->
                    emit(DshProtocol.decodeAccountView(item))
                }
                delay(500L)
            } catch (e: java.io.IOException) {
                delay(500L)
            }
        }
    }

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
            buildJsonObject {
                put("client", metadataProvider().toJson())
                put("callbackOrigin", JsonPrimitive(callbackOrigin))
                put("loginSource", JsonPrimitive(loginSource))
            }
        )
    )

    suspend fun cancelSignIn(attemptId: String): DshAccountView = DshProtocol.decodeAccountView(
        call("account/cancelSignIn", buildJsonObject { put("attemptId", JsonPrimitive(attemptId)) })
    )

    suspend fun signOut(): DshAccountView = DshProtocol.decodeAccountView(
        call("account/signOut", buildJsonObject { put("client", metadataProvider().toJson()) })
    )

    suspend fun getAccountProfile(): DshAccountProfile? =
        DshProtocol.decodeAccountProfile(
            call("account/getProfile", buildJsonObject { put("client", metadataProvider().toJson()) })
        )

    suspend fun getAccountBalance(): DshAccountBalance? =
        DshProtocol.decodeAccountBalance(
            call("account/getBalance", buildJsonObject { put("client", metadataProvider().toJson()) })
        )

    suspend fun hasRunningAccountTasks(): Boolean =
        call("account/hasRunningAccountTasks").jsonPrimitive.booleanOrNull == true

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
            buildJsonObject {
                put("request", buildJsonObject {
                    cwd?.let { put("cwd", JsonPrimitive(it)) }
                    workspaceId?.let { put("workspaceId", JsonPrimitive(it)) }
                    agentPreset?.let { put("agentPreset", JsonPrimitive(it)) }
                    sessionId?.let { put("sessionId", JsonPrimitive(it)) }
                })
            }
        ).jsonObject
        return DshSessionCreated(
            sessionId = obj["sessionId"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            agentPreset = obj["agentPreset"]?.jsonPrimitive?.contentOrNull
        )
    }

    suspend fun renameSession(sessionId: String, title: String): String {
        val obj = call(
            "session/rename",
            buildJsonObject {
                put("request", buildJsonObject {
                    put("sessionId", JsonPrimitive(sessionId))
                    put("title", JsonPrimitive(title))
                })
            }
        ) as? JsonObject
        return obj?.get("title")?.jsonPrimitive?.contentOrNull ?: title
    }

    suspend fun forkSession(sessionId: String, atSeq: Int? = null): String {
        val obj = call(
            "session/fork",
            buildJsonObject {
                put("request", buildJsonObject {
                    put("sessionId", JsonPrimitive(sessionId))
                    atSeq?.let { put("atSeq", JsonPrimitive(it)) }
                })
            }
        ).jsonObject
        return obj["sessionId"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }

    suspend fun archiveSession(sessionId: String, stopActivity: Boolean = true) {
        call(
            "workspace/archiveSession",
            buildJsonObject {
                put("request", buildJsonObject {
                    put("sessionId", JsonPrimitive(sessionId))
                    put("stopActivity", JsonPrimitive(stopActivity))
                })
            }
        )
    }

    suspend fun unarchiveSession(sessionId: String) {
        call(
            "workspace/unarchiveSession",
            buildJsonObject {
                put("request", buildJsonObject {
                    put("sessionId", JsonPrimitive(sessionId))
                })
            }
        )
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
        call(
            "session/cancel",
            buildJsonObject {
                put("request", buildJsonObject {
                    put("sessionId", JsonPrimitive(sessionId))
                })
            }
        )
    }

    /**
     * Opens `session/follow` on `/api/remote.mux` for [sessionId].
     * Emits raw follow frames (`snapshot`, `event`, `assistant-stream`).
     */
    suspend fun openSessionFollow(
        sessionId: String,
        assistantStream: Boolean = true,
        minMessages: Int = 50,
        minTurns: Int = 2,
        maxMessages: Int = 500
    ): DshMuxClient.StreamHandle {
        val args = buildJsonObject {
            put("request", buildJsonObject {
                put("sessionId", JsonPrimitive(sessionId))
                put("assistantStream", JsonPrimitive(assistantStream))
                put("turnWindow", buildJsonObject {
                    put("minMessages", JsonPrimitive(minMessages))
                    put("minTurns", JsonPrimitive(minTurns))
                })
                put("maxMessages", JsonPrimitive(maxMessages))
            })
        }
        return mux.openStream("session/follow", args)
    }

    // ── Models & Optional API-Key Credentials ───────────────────────────────

    suspend fun listModels(): DshModelCatalog =
        DshProtocol.decodeModelCatalog(call("session/modelCatalog"))

    suspend fun selectModel(
        sessionId: String,
        provider: String,
        model: String,
        reasoningEffort: String? = null
    ): DshModelSelection {
        val res = call(
            "session/selectModel",
            buildJsonObject {
                put("request", buildJsonObject {
                    put("sessionId", JsonPrimitive(sessionId))
                    put("provider", JsonPrimitive(provider))
                    put("model", JsonPrimitive(model))
                    reasoningEffort?.takeIf { it.isNotBlank() }?.let {
                        put("reasoningEffort", JsonPrimitive(it))
                    }
                })
            }
        ) as? JsonObject
        val selected = res?.get("selected") as? JsonObject
        return DshModelSelection(
            provider = selected?.get("provider")?.jsonPrimitive?.contentOrNull ?: provider,
            model = selected?.get("model")?.jsonPrimitive?.contentOrNull ?: model,
            reasoningEffort = selected?.get("reasoningEffort")?.jsonPrimitive?.contentOrNull ?: reasoningEffort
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

    suspend fun clearProviderKey(ref: String = "DEEPSEEK_API_KEY") {
        call("credentials/unset", buildJsonObject { put("ref", JsonPrimitive(ref)) })
    }

    // ── Approvals & User Questions ──────────────────────────────────────────

    /** Responds to a waterfall `approval/request` via `$events/result`. */
    suspend fun respondApproval(eventId: String, decision: String, reason: String? = null) {
        val outcome = buildJsonObject {
            put("kind", JsonPrimitive("result"))
            put("value", buildJsonObject {
                put("decision", JsonPrimitive(decision))
                reason?.let { put("reason", JsonPrimitive(it)) }
            })
        }
        respondHostEvent(eventId, outcome)
    }

    /** Answers a `userQuestions/answer` prompt. */
    suspend fun answerUserQuestion(
        sessionId: String,
        callId: String,
        answers: List<String>
    ) {
        call(
            "userQuestions/answer",
            buildJsonObject {
                put("agentId", JsonPrimitive(sessionId))
                put("callId", JsonPrimitive(callId))
                put("answers", buildJsonArray { answers.forEach { add(JsonPrimitive(it)) } })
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
}
