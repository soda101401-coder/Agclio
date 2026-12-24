package ai.antigem.data.agent.codex

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** Codex choices the app remembers: the model and reasoning effort for new chats, and the approval mode. */
class CodexPreferences internal constructor(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("codex_prefs", Context.MODE_PRIVATE))

    private val _model = MutableStateFlow("")
    val model: StateFlow<String> = _model.asStateFlow()
    private val _effort = MutableStateFlow("")
    val effort: StateFlow<String> = _effort.asStateFlow()
    private val gate = kotlinx.coroutines.sync.Mutex()
    private var observedScope: String? = null

    private fun publish(scope: String, result: kotlinx.serialization.json.JsonElement) {
        val obj = result as? kotlinx.serialization.json.JsonObject ?: error("Invalid Codex defaults response")
        _model.value = (obj["model"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        _effort.value = (obj["effort"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()
        observedScope = scope
    }

    /** Legacy values are read only for one migration; never treated as live settings. */
    internal suspend fun refresh(scope: String, supplied: kotlinx.serialization.json.JsonElement?, localImport: Boolean,
        call: suspend (String, kotlinx.serialization.json.JsonElement) -> Result<kotlinx.serialization.json.JsonElement>, current: () -> Boolean) {
        gate.withLock {
            if (!current()) return@withLock
            if (observedScope != scope) { _model.value = ""; _effort.value = ""; observedScope = scope }
            val oldModel = if (localImport) prefs.getString(KEY_MODEL, null) else null
            val oldEffort = if (localImport) prefs.getString(KEY_EFFORT, null) else null
            val result = if (localImport && (!oldModel.isNullOrBlank() || !oldEffort.isNullOrBlank()))
                call("chat/defaults/importAndroidLegacy", kotlinx.serialization.json.buildJsonObject {
                    oldModel?.takeIf(String::isNotBlank)?.let { put("model", it) }
                    oldEffort?.takeIf(String::isNotBlank)?.let { put("effort", it) }
                }).getOrThrow()
            else supplied?.takeUnless { it == kotlinx.serialization.json.JsonNull }
                ?: call("chat/defaults/read", kotlinx.serialization.json.JsonObject(emptyMap())).getOrThrow()
            if (!current()) return@withLock
            publish(scope, result)
            if (localImport) {
                prefs.edit().remove(KEY_MODEL).remove(KEY_EFFORT).remove(KEY_PERMISSION_MODE).commit()
            }
        }
    }

    internal suspend fun write(scope: String, id: String, value: String,
        call: suspend (String, kotlinx.serialization.json.JsonElement) -> Result<kotlinx.serialization.json.JsonElement>, current: () -> Boolean) {
        gate.withLock {
            if (!current()) return@withLock
            val result = call("chat/defaults/update", kotlinx.serialization.json.buildJsonObject { put(id, value) }).getOrThrow()
            if (current()) publish(scope, result)
        }
    }

    companion object {
        private const val KEY_MODEL = "model"
        private const val KEY_EFFORT = "effort"
        private const val KEY_PERMISSION_MODE = "permission_mode"

        /** Reads the project; asks before any change or command that needs more. */
        const val MODE_READ_ONLY = "read-only"
        /** Edits the project; asks before every command that is not a known safe one. */
        const val MODE_ASK = "ask"
        /** Codex's default: edits and runs commands inside the project; asks before going outside it or online. */
        const val MODE_AUTO = "auto"
        /** No sandbox and no questions. */
        const val MODE_FULL = "full"

        val MODES = listOf(MODE_READ_ONLY, MODE_ASK, MODE_AUTO, MODE_FULL)
        private const val NATIVE_PREFIX = "native:"
        fun nativeMode(profileId: String): String {
            require(profileId.isNotBlank())
            return NATIVE_PREFIX + profileId
        }
        fun nativeProfileId(mode: String): String? = mode.takeIf { it.startsWith(NATIVE_PREFIX) }
            ?.removePrefix(NATIVE_PREFIX)?.takeIf { it.isNotBlank() }
    }
}
