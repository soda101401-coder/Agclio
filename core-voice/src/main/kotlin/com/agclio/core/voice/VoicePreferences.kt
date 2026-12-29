package com.agclio.core.voice

import android.content.Context
import android.content.SharedPreferences
import com.agclio.data.local.AppVoiceModels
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
        AppVoiceModels.initialize(context.applicationContext)
        VoiceDeviceObservation.start(context.applicationContext)
        val raw = sp.getString(KEY_SETTINGS_JSON, null)
        if (!raw.isNullOrBlank()) {
            val previous = runCatching {
                json.decodeFromString(VoiceSettings.serializer(), raw)
            }.getOrDefault(VoiceSettings())
            val migrated = migrateLegacyLocalVoice(previous)
            _settings.value = migrated
            if (migrated != previous) sp.edit().putString(KEY_SETTINGS_JSON,
                json.encodeToString(VoiceSettings.serializer(), migrated)).apply()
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

    internal fun getRealtimeCallApiKey(context: Context, engine: VoiceModeEngine): String =
        engine.realtimeCredentialSlot?.let { getApiKey(context, it) }.orEmpty()

    fun setApiKey(context: Context, slot: VoiceCredentialSlot, value: String) {
        VoiceCredentialStore.set(context, slot, value)
    }

    fun hasApiKey(context: Context, slot: VoiceCredentialSlot): Boolean =
        VoiceCredentialStore.has(context, slot)

    private fun migrateLegacyLocalVoice(previous: VoiceSettings): VoiceSettings {
        fun legacy(url: String, model: String, expected: String) =
            url.trimEnd('/') == AppVoiceModels.LEGACY_ENDPOINT && model == expected
        val stt = previous.dictationProvider == SttProviderKind.OPENAI_COMPATIBLE &&
            legacy(previous.dictationBaseUrl, previous.dictationModel, AppVoiceModels.MODEL_ID)
        val callStt = previous.voiceModeSttProvider == SttProviderKind.OPENAI_COMPATIBLE &&
            legacy(previous.voiceModeSttBaseUrl, previous.voiceModeSttModel, AppVoiceModels.MODEL_ID)
        val speech = previous.ttsProvider == TtsProviderKind.OPENAI_COMPATIBLE &&
            legacy(previous.ttsBaseUrl, previous.ttsModel, AppVoiceModels.TTS_MODEL_ID)
        val priorSid = mapOf("zf_xiaobei" to 45, "zf_xiaoni" to 46, "zf_xiaoxiao" to 50,
            "zf_xiaoyi" to 51, "zm_yunjian" to 90, "zm_yunxi" to 91,
            "zm_yunxia" to 92, "zm_yunyang" to 95)[previous.ttsVoice]
        val localVoice = if (speech) priorSid?.let { AppVoiceModels.KOKORO_VOICES[it] } ?:
            previous.ttsVoice.takeIf { it in AppVoiceModels.KOKORO_VOICES } ?: AppVoiceModels.DEFAULT_TTS_VOICE
            else previous.localTtsVoice
        return previous.copy(
            dictationProvider = if (stt) SttProviderKind.APP_LOCAL else previous.dictationProvider,
            voiceModeSttProvider = if (callStt) SttProviderKind.APP_LOCAL else previous.voiceModeSttProvider,
            ttsProvider = if (speech) TtsProviderKind.APP_LOCAL else previous.ttsProvider,
            localTtsVoice = localVoice
        )
    }

    private fun sanitize(input: VoiceSettings): VoiceSettings = input.copy(
        dictationBaseUrl = input.dictationBaseUrl.trim(),
        ttsBaseUrl = input.ttsBaseUrl.trim(),
        voiceModeSttBaseUrl = input.voiceModeSttBaseUrl.trim(),
        realtimeBaseUrl = input.realtimeBaseUrl.trim(),
        ttsSpeed = input.ttsSpeed.coerceIn(0.25f, 4.0f)
    )
}
