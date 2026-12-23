package ai.antigem.data.session

import ai.antigem.data.local.RustAcpRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Serializes native ACP restore for the selected Rust-owned route. */
internal class RustAcpSessionRestore(
    private val client: AgclioSessionClient,
    private val acpLaunch: (suspend (String, String, String?, String?) -> RustAcpRuntime.Bound?)?,
) {
    private val acpResumeLock = Mutex()

    suspend fun resume(
        key: SessionKey,
        headers: Map<String, String>,
        generation: () -> String?,
        isCurrent: () -> Boolean,
    ): Result<SessionSnapshot> = acpResumeLock.withLock {
        val notCurrent = SessionCommandFailure("The selected ACP session changed", "notDispatched")
        if (!isCurrent()) return@withLock Result.failure(notCurrent)
        val ensure = buildJsonObject { put("ensureConnected", true) }
        val probe = client.resumeSession(key, ensure, headers)
        val failure = probe.exceptionOrNull()
        if (failure is CancellationException) throw failure
        if ((failure as? SessionCommandFailure)?.outcome != "notConnected") return@withLock probe
        val target = client.snapshot(key, extraHeaders = headers)
            .getOrElse {
                if (it is CancellationException) throw it
                return@withLock Result.failure(it)
            }
        if (target.key != key || !isCurrent()) return@withLock Result.failure(notCurrent)
        val meta = target.nativeExt as? JsonObject ?: return@withLock probe
        fun read(key: String) = (meta[key] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
        val providerId = read("acpProvider") ?: return@withLock probe
        val runtimeId = read("runtimeId") ?: return@withLock probe
        val cwd = read("cwd") ?: return@withLock probe
        val bound = try {
            acpLaunch?.invoke(key.profile, providerId, cwd, runtimeId)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            return@withLock Result.failure(failure)
        } ?: return@withLock probe
        var keep = false
        try {
            if (!isCurrent() || generation() != bound.hostGeneration) {
                return@withLock Result.failure(notCurrent)
            }
            val request = JsonObject(ensure + ("executionId" to JsonPrimitive(bound.executionId)))
            client.resumeSession(key, request, headers).onSuccess { result ->
                keep = result.key == key &&
                    ((result.nativeExt as? JsonObject)?.get("executionId") as? JsonPrimitive)?.contentOrNull == bound.executionId
            }.onFailure { if (it is CancellationException) throw it }
        } finally {
            if (!keep) withContext(NonCancellable) { runCatching { bound.release() } }
        }
    }
}
