package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.core.voice.LocalSpeechModelManager
import ai.antigem.core.voice.LocalSpeechModelStatus
import ai.antigem.core.voice.SttProviderKind
import ai.antigem.core.voice.TtsProviderKind
import ai.antigem.core.voice.VoiceCredentialSlot
import ai.antigem.core.voice.VoiceModeEngine
import ai.antigem.core.voice.VoicePreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsPasswordField
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val OPENAI_TTS_VOICES = listOf("marin", "cedar", "alloy", "coral", "sage", "verse")
private val OPENAI_REALTIME_MODELS = listOf("gpt-realtime-2.1-mini", "gpt-realtime-2.1")
private val GEMINI_LIVE_MODELS = listOf("models/gemini-3.8-live", "models/gemini-4-live")
private val GEMINI_LIVE_VOICES = listOf("Puck", "Aoede", "Kore", "Charon")

/** Settings → Voice & Speech: dictation (STT), read aloud (TTS), full-duplex voice mode, and on-demand local models. */
@Composable
internal fun VoiceSettingsScreen(cardBg: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    remember(context) { VoicePreferences.init(context) }
    val settings by VoicePreferences.settings.collectAsStateWithLifecycle()

    val modelManager = remember(context) { LocalSpeechModelManager(context) }
    LaunchedEffect(modelManager) { modelManager.refresh() }
    val localModels by modelManager.statuses.collectAsStateWithLifecycle()
    val totalInstalledBytes = remember(localModels) { modelManager.totalInstalledBytes() }
    var pendingDeleteModel by remember { mutableStateOf<LocalSpeechModelStatus?>(null) }
    var expandedSection by rememberSaveable { mutableStateOf<String?>(null) }
    fun toggleSection(id: String) {
        expandedSection = if (expandedSection == id) null else id
    }

    val configuredLabel = stringResource(R.string.agclio_context_ui_configured)
    val notConfiguredLabel = stringResource(R.string.memory_manage_not_configured)
    val autoLabel = stringResource(R.string.agclio_agy_permissions_auto)
    val endpointRowTitle = stringResource(R.string.ext_plaza_detail_endpoint)

    var dictationHasKey by remember(context, settings.endpointFor(VoiceCredentialSlot.DICTATION_STT)) {
        mutableStateOf(VoicePreferences.getApiKey(context, VoiceCredentialSlot.DICTATION_STT).isNotBlank())
    }
    var ttsHasKey by remember(context, settings.endpointFor(VoiceCredentialSlot.VOICE_MODE_TTS)) {
        mutableStateOf(VoicePreferences.getApiKey(context, VoiceCredentialSlot.VOICE_MODE_TTS).isNotBlank())
    }
    var realtimeHasKey by remember(context, settings.endpointFor(VoiceCredentialSlot.OPENAI_REALTIME)) {
        mutableStateOf(VoicePreferences.getApiKey(context, VoiceCredentialSlot.OPENAI_REALTIME).isNotBlank())
    }
    var geminiHasKey by remember(context, settings.endpointFor(VoiceCredentialSlot.GEMINI_LIVE)) {
        mutableStateOf(VoicePreferences.getApiKey(context, VoiceCredentialSlot.GEMINI_LIVE).isNotBlank())
    }
    var voiceModeSttHasKey by remember(context, settings.endpointFor(VoiceCredentialSlot.VOICE_MODE_STT)) {
        mutableStateOf(VoicePreferences.getApiKey(context, VoiceCredentialSlot.VOICE_MODE_STT).isNotBlank())
    }

    val sttProviderOptions = listOf(
        DsSegmentOption(SttProviderKind.SYSTEM_OFFLINE, stringResource(R.string.voice_settings_provider_system_offline)),
        DsSegmentOption(SttProviderKind.OPENAI_COMPATIBLE, stringResource(R.string.voice_settings_provider_openai_compatible))
    )
    val ttsProviderOptions = listOf(
        DsSegmentOption(TtsProviderKind.SYSTEM_OFFLINE, stringResource(R.string.voice_settings_provider_system_offline)),
        DsSegmentOption(TtsProviderKind.OPENAI_COMPATIBLE, stringResource(R.string.voice_settings_provider_openai_compatible))
    )
    val voiceModeEngineOptions = listOf(
        DsSegmentOption(VoiceModeEngine.AGENT_CASCADED, stringResource(R.string.voice_engine_cascaded)),
        DsSegmentOption(VoiceModeEngine.OPENAI_REALTIME, stringResource(R.string.voice_engine_openai_realtime)),
        DsSegmentOption(VoiceModeEngine.GEMINI_LIVE, stringResource(R.string.voice_engine_gemini_live))
    )

    DsSettingsSubPage {
        // 1. Dictation (STT)
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.voice_settings_section_dictation))
            val dictationRows = buildList<@Composable () -> Unit> {
                add {
                    DsSettingsRow(
                        title = stringResource(R.string.voice_settings_dictation_enable),
                        subtitle = stringResource(R.string.voice_settings_dictation_enable_desc),
                        trailing = {
                            DsSwitch(
                                checked = settings.dictationEnabled,
                                onCheckedChange = { enabled ->
                                    VoicePreferences.update(context) { it.copy(dictationEnabled = enabled) }
                                }
                            )
                        }
                    )
                }
                add {
                    DsAnchoredChoiceRow(
                        title = stringResource(R.string.voice_settings_provider),
                        options = sttProviderOptions,
                        selected = settings.dictationProvider,
                        onSelect = { provider ->
                            VoicePreferences.update(context) { it.copy(dictationProvider = provider) }
                        }
                    )
                }
                if (settings.dictationProvider == SttProviderKind.OPENAI_COMPATIBLE) {
                    add {
                        VoiceExpandableRow(
                            title = endpointRowTitle,
                            value = voiceEndpointSummary(
                                baseUrl = settings.dictationBaseUrl,
                                hasApiKey = dictationHasKey,
                                configuredLabel = configuredLabel,
                                notConfiguredLabel = notConfiguredLabel
                            ),
                            expanded = expandedSection == "dictation_api",
                            onToggle = { toggleSection("dictation_api") }
                        ) {
                            VoiceUrlField(
                                value = settings.dictationBaseUrl,
                                label = stringResource(R.string.voice_settings_base_url),
                                placeholder = stringResource(R.string.voice_settings_base_url_placeholder),
                                onCommit = { url ->
                                    VoicePreferences.update(context) { it.copy(dictationBaseUrl = url) }
                                }
                            )
                            DsTextField(
                                value = settings.dictationModel,
                                onValueChange = { model ->
                                    VoicePreferences.update(context) { it.copy(dictationModel = model) }
                                },
                                label = stringResource(R.string.voice_settings_model),
                                placeholder = "gpt-transcribe",
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                            )
                            VoiceApiKeyField(
                                slot = VoiceCredentialSlot.DICTATION_STT,
                                onHasKeyChange = { dictationHasKey = it }
                            )
                        }
                    }
                }
                add {
                    VoiceExpandableRow(
                        title = stringResource(R.string.voice_settings_language),
                        value = settings.dictationLanguage.trim().ifBlank { autoLabel },
                        expanded = expandedSection == "dictation_language",
                        onToggle = { toggleSection("dictation_language") }
                    ) {
                        DsTextField(
                            value = settings.dictationLanguage,
                            onValueChange = { lang ->
                                VoicePreferences.update(context) { it.copy(dictationLanguage = lang) }
                            },
                            label = stringResource(R.string.voice_settings_language),
                            placeholder = stringResource(R.string.voice_settings_language_placeholder),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)
                        )
                    }
                }
                add {
                    VoiceExpandableRow(
                        title = stringResource(R.string.voice_settings_prompt_hint),
                        value = if (settings.dictationPromptHint.isNotBlank()) configuredLabel else notConfiguredLabel,
                        expanded = expandedSection == "dictation_prompt_hint",
                        onToggle = { toggleSection("dictation_prompt_hint") }
                    ) {
                        DsTextField(
                            value = settings.dictationPromptHint,
                            onValueChange = { hint ->
                                VoicePreferences.update(context) { it.copy(dictationPromptHint = hint) }
                            },
                            label = stringResource(R.string.voice_settings_prompt_hint),
                            placeholder = stringResource(R.string.voice_settings_prompt_hint_placeholder),
                            supportingText = stringResource(R.string.voice_settings_prompt_hint_supporting),
                            singleLine = false,
                            minLines = 2,
                            maxLines = 4
                        )
                    }
                }
            }
            DsSettingsGroup(count = dictationRows.size, containerColor = cardBg) { index ->
                dictationRows[index]()
            }
            DsSectionFooter(text = stringResource(R.string.voice_settings_section_dictation_subtitle))
        }

        // 2. Read Aloud & TTS
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.voice_settings_section_tts))
            val ttsVoiceOptions = remember(settings.ttsVoice) {
                choiceOptionsWithCurrent(OPENAI_TTS_VOICES, settings.ttsVoice)
            }
            val ttsRows = buildList<@Composable () -> Unit> {
                add {
                    DsAnchoredChoiceRow(
                        title = stringResource(R.string.voice_settings_provider),
                        options = ttsProviderOptions,
                        selected = settings.ttsProvider,
                        onSelect = { provider ->
                            VoicePreferences.update(context) { it.copy(ttsProvider = provider) }
                        }
                    )
                }
                if (settings.ttsProvider == TtsProviderKind.OPENAI_COMPATIBLE) {
                    add {
                        DsAnchoredChoiceRow(
                            title = stringResource(R.string.voice_settings_voice),
                            options = ttsVoiceOptions,
                            selected = settings.ttsVoice,
                            onSelect = { voice ->
                                VoicePreferences.update(context) { it.copy(ttsVoice = voice) }
                            }
                        )
                    }
                    add {
                        VoiceExpandableRow(
                            title = endpointRowTitle,
                            value = voiceEndpointSummary(
                                baseUrl = settings.ttsBaseUrl,
                                hasApiKey = ttsHasKey,
                                configuredLabel = configuredLabel,
                                notConfiguredLabel = notConfiguredLabel
                            ),
                            expanded = expandedSection == "tts_api",
                            onToggle = { toggleSection("tts_api") }
                        ) {
                            VoiceUrlField(
                                value = settings.ttsBaseUrl,
                                label = stringResource(R.string.voice_settings_base_url),
                                placeholder = stringResource(R.string.voice_settings_base_url_placeholder),
                                onCommit = { url ->
                                    VoicePreferences.update(context) { it.copy(ttsBaseUrl = url) }
                                }
                            )
                            DsTextField(
                                value = settings.ttsModel,
                                onValueChange = { model ->
                                    VoicePreferences.update(context) { it.copy(ttsModel = model) }
                                },
                                label = stringResource(R.string.voice_settings_model),
                                placeholder = "gpt-4o-mini-tts",
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                            )
                            VoiceApiKeyField(
                                slot = VoiceCredentialSlot.VOICE_MODE_TTS,
                                onHasKeyChange = { ttsHasKey = it }
                            )
                        }
                    }
                }
                add {
                    val clampedSpeed = settings.ttsSpeed.coerceIn(0.75f, 2.0f)
                    VoiceExpandableRow(
                        title = stringResource(R.string.voice_settings_tts_speed),
                        value = stringResource(R.string.voice_settings_tts_speed_value, clampedSpeed),
                        expanded = expandedSection == "tts_speed",
                        onToggle = { toggleSection("tts_speed") }
                    ) {
                        DsSlider(
                            value = clampedSpeed,
                            onValueChange = { raw ->
                                val snapped = ((raw * 20f).roundToInt() / 20f).coerceIn(0.75f, 2.0f)
                                VoicePreferences.update(context) { it.copy(ttsSpeed = snapped) }
                            },
                            valueRange = 0.75f..2.0f,
                            steps = 24,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                add {
                    DsSettingsRow(
                        title = stringResource(R.string.voice_settings_speakable_code_filter),
                        subtitle = stringResource(R.string.voice_settings_speakable_code_filter_desc),
                        trailing = {
                            DsSwitch(
                                checked = settings.speakableCodeFilterEnabled,
                                onCheckedChange = { enabled ->
                                    VoicePreferences.update(context) { it.copy(speakableCodeFilterEnabled = enabled) }
                                }
                            )
                        }
                    )
                }
            }
            DsSettingsGroup(count = ttsRows.size, containerColor = cardBg) { index ->
                ttsRows[index]()
            }
            DsSectionFooter(text = stringResource(R.string.voice_settings_section_tts_subtitle))
        }

        // 3. Voice Mode (Full-Duplex)
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.voice_settings_section_voice_mode))
            val realtimeModelOptions = remember(settings.realtimeModel) {
                choiceOptionsWithCurrent(OPENAI_REALTIME_MODELS, settings.realtimeModel)
            }
            val realtimeVoiceOptions = remember(settings.realtimeVoice) {
                choiceOptionsWithCurrent(OPENAI_TTS_VOICES, settings.realtimeVoice)
            }
            val geminiModelOptions = remember(settings.geminiLiveModel) {
                choiceOptionsWithCurrent(GEMINI_LIVE_MODELS, settings.geminiLiveModel)
            }
            val geminiVoiceOptions = remember(settings.geminiLiveVoice) {
                choiceOptionsWithCurrent(GEMINI_LIVE_VOICES, settings.geminiLiveVoice)
            }
            val voiceModeRows = buildList<@Composable () -> Unit> {
                add {
                    DsAnchoredChoiceRow(
                        title = stringResource(R.string.voice_settings_engine),
                        options = voiceModeEngineOptions,
                        selected = settings.voiceModeEngine,
                        onSelect = { engine ->
                            VoicePreferences.update(context) { it.copy(voiceModeEngine = engine) }
                        }
                    )
                }
                when (settings.voiceModeEngine) {
                    VoiceModeEngine.OPENAI_REALTIME -> {
                        add {
                            DsAnchoredChoiceRow(
                                title = stringResource(R.string.voice_settings_model),
                                options = realtimeModelOptions,
                                selected = settings.realtimeModel,
                                onSelect = { model ->
                                    VoicePreferences.update(context) { it.copy(realtimeModel = model) }
                                }
                            )
                        }
                        add {
                            DsAnchoredChoiceRow(
                                title = stringResource(R.string.voice_settings_voice),
                                options = realtimeVoiceOptions,
                                selected = settings.realtimeVoice,
                                onSelect = { voice ->
                                    VoicePreferences.update(context) { it.copy(realtimeVoice = voice) }
                                }
                            )
                        }
                        add {
                            VoiceExpandableRow(
                                title = endpointRowTitle,
                                value = voiceEndpointSummary(
                                    baseUrl = settings.realtimeBaseUrl,
                                    hasApiKey = realtimeHasKey,
                                    configuredLabel = configuredLabel,
                                    notConfiguredLabel = notConfiguredLabel
                                ),
                                expanded = expandedSection == "realtime_api",
                                onToggle = { toggleSection("realtime_api") }
                            ) {
                                VoiceUrlField(
                                    value = settings.realtimeBaseUrl,
                                    label = stringResource(R.string.voice_settings_base_url),
                                    placeholder = "wss://api.openai.com/v1/realtime",
                                    onCommit = { url ->
                                        VoicePreferences.update(context) { it.copy(realtimeBaseUrl = url) }
                                    }
                                )
                                VoiceApiKeyField(
                                    slot = VoiceCredentialSlot.OPENAI_REALTIME,
                                    onHasKeyChange = { realtimeHasKey = it }
                                )
                            }
                        }
                    }

                    VoiceModeEngine.GEMINI_LIVE -> {
                        add {
                            DsAnchoredChoiceRow(
                                title = stringResource(R.string.voice_settings_model),
                                options = geminiModelOptions,
                                selected = settings.geminiLiveModel,
                                onSelect = { model ->
                                    VoicePreferences.update(context) { it.copy(geminiLiveModel = model) }
                                }
                            )
                        }
                        add {
                            DsAnchoredChoiceRow(
                                title = stringResource(R.string.voice_settings_voice),
                                options = geminiVoiceOptions,
                                selected = settings.geminiLiveVoice,
                                onSelect = { voice ->
                                    VoicePreferences.update(context) { it.copy(geminiLiveVoice = voice) }
                                }
                            )
                        }
                        add {
                            VoiceExpandableRow(
                                title = stringResource(R.string.voice_settings_api_key),
                                value = if (geminiHasKey) configuredLabel else notConfiguredLabel,
                                expanded = expandedSection == "gemini_api",
                                onToggle = { toggleSection("gemini_api") }
                            ) {
                                VoiceApiKeyField(
                                    slot = VoiceCredentialSlot.GEMINI_LIVE,
                                    onHasKeyChange = { geminiHasKey = it }
                                )
                            }
                        }
                    }

                    VoiceModeEngine.AGENT_CASCADED -> {
                        add {
                            DsAnchoredChoiceRow(
                                title = stringResource(R.string.voice_settings_voice_mode_stt_override),
                                options = sttProviderOptions,
                                selected = settings.voiceModeSttProvider,
                                onSelect = { provider ->
                                    VoicePreferences.update(context) { it.copy(voiceModeSttProvider = provider) }
                                }
                            )
                        }
                        if (settings.voiceModeSttProvider == SttProviderKind.OPENAI_COMPATIBLE) {
                            add {
                                VoiceExpandableRow(
                                    title = endpointRowTitle,
                                    value = voiceEndpointSummary(
                                        baseUrl = settings.voiceModeSttBaseUrl,
                                        hasApiKey = voiceModeSttHasKey,
                                        configuredLabel = configuredLabel,
                                        notConfiguredLabel = notConfiguredLabel
                                    ),
                                    expanded = expandedSection == "voice_mode_stt_api",
                                    onToggle = { toggleSection("voice_mode_stt_api") }
                                ) {
                                    VoiceUrlField(
                                        value = settings.voiceModeSttBaseUrl,
                                        label = stringResource(R.string.voice_settings_base_url),
                                        placeholder = stringResource(R.string.voice_settings_base_url_placeholder),
                                        onCommit = { url ->
                                            VoicePreferences.update(context) { it.copy(voiceModeSttBaseUrl = url) }
                                        }
                                    )
                                    DsTextField(
                                        value = settings.voiceModeSttModel,
                                        onValueChange = { model ->
                                            VoicePreferences.update(context) { it.copy(voiceModeSttModel = model) }
                                        },
                                        label = stringResource(R.string.voice_settings_model),
                                        placeholder = "gpt-transcribe",
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                                    )
                                    VoiceApiKeyField(
                                        slot = VoiceCredentialSlot.VOICE_MODE_STT,
                                        onHasKeyChange = { voiceModeSttHasKey = it }
                                    )
                                }
                            }
                        }
                    }
                }
                add {
                    DsSettingsRow(
                        title = stringResource(R.string.voice_settings_hardware_aec),
                        subtitle = stringResource(R.string.voice_settings_hardware_aec_desc),
                        trailing = {
                            DsSwitch(
                                checked = settings.hardwareAecEnabled,
                                onCheckedChange = { enabled ->
                                    VoicePreferences.update(context) { it.copy(hardwareAecEnabled = enabled) }
                                }
                            )
                        }
                    )
                }
                if (settings.voiceModeEngine != VoiceModeEngine.AGENT_CASCADED) add {
                    DsSettingsRow(
                        title = stringResource(R.string.voice_settings_barge_in),
                        subtitle = stringResource(R.string.voice_settings_barge_in_desc),
                        trailing = {
                            DsSwitch(
                                checked = settings.bargeInEnabled,
                                onCheckedChange = { enabled ->
                                    VoicePreferences.update(context) { it.copy(bargeInEnabled = enabled) }
                                }
                            )
                        }
                    )
                }
                if (settings.voiceModeEngine == VoiceModeEngine.AGENT_CASCADED) add {
                    DsSettingsRow(
                        title = stringResource(R.string.voice_settings_auto_send_silence),
                        subtitle = stringResource(R.string.voice_settings_auto_send_silence_desc),
                        trailing = {
                            DsSwitch(
                                checked = settings.autoSendOnSilence,
                                onCheckedChange = { enabled ->
                                    VoicePreferences.update(context) { it.copy(autoSendOnSilence = enabled) }
                                }
                            )
                        }
                    )
                }
            }
            DsSettingsGroup(count = voiceModeRows.size, containerColor = cardBg) { index ->
                voiceModeRows[index]()
            }
            DsSectionFooter(text = stringResource(R.string.voice_settings_section_voice_mode_subtitle))
        }

        // 4. Local Speech Models (On-Demand)
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(
                title = stringResource(R.string.voice_settings_section_local_models),
                trailingAction = if (totalInstalledBytes > 0L) {
                    {
                        Text(
                            text = stringResource(
                                R.string.voice_settings_local_models_installed_total,
                                formatVoiceBytes(totalInstalledBytes)
                            ),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else null
            )
            if (localModels.isEmpty()) {
                DsSettingsGroup(count = 1, containerColor = cardBg) {
                    DsSettingsRow(title = stringResource(R.string.voice_settings_local_models_empty))
                }
            } else {
                DsSettingsGroup(count = localModels.size, containerColor = cardBg) { index ->
                    val status = localModels[index]
                    LocalSpeechModelRow(
                        status = status,
                        onDownload = {
                            scope.launch {
                                modelManager.download(status.spec.id)
                            }
                        },
                        onRequestDelete = { pendingDeleteModel = status }
                    )
                }
            }
            DsSectionFooter(text = stringResource(R.string.voice_settings_section_local_models_subtitle))
        }
    }

    pendingDeleteModel?.let { target ->
        DsConfirmDialog(
            title = stringResource(R.string.voice_settings_model_delete_title),
            message = stringResource(R.string.voice_settings_model_delete_message, target.spec.displayName),
            confirmLabel = stringResource(R.string.voice_settings_model_delete),
            dismissLabel = stringResource(R.string.voice_settings_model_cancel),
            destructive = true,
            onConfirm = {
                pendingDeleteModel = null
                modelManager.delete(target.spec.id)
                modelManager.refresh()
            },
            onDismiss = { pendingDeleteModel = null }
        )
    }
}

@Composable
private fun VoiceExpandableRow(
    title: String,
    value: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    subtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        DsSettingsRow(
            title = title,
            subtitle = subtitle,
            trailingText = value,
            expanded = expanded,
            onClick = onToggle
        )
        DsExpandableContent(expanded = expanded) {
            DsHairlineDivider(modifier = Modifier.padding(horizontal = AgclioDesign.spacing.lg))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = AgclioDesign.spacing.lg,
                        end = AgclioDesign.spacing.lg,
                        top = AgclioDesign.spacing.md,
                        bottom = AgclioDesign.spacing.lg
                    ),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                content = content
            )
        }
    }
}

private fun voiceEndpointSummary(
    baseUrl: String,
    hasApiKey: Boolean,
    configuredLabel: String,
    notConfiguredLabel: String
): String {
    if (!hasApiKey) return notConfiguredLabel
    val host = baseUrl.trim()
        .removePrefix("https://")
        .removePrefix("http://")
        .removePrefix("wss://")
        .removePrefix("ws://")
        .substringBefore("/")
        .trim()
    return host.ifBlank { configuredLabel }
}

@Composable
private fun VoiceUrlField(
    value: String,
    label: String,
    placeholder: String,
    onCommit: (String) -> Unit
) {
    var draft by remember { mutableStateOf(value) }
    LaunchedEffect(value) {
        if (value != draft.trim()) {
            draft = value
        }
    }
    DsTextField(
        value = draft,
        onValueChange = { next ->
            draft = next
            onCommit(next)
        },
        label = label,
        placeholder = placeholder,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Uri,
            imeAction = ImeAction.Next
        )
    )
}

@Composable
private fun VoiceApiKeyField(
    slot: VoiceCredentialSlot,
    onHasKeyChange: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    val profile by VoicePreferences.settings.collectAsStateWithLifecycle()
    var apiKey by remember(context, slot, profile.endpointFor(slot)) { mutableStateOf(VoicePreferences.getApiKey(context, slot)) }
    DsPasswordField(
        value = apiKey,
        onValueChange = { next ->
            apiKey = next
            if (runCatching { VoicePreferences.setApiKey(context, slot, next) }.isFailure) {
                apiKey = VoicePreferences.getApiKey(context, slot)
            }
            onHasKeyChange(apiKey.isNotBlank())
        },
        label = stringResource(R.string.voice_settings_api_key),
        showDescription = stringResource(R.string.voice_settings_api_key_show),
        hideDescription = stringResource(R.string.voice_settings_api_key_hide),
        supportingText = stringResource(
            if (apiKey.isNotBlank()) R.string.voice_settings_api_key_saved
            else R.string.voice_settings_api_key_unset
        )
    )
}

@Composable
private fun LocalSpeechModelRow(
    status: LocalSpeechModelStatus,
    onDownload: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val spec = status.spec
    val metaLine = buildString {
        append(spec.role)
        if (spec.languages.isNotBlank()) {
            append(" · ")
            append(spec.languages)
        }
        append(" · ")
        append(
            when {
                status.isDownloading -> stringResource(
                    R.string.voice_settings_model_downloading,
                    (status.progress.coerceIn(0f, 1f) * 100f).roundToInt()
                )
                status.isInstalled -> stringResource(
                    R.string.voice_settings_model_installed_size,
                    formatVoiceBytes(status.installedBytes)
                )
                else -> stringResource(R.string.voice_settings_model_approx_size, spec.approxSizeMb)
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = spec.displayName,
                    style = AgclioDesign.typography.rowTitle,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = metaLine,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(AgclioDesign.spacing.sm))
            DsButton(
                text = stringResource(if (status.isInstalled) R.string.voice_settings_model_delete else R.string.voice_settings_model_download),
                onClick = if (status.isInstalled) onRequestDelete else onDownload,
                kind = if (status.isInstalled) DsButtonKind.TEXT else DsButtonKind.SECONDARY,
                contentColor = if (status.isInstalled) AppColors.danger else null,
                enabled = !status.isDownloading,
                loading = status.isDownloading,
                size = DsButtonSize.COMPACT
            )
        }
        if (status.isDownloading) {
            Spacer(Modifier.height(AgclioDesign.spacing.xxs))
            LinearProgressIndicator(
                progress = { status.progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
            )
        }
        val errorText = status.error
        if (!errorText.isNullOrBlank()) {
            Text(
                text = stringResource(R.string.voice_settings_model_download_failed, errorText),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun choiceOptionsWithCurrent(
    presets: List<String>,
    current: String
): List<DsSegmentOption<String>> {
    val values = if (current.isNotBlank() && current !in presets) {
        listOf(current) + presets
    } else {
        presets
    }
    return values.map { DsSegmentOption(it, it) }
}

private fun formatVoiceBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.US, "%.2f GB", mb / 1024.0)
    } else if (mb >= 10.0) {
        String.format(Locale.US, "%.0f MB", mb)
    } else {
        String.format(Locale.US, "%.1f MB", mb)
    }
}
