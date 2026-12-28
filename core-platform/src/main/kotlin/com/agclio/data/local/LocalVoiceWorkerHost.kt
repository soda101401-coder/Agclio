package com.agclio.data.local

import android.content.Context
import com.agclio.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Typed calls through the existing Android-owned, authenticated Bridge. */
internal enum class VoiceWorkerCommand(val hostName: String, val path: String, val timeoutSeconds: Long) {
    PREPARE("voiceWorkerPrepare", "/api/v2/voice/worker/prepare", 90),
    SEND("voiceWorkerSend", "/api/v2/voice/worker/send", 60),
    SOURCE("voiceWorkerSource", "/api/v2/voice/worker/source", 15),
}

class LocalVoiceWorkerHost private constructor(
    private val context: Context,
    private val host: RustLocalBridge.Session,
    val profile: String,
    private val environment: RuntimeEnvironmentIdentity,
    val cwd: String,
) {
    val runtimeId: String get() = environment.id

    data class Source(val provider: String, val conversationId: String, val runtimeId: String?, val turnId: String? = null) {
        internal fun json(): JSONObject = JSONObject().put("provider", provider).put("conversationId", conversationId)
            .apply { runtimeId?.let { put("runtimeId", it) }; turnId?.let { put("turnId", it) } }
    }

    enum class Purpose(val wire: String) { VOICE_TALK("voiceTalk"), OPERATION("operation") }

    data class Worker(val id: String, val focus: RuntimeBridgeHooks.PhoneFocusScope, val model: String, val effort: String, val effortConfirmed: Boolean, val phone: Boolean)

    data class Receipt(
        val conversationId: String?,
        val phase: String,
        val terminal: Boolean,
        val text: String,
        val revision: Long?,
        val error: String?,
        val activeTool: String? = null,
    )

    fun isCurrent(): Boolean = LocalServerManager.isCurrentRustHost(host) &&
        !AuthPreferences.isRemoteEndpoint() && AgentPersistentStorage.configuredProfile(context) == profile &&
        RuntimeEnvironments.current(context).identity == environment

    fun canReuse(worker: Worker): Boolean =
        isCurrent() && worker.focus.profile == profile && worker.focus.runtime == runtimeId &&
            RustCodexRuntime.existingBinding(context, runtimeId)?.generation?.toString()?.let { it == worker.focus.generation } != false

    private fun params(source: Source?) = JSONObject().put("profile", profile).put("runtimeId", runtimeId)
        .apply { source?.let { put("source", it.json()) } }

    suspend fun prepare(purpose: Purpose, model: String, effort: String, source: Source?, workerId: String?, phone: Boolean): Worker {
        check(isCurrent()) { "Voice worker host changed" }
        val body = params(source).put("purpose", purpose.wire).put("model", model).put("effort", effort).put("cwd", cwd).put("phone", phone)
            .apply { workerId?.let { put("workerId", it) } }
        val reply = host.voiceWorker(profile, VoiceWorkerCommand.PREPARE, body)
        check(isCurrent()) { "Voice worker host changed" }
        val key = reply.getJSONObject("snapshot").getJSONObject("key")
        val id = reply.getString("workerId")
        val generation = reply.optString("generation")
        check(reply.getString("provider") == "codex" && reply.getString("runtimeId") == runtimeId &&
            key.getString("profile") == profile && key.getString("provider") == "codex" &&
            key.getString("conversationId") == id && id.isNotBlank() && generation.isNotBlank() && reply.has("phone") && reply.getBoolean("phone") == phone) { "Unconfirmed voice worker owner" }
        return Worker(id, RuntimeBridgeHooks.PhoneFocusScope(profile, "codex", id, runtimeId, generation),
            reply.getString("model"), reply.getString("effort"), reply.optBoolean("effortConfirmed"), reply.getBoolean("phone"))
    }

    suspend fun send(worker: Worker, transactionId: String, input: String, source: Source?, directive: String? = null) {
        check(isCurrent()) { "Voice worker host changed" }
        host.voiceWorker(profile, VoiceWorkerCommand.SEND, params(source)
            .put("workerId", worker.id).put("clientTxnId", transactionId).put("input", input).put("directive", directive))
        // The native turn receipt, not this command ACK, decides completion.
    }

    suspend fun read(transactionId: String, revision: Long?): Receipt = runInterruptible(Dispatchers.IO) {
        check(isCurrent()) { "Voice worker host changed" }
        val path = "/api/v2/voice/turn?profile=$profile&transactionId=$transactionId" +
            (revision?.let { "&afterRevision=$it" } ?: "")
        val reply = host.call(path, timeoutSeconds = 15, headers = profileHeaders())
        check(isCurrent()) { "Voice worker host changed" }
        Receipt(reply.optString("conversationId").takeUnless { it.isBlank() || it == "null" },
            reply.getString("phase"), reply.optBoolean("terminal"), reply.optString("text"),
            if (reply.has("revision") && !reply.isNull("revision")) reply.getLong("revision") else null,
            reply.optString("error").takeUnless { it.isBlank() || it == "null" },
            reply.optString("activeTool").takeUnless { it.isBlank() || it == "null" })
    }

    suspend fun finish(transactionId: String, cancel: Boolean) = runInterruptible(Dispatchers.IO) {
        // Cancellation belongs to this original host/profile, even if UI focus has moved.
        if (host.isAlive) host.call("/api/v2/voice/turn/" + if (cancel) "cancel" else "release",
            JSONObject().put("profile", profile).put("transactionId", transactionId), 20, profileHeaders())
        Unit
    }

    private fun profileHeaders() = mapOf("X-Agclio-Persistence-Environment" to profile)

    companion object {
        suspend fun open(context: Context, sourceCwd: String?, sourceRuntime: String?, expectedProfile: String, expectedRuntime: String): LocalVoiceWorkerHost =
            withContext(Dispatchers.IO) {
                val app = context.applicationContext
                check(!AuthPreferences.isRemoteEndpoint()) { "Voice worker needs the local runtime" }
                val profile = AgentPersistentStorage.configuredProfile(app)
                val runtime = RuntimeEnvironments.current(app)
                check(profile == expectedProfile && runtime.id == expectedRuntime) { "Voice worker host changed" }
                val host = LocalServerManager.activeRustHost() ?: LocalServerManager.ensureRustHost(app)
                val cwd = sourceCwd?.takeIf { sourceRuntime == runtime.id && it.isNotBlank() } ?: runtime.projectsPath
                LocalVoiceWorkerHost(app, host, profile, runtime.identity, cwd).also {
                    check(it.isCurrent()) { "Voice worker host changed" }
                }
            }
    }
}
