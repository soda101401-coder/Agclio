package com.agclio.data.agent.team

import com.agclio.data.session.AgclioSessionClient
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionAttachment
import com.agclio.data.session.TeamDispatchClient
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.acpModeChange
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** An ACP child is a Rust-owned session on exactly one acquired native execution. */
internal class AcpTeamNativeWire(
    private val client: AgclioSessionClient,
    private val dispatch: TeamDispatchClient,
    private val profile: String,
    private val providerId: String,
    private val runtimeId: String,
    private val cwd: String,
    executionId: String,
    private val isCurrent: () -> Boolean,
) {
    private val headers = mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to executionId)

    private fun requireCurrent(key: SessionKey? = null) {
        check(isCurrent()) { "ACP team owner has changed" }
        check(key == null || (key.profile == profile && key.provider == ProviderId.ACP)) {
            "ACP team session belongs to a different owner"
        }
    }

    suspend fun create(scopedTeamMcpServer: JsonObject?): SessionSnapshot {
        requireCurrent()
        val created = client.createSession(profile, ProviderId.ACP, buildJsonObject {
            put("providerId", providerId)
            put("runtimeId", runtimeId)
            put("cwd", cwd)
            put("executionId", headers.getValue(AgclioSessionClient.INSTANCE_ID_HEADER))
            scopedTeamMcpServer?.let { put("scopedTeamMcpServer", it) }
        }, extraHeaders = headers).getOrThrow()
        requireSnapshot(created, created.key)
        return created
    }

    suspend fun attachScopedTeam(key:SessionKey,endpoint:com.agclio.data.local.RustPublicServices.TeamMcpEndpoint){
        requireCurrent(key)
        val actor=endpoint.headers.entries.firstOrNull{it.key.equals("X-Agclio-Team-Session",true)}?.value?:error("Missing Team actor")
        val token=endpoint.headers.entries.firstOrNull{it.key.equals("X-Agclio-Team-Token",true)}?.value?:error("Missing Team actor token")
        val reply=client.nativeAction(key,"team_scope_attach",buildJsonObject{put("actor",actor);put("actorToken",token)},headers, runtimeId=runtimeId,prepareHostTransport=false).getOrThrow()
        check((reply as? JsonObject)?.get("attached")?.let{(it as? JsonPrimitive)?.booleanOrNull}==true){"Native ACP Team actor was not admitted"}
    }
    suspend fun releaseScopedTeam(key:SessionKey){
        client.nativeAction(key,"team_scope_release",extraHeaders=headers,runtimeId=runtimeId,prepareHostTransport=false).getOrThrow()
    }

    suspend fun selectModel(initial: SessionSnapshot, modelId: String) {
        if (modelId.isBlank() || initial.selectedModel() == modelId) return
        requireSnapshot(initial, initial.key)
        val option = initial.configOptions.firstOrNull { it.category == "model" }
        val nativeModels = (initial.nativeExt as? JsonObject)?.get("models") as? JsonObject
        val advertised = if (option != null) {
            option.choices.any { value ->
                when (value) {
                    is JsonPrimitive -> value.contentOrNull == modelId
                    is JsonObject -> value.scalar("value") == modelId || value.scalar("id") == modelId
                    else -> false
                }
            }
        } else {
            (nativeModels?.get("availableModels") as? JsonArray).orEmpty()
                .any { (it as? JsonObject)?.scalar("modelId") == modelId }
        }
        check(advertised) { "The selected model is not advertised by this ACP session" }
        client.setConfig(initial.key, buildJsonObject {
            if (option != null) {
                put("configId", option.id)
                put("value", modelId)
            } else put("modelId", modelId)
        }, headers).getOrThrow()
        check(snapshot(initial.key).selectedModel() == modelId) { "ACP did not confirm the selected model" }
    }

    /** The two adapters publish distinct native mode IDs. Do not guess a mode
     * for third-party ACP providers, or synthesize an approval response. */
    suspend fun selectDotWorkPermissions(key: SessionKey) {
        val mode = when (providerId) {
            "codex" -> "agent-full-access"
            "claude" -> "bypassPermissions"
            else -> return
        }
        val patch = snapshot(key).acpModeChange(mode) ?: return
        val reply = client.setConfig(key, patch, headers, mayDispatch = isCurrent).getOrThrow()
        check((reply as? JsonObject)?.get("deferred") != JsonPrimitive(true)) {
            "ACP did not apply the native work mode"
        }
        requireCurrent(key)
    }

    private fun SessionSnapshot.selectedModel(): String? =
        (configOptions.firstOrNull { it.category == "model" }?.value as? JsonPrimitive)?.contentOrNull
            ?: ((nativeExt as? JsonObject)?.get("models") as? JsonObject)?.scalar("currentModelId")

    suspend fun snapshot(key: SessionKey): SessionSnapshot {
        requireCurrent(key)
        return client.snapshot(key, headers).getOrThrow().also { requireSnapshot(it, key) }
    }

    suspend fun open(key: SessionKey) = client.openStream(
        key.also(::requireCurrent),
        extraHeaders = headers,
    )

    fun belongsTo(snapshot: SessionSnapshot, key: SessionKey): Boolean =
        isCurrent() && snapshot.key == key && key.profile == profile && key.provider == ProviderId.ACP &&
            (snapshot.nativeExt as? JsonObject)?.matchesExecution() == true

    suspend fun send(key: SessionKey, prompt: String, attachments: List<SessionAttachment>, steer: Boolean,
        resourceKeys: List<String> = emptyList(), userPriority: Boolean = false, expectedTurnId: String? = null) =
        dispatch.dispatchSend(
            key = key.also(::requireCurrent),
            executionId = headers.getValue(AgclioSessionClient.INSTANCE_ID_HEADER),
            input = JsonPrimitive(prompt),
            attachments = attachments,
            params = buildJsonObject {
                if (steer) {
                    put("steer", true)
                    expectedTurnId?.takeIf(String::isNotBlank)?.let { put("expectedTurnId", it) }
                }
                if (userPriority) {
                    put("dotUserPriority", true)
                    put("clientTxnId", java.util.UUID.randomUUID().toString())
                }
                if (resourceKeys.isNotEmpty()) put("hostResourceKeys", JsonArray(resourceKeys.map(::JsonPrimitive)))
            },
        ).getOrThrow().also { requireCurrent(key) }

    suspend fun cancel(key: SessionKey): Boolean {
        requireCurrent(key)
        val receipt = dispatch.dispatchCancel(key, headers.getValue(AgclioSessionClient.INSTANCE_ID_HEADER)).getOrThrow()
        requireCurrent(key)
        return ((receipt as? JsonObject)?.get("cancelRequested") as? JsonPrimitive)?.booleanOrNull == true
    }

    private fun requireSnapshot(snapshot: SessionSnapshot, key: SessionKey) {
        requireCurrent(key)
        check(key.conversationId.isNotBlank() && belongsTo(snapshot, key)) {
            "ACP team session returned an unexpected native owner"
        }
    }

    private fun JsonObject.matchesExecution() =
        scalar("acpProvider") == providerId && scalar("runtimeId") == runtimeId && scalar("cwd") == cwd &&
            scalar("executionId") == headers[AgclioSessionClient.INSTANCE_ID_HEADER]

    private fun JsonObject.scalar(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull
}
