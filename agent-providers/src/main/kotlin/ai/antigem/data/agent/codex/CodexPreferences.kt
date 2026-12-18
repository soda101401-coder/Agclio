package ai.antigem.data.agent.codex

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Codex choices the app remembers: the model and reasoning effort for new chats, and the approval mode. */
class CodexPreferences internal constructor(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("codex_prefs", Context.MODE_PRIVATE))

    private val _model = MutableStateFlow(prefs.getString(KEY_MODEL, "").orEmpty())
    /** Model id for new chats; blank = Codex's default model. */
    val model: StateFlow<String> = _model.asStateFlow()

    private val _effort = MutableStateFlow(prefs.getString(KEY_EFFORT, "").orEmpty())
    /** Reasoning effort ("low", "medium", "high", …); blank = the model's default. */
    val effort: StateFlow<String> = _effort.asStateFlow()

    private val _permissionMode = MutableStateFlow(
        prefs.getString(KEY_PERMISSION_MODE, "inherit")
            ?.takeIf { it == "inherit" || it in MODES } ?: "inherit"
    )
    /** Remembered permission mode for new chats ("inherit" or one of [MODES]). */
    val permissionMode: StateFlow<String> = _permissionMode.asStateFlow()

    fun setModel(id: String) {
        prefs.edit().putString(KEY_MODEL, id).apply()
        _model.value = id
    }

    fun setEffort(effort: String) {
        prefs.edit().putString(KEY_EFFORT, effort).apply()
        _effort.value = effort
    }

    fun setPermissionMode(mode: String) {
        val clean = mode.takeIf { it == "inherit" || it in MODES } ?: return
        prefs.edit().putString(KEY_PERMISSION_MODE, clean).apply()
        _permissionMode.value = clean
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
