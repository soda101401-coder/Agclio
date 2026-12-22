package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountNotification
import ai.antigem.protocol.dsh.DshAccountProfile
import ai.antigem.protocol.dsh.DshAccountView
import ai.antigem.protocol.dsh.DshConfigurableProvider
import ai.antigem.protocol.dsh.DshCredentialInfo
import ai.antigem.protocol.dsh.DshDiscoveredModel
import ai.antigem.protocol.dsh.DshExtensionsProtocol
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshModelSelection
import ai.antigem.protocol.dsh.DshPromptImage
import ai.antigem.protocol.dsh.DshProtocol
import ai.antigem.protocol.dsh.DshProtocolException
import ai.antigem.protocol.dsh.DshProviderInfo
import ai.antigem.protocol.dsh.DshQuestionAnswer
import ai.antigem.protocol.dsh.DshRemoteException
import ai.antigem.protocol.dsh.DshSessionCreated
import ai.antigem.protocol.dsh.DshSessionReadFrame
import ai.antigem.protocol.dsh.DshSessionSummary
import android.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.util.TimeZone

// Core DSH RPC implementations: account OAuth & notifications, sessions & prompting,
// models & credentials, and approvals & user questions.

// ── Official DeepSeek Account OAuth (`account/*`) ───────────────────────────

internal suspend fun DshRpcClient.getAccountStateImpl(): DshAccountView =
    DshProtocol.decodeAccountView(call("account/getState"))

internal fun DshRpcClient.watchAccountImpl(): Flow<DshAccountView> =
    watchStream("account/watch", initialBackoffMs = 500L) { DshProtocol.decodeAccountView(it) }

internal suspend fun DshRpcClient.startSignInImpl(
    callbackOrigin: String,
    loginSource: String
): DshAccountView = DshProtocol.decodeAccountView(
    call(
        "account/startSignIn",
        clientArgs {
            put("callbackOrigin", JsonPrimitive(callbackOrigin))
            put("loginSource", JsonPrimitive(loginSource))
        }
    )
)

internal suspend fun DshRpcClient.cancelSignInImpl(attemptId: String): DshAccountView =
    DshProtocol.decodeAccountView(
        call("account/cancelSignIn", buildJsonObject { put("attemptId", JsonPrimitive(attemptId)) })
    )

internal suspend fun DshRpcClient.signOutImpl(): DshAccountView =
    DshProtocol.decodeAccountView(call("account/signOut", clientArgs()))

internal suspend fun DshRpcClient.getAccountProfileImpl(): DshAccountProfile? =
    DshProtocol.decodeAccountProfile(call("account/getProfile", clientArgs()))

internal suspend fun DshRpcClient.getAccountBalanceImpl(): DshAccountBalance? =
    DshProtocol.decodeAccountBalance(call("account/getBalance", clientArgs()))

internal suspend fun DshRpcClient.getAccountNotificationsImpl(): List<DshAccountNotification> =
    DshExtensionsProtocol.decodeAccountNotifications(call("account/getNotifications", clientArgs()))

internal suspend fun DshRpcClient.initializeDefaultModelImpl() =
    initializeDshDefaultModel { endpoint -> call(endpoint) }

internal suspend fun initializeDshDefaultModel(invoke: suspend (String) -> Unit) {
    try {
        invoke("models/initializeDefaultModel")
    } catch (failure: DshConnection.HttpStatusException) {
        if (failure.statusCode != 404) throw failure
        invoke("session/initializeDefaultModel")
    } catch (failure: DshRemoteException) {
        // A withdrawn definition, a denied request, or a failed provider call
        // may not be retried through a different mutating endpoint.
        if (failure.code != "gateway/invocation-unavailable") throw failure
        invoke("session/initializeDefaultModel")
    }
}

// ── Sessions, Prompting, Attachments & Session Status ───────────────────────

internal suspend fun DshRpcClient.listSessionsImpl(): List<DshSessionSummary> {
    val obj = call(
        "session/list",
        buildJsonObject { put("_request", buildJsonObject {}) }
    ) as? JsonObject ?: return emptyList()
    val items = obj["items"] as? JsonArray ?: return emptyList()
    return items.mapNotNull { DshProtocol.decodeSessionSummary(it) }
}

internal suspend fun DshRpcClient.createSessionImpl(
    cwd: String?,
    workspaceId: String?,
    agentPreset: String?,
    sessionId: String?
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

internal suspend fun DshRpcClient.renameSessionImpl(sessionId: String, title: String): String {
    val obj = call(
        "session/rename",
        requestArgs {
            put("sessionId", JsonPrimitive(sessionId))
            put("title", JsonPrimitive(title))
        }
    ) as? JsonObject
    return obj?.str("title") ?: title
}

internal suspend fun DshRpcClient.forkSessionImpl(sessionId: String, atSeq: Int?): String {
    val obj = call(
        "session/fork",
        requestArgs {
            put("sessionId", JsonPrimitive(sessionId))
            atSeq?.let { put("atSeq", JsonPrimitive(it)) }
        }
    ).jsonObject
    return obj.str("sessionId").orEmpty()
}

internal suspend fun DshRpcClient.archiveSessionImpl(sessionId: String, stopActivity: Boolean) {
    call(
        "workspace/archiveSession",
        requestArgs {
            put("sessionId", JsonPrimitive(sessionId))
            put("stopActivity", JsonPrimitive(stopActivity))
        }
    )
}

internal suspend fun DshRpcClient.unarchiveSessionImpl(sessionId: String) {
    call("workspace/unarchiveSession", requestArgs { put("sessionId", JsonPrimitive(sessionId)) })
}

internal suspend fun DshRpcClient.promptImpl(
    sessionId: String,
    text: String,
    mode: String,
    images: List<DshPromptImage>,
    fileReceiptIds: List<String>,
    requestId: String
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

internal suspend fun DshRpcClient.cancelSessionImpl(sessionId: String) {
    call("session/cancel", requestArgs { put("sessionId", JsonPrimitive(sessionId)) }, replaySafe = false)
}

internal suspend fun DshRpcClient.updateQueueImpl(
    sessionId: String,
    itemId: String,
    editText: String?,
    remove: Boolean,
    steer: Boolean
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

internal suspend fun DshRpcClient.uploadFileImpl(
    sessionId: String,
    bytes: ByteArray,
    name: String?
): String {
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

internal suspend fun DshRpcClient.readAttachmentImpl(sessionId: String, ref: DshHistoryImage): ByteArray? {
    if (!ref.admissible()) return null
    suspend fun fetch(fullRef: Boolean): JsonElement = call(
        "session/attachment",
        requestArgs {
            put("sessionId", JsonPrimitive(sessionId))
            if (fullRef) put("attachment", ref.attachment())
            else put("attachmentId", JsonPrimitive(ref.attachmentId))
        }
    )
    val res = try {
        fetch(fullRef = ref.complete)
    } catch (e: DshRemoteException) {
        // Older hosts used a bare ID. Never retry a denial or integrity error.
        if (e.code != "gateway/arguments-invalid" && e.code != "gateway/input-invalid") throw e
        fetch(fullRef = !ref.complete)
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
    if (b64.length > DshHistoryImage.MAX_BASE64) return null
    if (nested?.str("attachmentId")?.let { it != ref.attachmentId } == true) return null
    val bytes = try { Base64.decode(b64, Base64.DEFAULT) } catch (_: IllegalArgumentException) { return null }
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    return bytes.takeIf { ref.matches(it.size, bounds.outMimeType, bounds.outWidth, bounds.outHeight) }
}

internal suspend fun DshRpcClient.setPermissionPresetImpl(sessionId: String, preset: String): String? {
    val trimmed = preset.trim()
    val commandObj = runCatching {
        executeCommand(sessionId, "/permission $trimmed")
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull() as? JsonObject
    val resultObj = commandObj?.get("result") as? JsonObject
    if (resultObj?.str("kind") == "success") {
        return dshConfirmedPermissionPreset(resultObj)
    }
    setTypedPermissionPreset(sessionId, trimmed)?.let { return it }
    val cmdErr = resultObj?.takeIf { it.str("kind") == "error" }?.str("text")
    if (!cmdErr.isNullOrBlank()) throw IllegalStateException(cmdErr)
    return null
}

/** Typed write returns the effective selection, unlike the human-readable /permission command. */
internal suspend fun DshRpcClient.setTypedPermissionPreset(sessionId: String, preset: String): String? {
    val res = try {
        call(
            "permissionPresets/set",
            requestArgs {
                put("sessionId", JsonPrimitive(sessionId))
                put("preset", JsonPrimitive(preset))
            }
        )
    } catch (e: DshRemoteException) {
        if (e.code == "gateway/arguments-invalid" || e.code == "gateway/input-invalid") {
            call(
                "permissionPresets/set",
                buildJsonObject {
                    put("sessionId", JsonPrimitive(sessionId))
                    put("preset", JsonPrimitive(preset))
                }
            )
        } else {
            throw e
        }
    } as? JsonObject
    return dshConfirmedPermissionPreset(res)
}

internal fun dshConfirmedPermissionPreset(reply: JsonObject?): String? =
    (reply?.get("currentValue") as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

internal suspend fun DshRpcClient.openSessionFollowImpl(
    sessionId: String,
    assistantStream: Boolean,
    activate: Boolean,
    minMessages: Int,
    minTurns: Int,
    maxMessages: Int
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

internal fun DshRpcClient.followSessionStatusImpl(): Flow<DshSessionReadFrame> =
    watchStream("sessionStatus/follow", initialBackoffMs = 500L) { DshExtensionsProtocol.decodeSessionReadFrame(it) }

internal suspend fun DshRpcClient.markSessionReadImpl(sessionId: String, throughTurn: Int) {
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

internal suspend fun DshRpcClient.markSessionUnreadImpl(sessionId: String) {
    call(
        "sessionStatus/mark",
        buildJsonObject {
            put("sessionId", JsonPrimitive(sessionId))
            put("action", buildJsonObject { put("type", JsonPrimitive("unread")) })
        }
    )
}

// ── Models & Optional API-Key Credentials ───────────────────────────────────

internal suspend fun DshRpcClient.listModelsImpl(): DshModelCatalog {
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

internal suspend fun DshRpcClient.selectModelImpl(
    sessionId: String,
    provider: String,
    model: String,
    reasoningEffort: String?
): DshModelSelection {
    val selected = requestDshModelSelection(sessionId, provider, model, reasoningEffort)?.get("selected") as? JsonObject
    return DshModelSelection(
        provider = selected?.str("provider") ?: provider,
        model = selected?.str("model") ?: model,
        reasoningEffort = selected?.str("reasoningEffort") ?: reasoningEffort
    )
}

internal suspend fun DshRpcClient.selectConfirmedModel(
    sessionId: String,
    provider: String,
    model: String,
    reasoningEffort: String? = null,
): DshModelSelection = decodeDshSelectedModel(requestDshModelSelection(sessionId, provider, model, reasoningEffort))

private suspend fun DshRpcClient.requestDshModelSelection(
    sessionId: String,
    provider: String,
    model: String,
    reasoningEffort: String?
): JsonObject? = call(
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

internal suspend fun DshRpcClient.setProviderKeyImpl(apiKey: String, ref: String) {
    require(apiKey.isNotBlank()) { "API key must not be blank" }
    call(
        "credentials/set",
        buildJsonObject {
            put("ref", JsonPrimitive(ref))
            put("value", JsonPrimitive(apiKey.trim()))
        }
    )
}

internal suspend fun DshRpcClient.describeCredentialsImpl(refs: List<String>): Map<String, DshCredentialInfo> {
    if (refs.isEmpty()) return emptyMap()
    val res = call(
        "credentials/describe",
        buildJsonObject {
            put("refs", buildJsonArray { refs.forEach { add(JsonPrimitive(it)) } })
        }
    )
    return DshExtensionsProtocol.decodeCredentialMap(res)
}

internal suspend fun DshRpcClient.listProvidersImpl(): List<DshProviderInfo> =
    DshExtensionsProtocol.decodeProviderList(call("llm/listProviders"))

internal suspend fun DshRpcClient.listConfigurableProvidersImpl(): List<DshConfigurableProvider> =
    DshExtensionsProtocol.decodeConfigurableProviders(call("llm/listConfigurableProviders"))

internal suspend fun DshRpcClient.discoverModelsImpl(
    settingsNs: String,
    provider: String?,
    baseURL: String?,
    api: String?,
    apiKey: String?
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

internal suspend fun DshRpcClient.clearProviderKeyImpl(ref: String) {
    call("credentials/unset", buildJsonObject { put("ref", JsonPrimitive(ref)) })
}

// ── Approvals & User Questions ──────────────────────────────────────────────

internal suspend fun DshRpcClient.respondApprovalImpl(eventId: String, decision: String) {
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

internal suspend fun DshRpcClient.answerUserQuestionWaterfallImpl(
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

internal suspend fun DshRpcClient.rejectUserQuestionWaterfallImpl(
    eventId: String,
    message: String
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

internal suspend fun DshRpcClient.answerContinuedUserQuestionImpl(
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

internal suspend fun DshRpcClient.respondHostEventImpl(eventId: String, outcome: JsonObject) {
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
