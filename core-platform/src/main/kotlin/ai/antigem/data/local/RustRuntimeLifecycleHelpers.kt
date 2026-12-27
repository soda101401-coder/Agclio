package ai.antigem.data.local

import android.content.Context
import android.util.Log
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal suspend fun <B : Any, I : RuntimeBindingSlot<B>> RuntimeBindingInventory<B, I, RustLocalBridge.Session>.stopRustRuntimeInstance(
    runtimeId: String,
    stopPath: String,
    idField: String,
    timeoutSeconds: Long = 65L,
) = withContext(Dispatchers.IO) {
    stopOne(runtimeId, { true }, LocalServerManager::localHostForCleanup) { host ->
        host.call(stopPath, JSONObject().put(idField, runtimeId), timeoutSeconds = timeoutSeconds)
    }
}

internal suspend fun <B : Any, I : RuntimeBindingSlot<B>> RuntimeBindingInventory<B, I, RustLocalBridge.Session>.cleanupRustRuntimeOnChange(
    previousRuntime: RuntimeEnvironmentIdentity?,
    stopAllPath: String,
    stopOnePath: String,
    idField: String,
    logTag: String,
    failureMessage: String,
    timeoutSeconds: Long = 65L,
) = withContext(Dispatchers.IO) {
    runCatching {
        if (previousRuntime == null) {
            stopAll({ AuthPreferences.currentRemoteMode }, LocalServerManager::localHostForCleanup) { host ->
                host.call(stopAllPath, JSONObject(), timeoutSeconds = timeoutSeconds)
            }
        } else {
            val id = previousRuntime.id
            stopOne(id, { AuthPreferences.currentRemoteMode }, LocalServerManager::localHostForCleanup) { host ->
                host.call(stopOnePath, JSONObject().put(idField, id), timeoutSeconds = timeoutSeconds)
            }
        }
    }.onFailure {
        Log.w(logTag, failureMessage, it)
    }
}

internal fun materializeAssetAtomically(
    context: Context,
    assetPath: String,
    target: File,
    tempPrefix: String,
) {
    val parent = checkNotNull(target.parentFile) { "Missing parent directory for ${target.path}" }
    val source = context.assets.open(assetPath).use { it.readBytes() }
    if (!target.isFile || !target.readBytes().contentEquals(source)) {
        val temp = Files.createTempFile(parent.toPath(), tempPrefix, ".tmp")
        try {
            Files.write(temp, source)
            Files.move(
                temp,
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }
}
