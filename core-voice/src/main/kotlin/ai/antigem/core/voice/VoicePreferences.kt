package ai.antigem.core.voice

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persistent user preferences and encrypted credential accessors for voice dictation,
 * message read-aloud, and full-duplex Voice Mode.
 */
object VoicePreferences {
    private const val PREFS_NAME = "voice_preferences_v1"
    private const val KEY_SETTINGS_JSON = "settings_json"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        coerceInputValues = true
    }

    @Volatile
    private var prefs: SharedPreferences? = null
    @Volatile private var applicationContext: Context? = null
    internal fun requireVoiceContext(): Context = checkNotNull(applicationContext) { "Voice host has not been initialized" }

    private val _settings = MutableStateFlow(VoiceSettings())
    val settings: StateFlow<VoiceSettings> = _settings.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        applicationContext = context.applicationContext
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        VoiceDeviceObservation.start(context.applicationContext)
        val raw = sp.getString(KEY_SETTINGS_JSON, null)
        if (!raw.isNullOrBlank()) {
            _settings.value = runCatching {
                json.decodeFromString(VoiceSettings.serializer(), raw)
            }.getOrDefault(VoiceSettings())
        }
    }

    @Synchronized
    fun update(context: Context, transform: (VoiceSettings) -> VoiceSettings) {
        init(context)
        val updated = sanitize(transform(_settings.value))
        _settings.value = updated
        val encoded = json.encodeToString(VoiceSettings.serializer(), updated)
        prefs?.edit()?.putString(KEY_SETTINGS_JSON, encoded)?.apply()
    }

    fun getApiKey(context: Context, slot: VoiceCredentialSlot): String =
        VoiceCredentialStore.get(context, slot)

    fun setApiKey(context: Context, slot: VoiceCredentialSlot, value: String) {
        VoiceCredentialStore.set(context, slot, value)
    }

    fun hasApiKey(context: Context, slot: VoiceCredentialSlot): Boolean =
        VoiceCredentialStore.has(context, slot)

    private fun sanitize(input: VoiceSettings): VoiceSettings = input.copy(
        dictationBaseUrl = input.dictationBaseUrl.trim(),
        ttsBaseUrl = input.ttsBaseUrl.trim(),
        voiceModeSttBaseUrl = input.voiceModeSttBaseUrl.trim(),
        realtimeBaseUrl = input.realtimeBaseUrl.trim(),
        ttsSpeed = input.ttsSpeed.coerceIn(0.25f, 4.0f)
    )
}
