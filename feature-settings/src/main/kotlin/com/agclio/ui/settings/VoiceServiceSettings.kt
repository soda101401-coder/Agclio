package com.agclio.ui.settings

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.core.voice.*
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.*
import kotlinx.coroutines.launch

@Composable
internal fun VoiceInputServiceCard(settings: VoiceSettings, cardBg: Color, agyStatus: NativeVoiceStatus?) {
    val context = LocalContext.current
    val choices = buildList {
        add(SttProviderKind.AUTO to R.string.voice_ext_mode_auto)
        add(SttProviderKind.OPENAI_COMPATIBLE to R.string.voice_ext_mode_cloud)
        if (agyStatus != null) add(SttProviderKind.AGY_NATIVE to R.string.voice_ext_mode_agy)
        add(SttProviderKind.SYSTEM_OFFLINE to R.string.voice_ext_mode_local)
        add(SttProviderKind.APP_LOCAL to R.string.voice_ext_mode_app)
    }
    val unavailable = choices.none { it.first == settings.dictationProvider }
    DsGroupedCard(containerColor = cardBg) {
        Column {
            if (unavailable) DsSettingsRow(
                title = stringResource(R.string.voice_ext_stt_mode_label),
                trailingText = stringResource(R.string.voice_service_unavailable),
            )
            DsAnchoredChoiceRow(
                title = stringResource(if (unavailable) R.string.voice_service_choose else R.string.voice_ext_stt_mode_label),
                options = choices.map { DsSegmentOption(it.first, stringResource(it.second)) },
                selected = settings.dictationProvider,
                onSelect = { chosen -> VoicePreferences.update(context) {
                    it.copy(dictationProvider = chosen, voiceModeSttProvider = chosen)
                } },
            )
            if (settings.dictationProvider == SttProviderKind.AGY_NATIVE && agyStatus != null) {
                DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                DsSettingsRow(
                    title = stringResource(R.string.voice_service_account),
                    trailingText = stringResource((agyStatus.recognitionAccount ?: agyStatus.account).labelRes),
                )
            }
            if (settings.dictationProvider == SttProviderKind.OPENAI_COMPATIBLE) {
                DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                VoiceInputPresets(settings)
                VoiceCloudServiceRows(settings, input = true)
            }
        }
    }
}

@Composable
private fun VoiceInputPresets(settings: VoiceSettings) {
    val context = LocalContext.current
    val presets = listOf(
        Triple(R.string.voice_ext_preset_siliconflow, "https://api.siliconflow.cn/v1", "FunAudioLLM/SenseVoiceSmall"),
        Triple(R.string.voice_ext_preset_groq, "https://api.groq.com/openai/v1", "whisper-large-v3-turbo"),
        Triple(R.string.voice_ext_preset_openai, "https://api.openai.com/v1", "gpt-4o-mini-transcribe"),
    )
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(AgclioDesign.spacing.lg),
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
    ) {
        presets.forEach { (label, url, model) ->
            DsPresetChip(
                label = stringResource(label),
                selected = settings.dictationBaseUrl.trimEnd('/') == url,
                onClick = {
                    // Changing the service does not read, clear or rebind any saved key.
                    VoicePreferences.update(context) {
                        it.copy(dictationProvider = SttProviderKind.OPENAI_COMPATIBLE,
                            voiceModeSttProvider = SttProviderKind.OPENAI_COMPATIBLE,
                            dictationBaseUrl = url, voiceModeSttBaseUrl = url,
                            dictationModel = model, voiceModeSttModel = model)
                    }
                },
            )
        }
    }
}

@Composable
internal fun VoiceReadingServiceCard(settings: VoiceSettings, cardBg: Color, previewReader: VoiceReadAloudController) {
    val context = LocalContext.current
    val reuseFailure = stringResource(R.string.voice_realtime_key_save_failed)
    var keyRevision by remember { mutableIntStateOf(0) }
    DsGroupedCard(containerColor = cardBg) {
        Column {
            DsAnchoredChoiceRow(
                title = stringResource(R.string.voice_ext_tts_mode_label),
                options = listOf(
                    TtsProviderKind.AUTO to R.string.voice_ext_mode_auto,
                    TtsProviderKind.OPENAI_COMPATIBLE to R.string.voice_ext_mode_cloud,
                    TtsProviderKind.SYSTEM_OFFLINE to R.string.voice_ext_tts_mode_system,
                    TtsProviderKind.APP_LOCAL to R.string.voice_ext_mode_app,
                ).map { DsSegmentOption(it.first, stringResource(it.second)) },
                selected = settings.ttsProvider,
                onSelect = { chosen -> VoicePreferences.update(context) { it.copy(ttsProvider = chosen) } },
            )
            if (settings.ttsProvider == TtsProviderKind.OPENAI_COMPATIBLE) {
                DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                DsSettingsRow(
                    title = stringResource(R.string.voice_ext_tts_reuse_stt),
                    onClick = {
                        val reused = runCatching { VoicePreferences.reuseInputServiceForReading(context, settings.dictationBaseUrl) }
                            .getOrDefault(false)
                        if (reused) keyRevision++ else AppToastHelper.showToast(reuseFailure, ChatToastType.ERROR)
                    },
                )
                VoiceCloudServiceRows(settings, input = false, keyRevision = keyRevision)
            }
            if (settings.ttsProvider == TtsProviderKind.SYSTEM_OFFLINE ||
                settings.ttsProvider == TtsProviderKind.OPENAI_COMPATIBLE) {
                DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                VoiceReadingPreview(previewReader)
            }
        }
    }
}

private enum class ServiceField { URL, MODEL, VOICE, KEY }

@Composable
private fun VoiceCloudServiceRows(settings: VoiceSettings, input: Boolean, keyRevision: Int = 0) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val slot = if (input) VoiceCredentialSlot.DICTATION_STT else VoiceCredentialSlot.VOICE_MODE_TTS
    val endpoint = settings.endpointFor(slot)
    val model = if (input) settings.dictationModel else settings.ttsModel
    var configured by remember(slot, endpoint, keyRevision) {
        mutableStateOf(VoicePreferences.getApiKeyForEndpoint(context, slot, endpoint)?.isNotBlank() == true)
    }
    var editing by remember(slot, endpoint) { mutableStateOf<ServiceField?>(null) }
    var testing by remember(slot, endpoint) { mutableStateOf(false) }
    val failure = stringResource(R.string.voice_realtime_key_save_failed)
    val changed = stringResource(R.string.voice_service_changed)
    val unconfigured = stringResource(R.string.memory_manage_not_configured)
    val fields = buildList {
        add(Triple(ServiceField.URL, R.string.voice_ext_stt_base_url, shortEndpointHost(endpoint)))
        add(Triple(ServiceField.MODEL, if (input) R.string.voice_ext_stt_model else R.string.voice_ext_tts_model, model))
        if (!input) add(Triple(ServiceField.VOICE, R.string.voice_ext_tts_voice, settings.ttsVoice))
        add(Triple(ServiceField.KEY, R.string.voice_ext_stt_api_key, if (configured) "••••••••" else ""))
    }
    for ((field, title, text) in fields) {
        DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
        DsSettingsRow(
            title = stringResource(title),
            trailingText = text.ifBlank { unconfigured },
            showChevron = true,
            onClick = { editing = field },
        )
    }
    fun saveKey(value: String) {
        val saved = runCatching {
            if (input) VoicePreferences.setSharedInputApiKey(context, endpoint, value)
            else VoicePreferences.setApiKeyForEndpoint(context, slot, endpoint, value)
        }.getOrDefault(false)
        configured = VoicePreferences.getApiKeyForEndpoint(context, slot, endpoint)?.isNotBlank() == true
        if (saved) editing = null else AppToastHelper.showToast(failure, ChatToastType.ERROR)
    }
    editing?.let { field ->
        val required = stringResource(R.string.voice_realtime_key_required)
        val title = fields.first { it.first == field }.second
        DsInputDialog(
            title = stringResource(title),
            initialValue = when (field) {
                ServiceField.URL -> endpoint
                ServiceField.MODEL -> model
                ServiceField.VOICE -> settings.ttsVoice
                ServiceField.KEY -> ""
            },
            confirmLabel = stringResource(android.R.string.ok),
            dismissLabel = stringResource(android.R.string.cancel),
            placeholder = if (field == ServiceField.KEY) stringResource(R.string.voice_ext_api_key_placeholder) else "",
            isUrl = field == ServiceField.URL,
            secret = field == ServiceField.KEY,
            validator = { if (field == ServiceField.KEY && it.isBlank()) required else null },
            onDismiss = { editing = null },
            onConfirm = { value ->
                val clean = value.trim()
                if (field == ServiceField.KEY) saveKey(clean)
                else {
                    VoicePreferences.update(context) { current ->
                        if (current.endpointFor(slot) != endpoint) return@update current
                        when (field) {
                            ServiceField.URL -> if (input) current.copy(dictationBaseUrl = clean, voiceModeSttBaseUrl = clean)
                                else current.copy(ttsBaseUrl = clean)
                            ServiceField.MODEL -> if (input) current.copy(dictationModel = clean, voiceModeSttModel = clean)
                                else current.copy(ttsModel = clean)
                            ServiceField.VOICE -> current.copy(ttsVoice = clean)
                            ServiceField.KEY -> current
                        }
                    }
                    editing = null
                }
            },
        )
    }
    val success = stringResource(if (input) R.string.voice_ext_test_stt_ok else R.string.voice_ext_test_tts_ok)
    val testFailed = stringResource(R.string.voice_service_test_failed)
    val testAction = DsAction(
        label = stringResource(if (testing) R.string.voice_ext_testing else if (input) R.string.voice_ext_test_stt else R.string.voice_ext_test_tts),
        enabled = !testing && endpoint.isNotBlank(),
        loading = testing,
        onClick = {
            testing = true
            scope.launch {
                try {
                    val key = VoicePreferences.getApiKeyForEndpoint(context, slot, endpoint)
                    if (key == null) { AppToastHelper.showToast(changed, ChatToastType.ERROR); return@launch }
                    val client = OpenAiAudioClient()
                    val result = if (input) client.testTranscriptionConnection(endpoint, key, model)
                        else client.testSpeechConnection(endpoint, key, model, settings.ttsVoice)
                    result.onSuccess { AppToastHelper.showToast(success, ChatToastType.SUCCESS) }
                        .onFailure { AppToastHelper.showToast(testFailed, ChatToastType.ERROR) }
                } finally { testing = false }
            }
        },
    )
    Column(Modifier.padding(AgclioDesign.spacing.lg)) {
        if (configured) DsJoinedActionPair(
            first = testAction,
            second = DsAction(label = stringResource(R.string.voice_ext_clear_key), onClick = { saveKey("") }),
            modifier = Modifier.fillMaxWidth(),
        ) else DsButton(
            text = testAction.label,
            kind = DsButtonKind.TEXT,
            enabled = testAction.enabled,
            loading = testAction.loading,
            onClick = testAction.onClick,
        )
    }
}

@Composable
private fun VoiceReadingPreview(reader: VoiceReadAloudController) {
    // Actual explicit reading service; automatic routing depends on the current chat owner.
    val state by reader.state.collectAsStateWithLifecycle()
    val sample = stringResource(R.string.voice_read_preview_sample)
    val playing = state.isSpeaking && state.speakingMessageId == "settings-reading-preview"
    DsSettingsRow(
        title = stringResource(R.string.voice_local_tts_preview),
        subtitle = state.error,
        trailing = {
            DsButton(
                text = stringResource(if (playing) R.string.voice_local_tts_preview_stop else R.string.voice_local_tts_preview_play),
                onClick = { if (playing) reader.stop() else reader.speak("settings-reading-preview", sample) },
                kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT,
            )
        },
    )
}

private fun shortEndpointHost(url: String): String {
    val trimmed = url.trim()
    return runCatching { java.net.URI(trimmed).host ?: trimmed }.getOrDefault(trimmed)
}
