package com.agclio.ui.settings

import com.agclio.ui.designsystem.DsInsetDivider
import com.agclio.core.resources.R
import com.agclio.core.voice.AgyVoiceClient
import com.agclio.core.voice.OpenAiAudioClient
import com.agclio.core.voice.VoiceCredentialSlot
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import com.agclio.core.voice.SttProviderKind
import com.agclio.core.voice.TtsProviderKind
import com.agclio.core.voice.VoiceCallThinkingTier
import com.agclio.core.voice.VoiceModeEngine
import com.agclio.core.voice.selectAgyCallVoice
import com.agclio.core.voice.VoicePreferences
import com.agclio.core.voice.VoiceSettings
import com.agclio.theme.AgclioDesign
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.DsAction
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsOptionRow
import com.agclio.ui.designsystem.DsJoinedActionPair
import com.agclio.ui.designsystem.DsPresetChip
import com.agclio.ui.designsystem.DsGroupedCard
import com.agclio.ui.designsystem.DsInputDialog
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsAnchoredChoiceRow
import com.agclio.ui.designsystem.DsSlider
import com.agclio.ui.designsystem.DsSwitch
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import androidx.compose.foundation.clickable

@Composable
internal fun VoiceSettingsScreen(cardBg: Color) {
    val context = LocalContext.current
    val c = MaterialTheme.colorScheme
    remember(context) { VoicePreferences.init(context) }
    val settings by VoicePreferences.settings.collectAsStateWithLifecycle()

    var micGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        )
    }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        micGranted = granted
        if (!granted) {
            AppToastHelper.showToast(
                context.getString(R.string.voice_permission_required),
                ChatToastType.ERROR
            )
        }
    }

    val agyVoiceSelected = remember(settings.agyVoiceName) {
        AgyVoiceClient.sanitizeVoiceName(settings.agyVoiceName)
    }
    val agyVoiceOptions = remember {
        VoiceSettings.AGY_OFFICIAL_VOICES.map { DsSegmentOption(it, it) }
    }

    SettingsPageBody(verticalSpacing = AgclioDesign.spacing.md) {
        // 0. Master voice features toggle
        DsGroupedCard(containerColor = cardBg) {
            Column(modifier = Modifier.padding(AgclioDesign.spacing.md)) {
                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_master_enable),
                    subtitle = stringResource(R.string.voice_settings_master_enable_desc),
                    checked = settings.voiceEnabled,
                    onCheckedChange = { enabled ->
                        VoicePreferences.update(context) { it.copy(voiceEnabled = enabled) }
                    }
                )
            }
        }

        if (settings.voiceEnabled) {
            // 0.5. External OpenAI-compatible STT & TTS API (works across all 5 agents)
            VoiceExternalApiCard(settings = settings, cardBg = cardBg)

            // 1. Automatic per-model voice routing & AGY voice
            DsSectionHeader(stringResource(R.string.voice_settings_section_auto_routing))
        DsGroupedCard(containerColor = cardBg) {
            Column(modifier = Modifier.padding(AgclioDesign.spacing.md)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.AudioWave,
                        contentDescription = null,
                        tint = c.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.voice_settings_auto_routing_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = c.onSurface
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.voice_settings_auto_routing_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = c.onSurfaceVariant
                        )
                    }
                }

                if (!micGranted) {
                    Spacer(Modifier.height(AgclioDesign.spacing.sm))
                    DsButton(
                        text = stringResource(R.string.voice_settings_grant_mic),
                        leadingIcon = DsRoundedIcons.Mic,
                        kind = DsButtonKind.TEXT,
                        onClick = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                    )
                }

                com.agclio.ui.designsystem.DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm), startIndent = AgclioDesign.spacing.lg)

                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_dictation_enable),
                    subtitle = stringResource(R.string.voice_settings_dictation_enable_desc),
                    checked = settings.dictationEnabled,
                    onCheckedChange = { enabled ->
                        VoicePreferences.update(context) { it.copy(dictationEnabled = enabled) }
                    }
                )

                com.agclio.ui.designsystem.DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm), startIndent = AgclioDesign.spacing.lg)

                var showLanguageDialog by remember { mutableStateOf(false) }
                DsSettingsRow(
                    title = stringResource(R.string.voice_settings_language),
                    trailingText = settings.dictationLanguage.ifBlank {
                        stringResource(R.string.voice_settings_language_placeholder)
                    },
                    showChevron = true,
                    onClick = { showLanguageDialog = true }
                )
                if (showLanguageDialog) {
                    DsInputDialog(
                        title = stringResource(R.string.voice_settings_language),
                        initialValue = settings.dictationLanguage,
                        confirmLabel = stringResource(android.R.string.ok),
                        dismissLabel = stringResource(android.R.string.cancel),
                        label = stringResource(R.string.voice_settings_language),
                        showFieldLabel = false,
                        placeholder = stringResource(R.string.voice_settings_language_placeholder),
                        resetValue = "",
                        resetLabel = stringResource(R.string.codex_fx_reset),
                        onDismiss = { showLanguageDialog = false },
                        onConfirm = { v ->
                            VoicePreferences.update(context) { it.copy(dictationLanguage = v.trim()) }
                            showLanguageDialog = false
                        }
                    )
                }

                com.agclio.ui.designsystem.DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm), startIndent = AgclioDesign.spacing.lg)

                DsAnchoredChoiceRow(
                    title = stringResource(R.string.voice_settings_call_engine),
                    options = VoiceModeEngine.entries.map { engine ->
                        DsSegmentOption(engine, stringResource(when (engine) {
                            VoiceModeEngine.AUTO -> R.string.voice_engine_auto
                            VoiceModeEngine.AGENT_CASCADED -> R.string.voice_engine_cascaded
                            VoiceModeEngine.AGY_NATIVE -> R.string.voice_engine_agy_native
                            VoiceModeEngine.CODEX_NATIVE -> R.string.voice_engine_codex_native
                            VoiceModeEngine.OPENAI_REALTIME -> R.string.voice_engine_openai_realtime
                            VoiceModeEngine.GEMINI_LIVE -> R.string.voice_engine_gemini_live
                        }))
                    },
                    selected = settings.voiceModeEngine,
                    onSelect = { engine -> VoicePreferences.update(context) { it.copy(voiceModeEngine = engine) } }
                )
                RealtimeVoiceCredentialRows(settings.voiceModeEngine)
                DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm), startIndent = AgclioDesign.spacing.lg)
                DsAnchoredChoiceRow(
                    title = stringResource(R.string.voice_settings_agy_voice_label),
                    options = agyVoiceOptions,
                    selected = agyVoiceSelected,
                    onSelect = { chosen -> VoicePreferences.update(context) { it.selectAgyCallVoice(chosen) } }
                )
                Text(
                    text = stringResource(R.string.voice_settings_agy_voice_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = c.onSurfaceVariant
                )
            }
        }

        // 2. Call & playback experience
        DsSectionHeader(stringResource(R.string.voice_settings_section_experience))
        DsGroupedCard(containerColor = cardBg) {
            Column(modifier = Modifier.padding(AgclioDesign.spacing.md)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.VolumeUp,
                        contentDescription = null,
                        tint = c.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(
                                R.string.voice_settings_tts_speed,
                                (settings.ttsSpeed * 100f).roundToInt() / 100f
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = c.onSurface
                        )
                    }
                }
                var draftSpeed by remember(settings.ttsSpeed) { mutableStateOf(settings.ttsSpeed) }
                val speedValueLabel = stringResource(
                    R.string.voice_settings_tts_speed,
                    (draftSpeed * 100f).roundToInt() / 100f
                )
                DsSlider(
                    value = draftSpeed,
                    onValueChange = { speed ->
                        draftSpeed = ((speed * 20f).roundToInt() / 20f).coerceIn(0.6f, 2.0f)
                    },
                    onValueChangeFinished = {
                        if (draftSpeed != settings.ttsSpeed) {
                            VoicePreferences.update(context) { it.copy(ttsSpeed = draftSpeed) }
                        }
                    },
                    valueRange = 0.6f..2.0f,
                    modifier = Modifier.semantics {
                        stateDescription = speedValueLabel
                    }
                )

                DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.xs), startIndent = AgclioDesign.spacing.lg)

                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_speakable_code_filter),
                    subtitle = stringResource(R.string.voice_settings_speakable_code_filter_desc),
                    checked = settings.speakableCodeFilterEnabled,
                    onCheckedChange = { checked ->
                        VoicePreferences.update(context) { it.copy(speakableCodeFilterEnabled = checked) }
                    }
                )
                com.agclio.ui.designsystem.DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm), startIndent = AgclioDesign.spacing.lg)
                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_hardware_aec),
                    subtitle = stringResource(R.string.voice_settings_hardware_aec_desc),
                    checked = settings.hardwareAecEnabled,
                    onCheckedChange = { checked ->
                        VoicePreferences.update(context) { it.copy(hardwareAecEnabled = checked) }
                    }
                )
                com.agclio.ui.designsystem.DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm), startIndent = AgclioDesign.spacing.lg)
                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_barge_in),
                    subtitle = stringResource(R.string.voice_settings_barge_in_desc),
                    checked = settings.bargeInEnabled,
                    onCheckedChange = { checked ->
                        VoicePreferences.update(context) { it.copy(bargeInEnabled = checked) }
                    }
                )
                com.agclio.ui.designsystem.DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm), startIndent = AgclioDesign.spacing.lg)
                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_auto_send_silence),
                    subtitle = stringResource(R.string.voice_settings_auto_send_silence_desc),
                    checked = settings.autoSendOnSilence,
                    onCheckedChange = { checked ->
                        VoicePreferences.update(context) { it.copy(autoSendOnSilence = checked) }
                    }
                )
                com.agclio.ui.designsystem.DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm), startIndent = AgclioDesign.spacing.lg)
                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_concise_prompt),
                    subtitle = stringResource(R.string.voice_settings_concise_prompt_desc),
                    checked = settings.voiceConcisePromptEnabled,
                    onCheckedChange = { checked ->
                        VoicePreferences.update(context) { it.copy(voiceConcisePromptEnabled = checked) }
                    }
                )
                com.agclio.ui.designsystem.DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm), startIndent = AgclioDesign.spacing.lg)
                DsOptionRow(
                    title = stringResource(R.string.voice_call_thinking_tier_title),
                    subtitle = stringResource(R.string.voice_call_thinking_tier_desc),
                    options = listOf(
                        DsSegmentOption(VoiceCallThinkingTier.OFF, stringResource(R.string.voice_call_thinking_tier_off)),
                        DsSegmentOption(VoiceCallThinkingTier.LOW, stringResource(R.string.voice_call_thinking_tier_low))
                    ),
                    selected = settings.voiceCallThinkingTier,
                    onSelect = { tier -> VoicePreferences.update(context) { it.copy(voiceCallThinkingTier = tier) } },
                    modifier = Modifier.fillMaxWidth()
                )
                com.agclio.ui.designsystem.DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm), startIndent = AgclioDesign.spacing.lg)
                VoiceSwitchRow(
                    title = stringResource(R.string.voice_upgrade_live_island_title),
                    subtitle = stringResource(R.string.voice_upgrade_live_island_desc),
                    checked = settings.liveIslandEnabled,
                    onCheckedChange = { checked ->
                        VoicePreferences.update(context) { it.copy(liveIslandEnabled = checked) }
                    }
                )
            }
        }

        // 3. Offline models & local SenseVoice / Kokoro server
        VoiceLocalModelCard(settings, cardBg)
        VoiceOfflineModels(settings.dictationLanguage, cardBg)
        }
    }
}

@Composable
private fun VoiceSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val c = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = c.onSurface, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        }
        DsSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}


@Composable
private fun VoiceExternalApiCard(
    settings: VoiceSettings,
    cardBg: Color
) {
    val context = LocalContext.current
    val c = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val audioClient = remember { OpenAiAudioClient() }

    var sttApiKey by remember {
        mutableStateOf(VoicePreferences.getApiKey(context, VoiceCredentialSlot.DICTATION_STT))
    }
    var ttsApiKey by remember {
        mutableStateOf(VoicePreferences.getApiKey(context, VoiceCredentialSlot.VOICE_MODE_TTS))
    }
    var testingStt by remember { mutableStateOf(false) }
    var testingTts by remember { mutableStateOf(false) }

    fun saveSttUrlAndKey(newUrl: String, newModel: String = settings.dictationModel, key: String = sttApiKey) {
        VoicePreferences.update(context) {
            it.copy(
                dictationBaseUrl = newUrl,
                dictationModel = newModel,
                voiceModeSttBaseUrl = newUrl,
                voiceModeSttModel = newModel
            )
        }
        VoicePreferences.setApiKey(context, VoiceCredentialSlot.DICTATION_STT, key)
        VoicePreferences.setApiKey(context, VoiceCredentialSlot.VOICE_MODE_STT, key)
    }

    fun saveTtsUrlAndKey(newUrl: String, newModel: String = settings.ttsModel, newVoice: String = settings.ttsVoice, key: String = ttsApiKey) {
        VoicePreferences.update(context) {
            it.copy(
                ttsBaseUrl = newUrl,
                ttsModel = newModel,
                ttsVoice = newVoice
            )
        }
        VoicePreferences.setApiKey(context, VoiceCredentialSlot.VOICE_MODE_TTS, key)
    }

    val sttOptions = listOf(
        DsSegmentOption(SttProviderKind.AUTO, stringResource(R.string.voice_ext_mode_auto)),
        DsSegmentOption(SttProviderKind.OPENAI_COMPATIBLE, stringResource(R.string.voice_ext_mode_cloud)),
        DsSegmentOption(SttProviderKind.AGY_NATIVE, stringResource(R.string.voice_ext_mode_agy)),
        DsSegmentOption(SttProviderKind.SYSTEM_OFFLINE, stringResource(R.string.voice_ext_mode_local)),
        DsSegmentOption(SttProviderKind.APP_LOCAL, stringResource(R.string.voice_ext_mode_app))
    )
    val selectedSttMode = when (settings.dictationProvider) {
        SttProviderKind.OPENAI_COMPATIBLE -> SttProviderKind.OPENAI_COMPATIBLE
        SttProviderKind.SYSTEM_OFFLINE -> SttProviderKind.SYSTEM_OFFLINE
        SttProviderKind.APP_LOCAL -> SttProviderKind.APP_LOCAL
        SttProviderKind.AGY_NATIVE -> SttProviderKind.AGY_NATIVE
        else -> SttProviderKind.AUTO
    }

    val ttsOptions = listOf(
        DsSegmentOption(TtsProviderKind.AUTO, stringResource(R.string.voice_ext_mode_auto)),
        DsSegmentOption(TtsProviderKind.OPENAI_COMPATIBLE, stringResource(R.string.voice_ext_mode_cloud)),
        DsSegmentOption(TtsProviderKind.SYSTEM_OFFLINE, stringResource(R.string.voice_ext_tts_mode_system)),
        DsSegmentOption(TtsProviderKind.APP_LOCAL, stringResource(R.string.voice_ext_mode_app))
    )

    val sttOkMsg = stringResource(R.string.voice_ext_test_stt_ok)
    val ttsOkMsg = stringResource(R.string.voice_ext_test_tts_ok)

    DsSectionHeader(stringResource(R.string.voice_ext_section_title))
    DsGroupedCard(containerColor = cardBg) {
        Column(modifier = Modifier.padding(AgclioDesign.spacing.md)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
            ) {
                Icon(
                    imageVector = DsRoundedIcons.Cloud,
                    contentDescription = null,
                    tint = c.primary,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = stringResource(R.string.voice_ext_section_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = c.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(Modifier.height(AgclioDesign.spacing.sm))
            DsOptionRow(
                title = stringResource(R.string.voice_ext_stt_mode_label),
                options = sttOptions,
                selected = selectedSttMode,
                onSelect = { chosen ->
                    VoicePreferences.update(context) {
                        it.copy(dictationProvider = chosen, voiceModeSttProvider = chosen)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )

            if (selectedSttMode == SttProviderKind.AGY_NATIVE) {
                Text(
                    text = stringResource(R.string.voice_ext_agy_stt_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = c.onSurfaceVariant,
                )
            } else if (selectedSttMode != SttProviderKind.SYSTEM_OFFLINE && selectedSttMode != SttProviderKind.APP_LOCAL) {
                Spacer(Modifier.height(AgclioDesign.spacing.sm))
                Text(
                    text = stringResource(R.string.voice_ext_presets_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = c.onSurfaceVariant
                )
                Spacer(Modifier.height(AgclioDesign.spacing.xs))
                val normalizedSttUrl = settings.dictationBaseUrl.trim().trimEnd('/')
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    val presets = listOf(
                        Triple(R.string.voice_ext_preset_siliconflow, "https://api.siliconflow.cn/v1", "FunAudioLLM/SenseVoiceSmall"),
                        Triple(R.string.voice_ext_preset_groq, "https://api.groq.com/openai/v1", "whisper-large-v3-turbo"),
                        Triple(R.string.voice_ext_preset_openai, "https://api.openai.com/v1", "gpt-4o-mini-transcribe")
                    )
                    presets.forEach { (label, url, model) ->
                        DsPresetChip(
                            label = stringResource(label),
                            selected = normalizedSttUrl == url,
                            onClick = {
                                VoicePreferences.update(context) {
                                    it.copy(
                                        dictationProvider = SttProviderKind.OPENAI_COMPATIBLE,
                                        voiceModeSttProvider = SttProviderKind.OPENAI_COMPATIBLE
                                    )
                                }
                                saveSttUrlAndKey(newUrl = url, newModel = model)
                            }
                        )
                    }
                }

                Spacer(Modifier.height(AgclioDesign.spacing.sm))
                var sttEditField by remember { mutableStateOf<String?>(null) }
                val notConfiguredLabel = stringResource(R.string.memory_manage_not_configured)
                Column(modifier = Modifier.fillMaxWidth()) {
                    DsSettingsRow(
                        title = stringResource(R.string.voice_ext_stt_base_url),
                        trailingText = shortEndpointHost(settings.dictationBaseUrl).ifBlank { notConfiguredLabel },
                        showChevron = true,
                        onClick = { sttEditField = "url" }
                    )
                    com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    DsSettingsRow(
                        title = stringResource(R.string.voice_ext_stt_model),
                        trailingText = settings.dictationModel.ifBlank { notConfiguredLabel },
                        showChevron = true,
                        onClick = { sttEditField = "model" }
                    )
                    com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    DsSettingsRow(
                        title = stringResource(R.string.voice_ext_stt_api_key),
                        trailingText = if (sttApiKey.isNotBlank()) "••••••••" else notConfiguredLabel,
                        showChevron = true,
                        onClick = { sttEditField = "key" }
                    )
                }
                sttEditField?.let { field ->
                    DsInputDialog(
                        title = stringResource(when (field) {
                            "url" -> R.string.voice_ext_stt_base_url
                            "model" -> R.string.voice_ext_stt_model
                            else -> R.string.voice_ext_stt_api_key
                        }),
                        initialValue = when (field) {
                            "url" -> settings.dictationBaseUrl
                            "model" -> settings.dictationModel
                            else -> sttApiKey
                        },
                        confirmLabel = stringResource(android.R.string.ok),
                        dismissLabel = stringResource(android.R.string.cancel),
                        placeholder = when (field) {
                            "url" -> "https://api.openai.com/v1"
                            "model" -> "gpt-4o-mini-transcribe"
                            else -> stringResource(R.string.voice_ext_api_key_placeholder)
                        },
                        isUrl = field == "url",
                        secret = field == "key",
                        resetValue = if (field == "key") "" else null,
                        resetLabel = if (field == "key") stringResource(R.string.voice_ext_clear_key) else null,
                        onDismiss = { sttEditField = null },
                        onConfirm = { v ->
                            val clean = v.trim()
                            when (field) {
                                "url" -> saveSttUrlAndKey(newUrl = clean)
                                "model" -> saveSttUrlAndKey(newUrl = settings.dictationBaseUrl, newModel = clean)
                                else -> {
                                    sttApiKey = clean
                                    VoicePreferences.setApiKey(context, VoiceCredentialSlot.DICTATION_STT, clean)
                                    VoicePreferences.setApiKey(context, VoiceCredentialSlot.VOICE_MODE_STT, clean)
                                }
                            }
                            sttEditField = null
                        }
                    )
                }
                Spacer(Modifier.height(AgclioDesign.spacing.xs))
                val testAction = DsAction(
                    label = stringResource(if (testingStt) R.string.voice_ext_testing else R.string.voice_ext_test_stt),
                    enabled = !testingStt && settings.dictationBaseUrl.isNotBlank(),
                    loading = testingStt,
                    onClick = {
                        testingStt = true
                        scope.launch {
                            try {
                                audioClient.testTranscriptionConnection(
                                    baseUrl = settings.dictationBaseUrl,
                                    apiKey = sttApiKey,
                                    model = settings.dictationModel
                                ).onSuccess {
                                    AppToastHelper.showToast(sttOkMsg, ChatToastType.SUCCESS)
                                }.onFailure { error ->
                                    AppToastHelper.showToast(error.message ?: "STT test failed", ChatToastType.ERROR)
                                }
                            } finally {
                                testingStt = false
                            }
                        }
                    }
                )
                if (sttApiKey.isNotBlank()) {
                    DsJoinedActionPair(
                        first = testAction,
                        second = DsAction(
                            label = stringResource(R.string.voice_ext_clear_key),
                            onClick = {
                                sttApiKey = ""
                                VoicePreferences.setApiKey(context, VoiceCredentialSlot.DICTATION_STT, "")
                                VoicePreferences.setApiKey(context, VoiceCredentialSlot.VOICE_MODE_STT, "")
                            }
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    DsButton(
                        text = testAction.label,
                        kind = DsButtonKind.TEXT,
                        enabled = testAction.enabled,
                        loading = testAction.loading,
                        onClick = testAction.onClick
                    )
                }
            }

            com.agclio.ui.designsystem.DsInsetDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm), startIndent = AgclioDesign.spacing.lg)

            DsOptionRow(
                title = stringResource(R.string.voice_ext_tts_mode_label),
                options = ttsOptions,
                selected = settings.ttsProvider,
                onSelect = { chosen ->
                    VoicePreferences.update(context) { it.copy(ttsProvider = chosen) }
                },
                modifier = Modifier.fillMaxWidth()
            )

            if (settings.ttsProvider == TtsProviderKind.OPENAI_COMPATIBLE) {
                Spacer(Modifier.height(AgclioDesign.spacing.xs))
                DsButton(
                    text = stringResource(R.string.voice_ext_tts_reuse_stt),
                    kind = DsButtonKind.TEXT,
                    onClick = {
                        ttsApiKey = sttApiKey
                        saveTtsUrlAndKey(newUrl = settings.dictationBaseUrl, key = sttApiKey)
                    }
                )
                var ttsEditField by remember { mutableStateOf<String?>(null) }
                val notConfiguredLabel = stringResource(R.string.memory_manage_not_configured)
                Column(modifier = Modifier.fillMaxWidth()) {
                    DsSettingsRow(
                        title = stringResource(R.string.voice_ext_tts_base_url),
                        trailingText = shortEndpointHost(settings.ttsBaseUrl).ifBlank { notConfiguredLabel },
                        showChevron = true,
                        onClick = { ttsEditField = "url" }
                    )
                    com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    DsSettingsRow(
                        title = stringResource(R.string.voice_ext_tts_model),
                        trailingText = settings.ttsModel.ifBlank { notConfiguredLabel },
                        showChevron = true,
                        onClick = { ttsEditField = "model" }
                    )
                    com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    DsSettingsRow(
                        title = stringResource(R.string.voice_ext_tts_voice),
                        trailingText = settings.ttsVoice.ifBlank { notConfiguredLabel },
                        showChevron = true,
                        onClick = { ttsEditField = "voice" }
                    )
                    com.agclio.ui.designsystem.DsInsetDivider(startIndent = AgclioDesign.spacing.lg)
                    DsSettingsRow(
                        title = stringResource(R.string.voice_ext_tts_api_key),
                        trailingText = if (ttsApiKey.isNotBlank()) "••••••••" else notConfiguredLabel,
                        showChevron = true,
                        onClick = { ttsEditField = "key" }
                    )
                }
                ttsEditField?.let { field ->
                    DsInputDialog(
                        title = stringResource(when (field) {
                            "url" -> R.string.voice_ext_tts_base_url
                            "model" -> R.string.voice_ext_tts_model
                            "voice" -> R.string.voice_ext_tts_voice
                            else -> R.string.voice_ext_tts_api_key
                        }),
                        initialValue = when (field) {
                            "url" -> settings.ttsBaseUrl
                            "model" -> settings.ttsModel
                            "voice" -> settings.ttsVoice
                            else -> ttsApiKey
                        },
                        confirmLabel = stringResource(android.R.string.ok),
                        dismissLabel = stringResource(android.R.string.cancel),
                        placeholder = when (field) {
                            "url" -> "https://api.openai.com/v1"
                            "model" -> "gpt-4o-mini-tts"
                            "voice" -> "marin"
                            else -> stringResource(R.string.voice_ext_api_key_placeholder)
                        },
                        isUrl = field == "url",
                        secret = field == "key",
                        resetValue = if (field == "key") "" else null,
                        resetLabel = if (field == "key") stringResource(R.string.voice_ext_clear_key) else null,
                        onDismiss = { ttsEditField = null },
                        onConfirm = { v ->
                            val clean = v.trim()
                            when (field) {
                                "url" -> saveTtsUrlAndKey(newUrl = clean)
                                "model" -> saveTtsUrlAndKey(newUrl = settings.ttsBaseUrl, newModel = clean)
                                "voice" -> saveTtsUrlAndKey(newUrl = settings.ttsBaseUrl, newVoice = clean)
                                else -> {
                                    ttsApiKey = clean
                                    VoicePreferences.setApiKey(context, VoiceCredentialSlot.VOICE_MODE_TTS, clean)
                                }
                            }
                            ttsEditField = null
                        }
                    )
                }
                Spacer(Modifier.height(AgclioDesign.spacing.xs))
                val testAction = DsAction(
                    label = stringResource(if (testingTts) R.string.voice_ext_testing else R.string.voice_ext_test_tts),
                    enabled = !testingTts && settings.ttsBaseUrl.isNotBlank(),
                    loading = testingTts,
                    onClick = {
                        testingTts = true
                        scope.launch {
                            try {
                                audioClient.testSpeechConnection(
                                    baseUrl = settings.ttsBaseUrl,
                                    apiKey = ttsApiKey,
                                    model = settings.ttsModel,
                                    voice = settings.ttsVoice
                                ).onSuccess {
                                    AppToastHelper.showToast(ttsOkMsg, ChatToastType.SUCCESS)
                                }.onFailure { error ->
                                    AppToastHelper.showToast(error.message ?: "TTS test failed", ChatToastType.ERROR)
                                }
                            } finally {
                                testingTts = false
                            }
                        }
                    }
                )
                if (ttsApiKey.isNotBlank()) {
                    DsJoinedActionPair(
                        first = testAction,
                        second = DsAction(
                            label = stringResource(R.string.voice_ext_clear_key),
                            onClick = {
                                ttsApiKey = ""
                                VoicePreferences.setApiKey(context, VoiceCredentialSlot.VOICE_MODE_TTS, "")
                            }
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    DsButton(
                        text = testAction.label,
                        kind = DsButtonKind.TEXT,
                        enabled = testAction.enabled,
                        loading = testAction.loading,
                        onClick = testAction.onClick
                    )
                }
            }
        }
    }
}

private fun shortEndpointHost(url: String): String {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return ""
    return runCatching {
        val host = java.net.URI(trimmed).host
        if (!host.isNullOrBlank()) host else trimmed
    }.getOrDefault(trimmed)
}
