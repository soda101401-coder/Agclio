package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.core.voice.AgyVoiceClient
import ai.antigem.core.voice.OpenAiAudioClient
import ai.antigem.core.voice.SttProviderKind
import ai.antigem.core.voice.TtsProviderKind
import ai.antigem.core.voice.VoiceCredentialSlot
import ai.antigem.core.voice.VoiceModeEngine
import ai.antigem.core.voice.VoicePreferences
import ai.antigem.core.voice.VoiceSettings
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt

private val OPENAI_TTS_VOICES = listOf("marin", "cedar", "alloy", "coral", "sage", "verse")
private val OPENAI_REALTIME_MODELS = listOf("gpt-realtime-2.1-mini", "gpt-realtime-2.1")
private val GEMINI_LIVE_MODELS = listOf("models/gemini-3.8-live", "models/gemini-4-live")
private val GEMINI_LIVE_VOICES = listOf("Puck", "Aoede", "Kore", "Charon")

/**
 * Settings → Voice & Speech:
 * By default, switching models automatically connects each agent's native voice capability
 * (AGY native live call, Codex realtime, Claude native dictation, cascaded + local offline fallback).
 * Manual engine overrides and custom API keys live under a collapsed Advanced section.
 */
@Composable
internal fun VoiceSettingsScreen(cardBg: Color) {
    val context = LocalContext.current
    remember(context) { VoicePreferences.init(context) }
    val settings by VoicePreferences.settings.collectAsStateWithLifecycle()

    var expandedSection by rememberSaveable { mutableStateOf<String?>(null) }
    fun toggleSection(id: String) {
        expandedSection = if (expandedSection == id) null else id
    }

    val configuredLabel = stringResource(R.string.agclio_context_ui_configured)
    val notConfiguredLabel = stringResource(R.string.memory_manage_not_configured)
    val autoLabel = stringResource(R.string.voice_settings_language_default)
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
        DsSegmentOption(SttProviderKind.AUTO, stringResource(R.string.voice_settings_provider_auto)),
        DsSegmentOption(SttProviderKind.SYSTEM_OFFLINE, stringResource(R.string.voice_settings_provider_system_offline)),
        DsSegmentOption(SttProviderKind.AGY_NATIVE, stringResource(R.string.voice_engine_agy_native)),
        DsSegmentOption(SttProviderKind.CLAUDE_NATIVE, stringResource(R.string.voice_settings_provider_claude_native)),
        DsSegmentOption(SttProviderKind.OPENAI_COMPATIBLE, stringResource(R.string.voice_settings_provider_openai_compatible))
    )
    val ttsProviderOptions = listOf(
        DsSegmentOption(TtsProviderKind.AUTO, stringResource(R.string.voice_settings_provider_auto)),
        DsSegmentOption(TtsProviderKind.SYSTEM_OFFLINE, stringResource(R.string.voice_settings_provider_system_offline)),
        DsSegmentOption(TtsProviderKind.OPENAI_COMPATIBLE, stringResource(R.string.voice_settings_provider_openai_compatible))
    )
    val voiceModeEngineOptions = listOf(
        DsSegmentOption(VoiceModeEngine.AUTO, stringResource(R.string.voice_engine_auto)),
        DsSegmentOption(VoiceModeEngine.AGENT_CASCADED, stringResource(R.string.voice_engine_cascaded)),
        DsSegmentOption(VoiceModeEngine.AGY_NATIVE, stringResource(R.string.voice_engine_agy_native)),
        DsSegmentOption(VoiceModeEngine.CODEX_NATIVE, stringResource(R.string.voice_engine_codex_native)),
        DsSegmentOption(VoiceModeEngine.OPENAI_REALTIME, stringResource(R.string.voice_engine_openai_realtime)),
        DsSegmentOption(VoiceModeEngine.GEMINI_LIVE, stringResource(R.string.voice_engine_gemini_live))
    )

    val hasManualOverride = settings.voiceModeEngine != VoiceModeEngine.AUTO ||
        settings.dictationProvider != SttProviderKind.AUTO ||
        settings.voiceModeSttProvider != SttProviderKind.AUTO ||
        settings.ttsProvider != TtsProviderKind.AUTO

    val agyVoiceSelected = remember(settings.agyVoiceName) {
        AgyVoiceClient.sanitizeVoiceName(settings.agyVoiceName)
    }
    val agyVoiceOptions = remember {
        VoiceSettings.AGY_OFFICIAL_VOICES.map { DsSegmentOption(it, it) }
    }

    DsSettingsSubPage {
        // 1. Smart Per-Model Voice Routing (Primary, zero manual provider juggling)
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.voice_settings_section_auto_routing))
            val primaryRows = buildList<@Composable () -> Unit> {
                add {
                    DsSettingsRow(
                        title = stringResource(R.string.voice_settings_auto_routing_title),
                        subtitle = stringResource(R.string.voice_settings_auto_routing_summary),
                        trailingText = stringResource(
                            if (hasManualOverride) R.string.voice_settings_auto_routing_custom
                            else R.string.voice_settings_auto_routing_active
                        )
                    )
                }
                if (hasManualOverride) {
                    add {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm)
                        ) {
                            DsButton(
                                text = stringResource(R.string.voice_settings_auto_routing_reset),
                                onClick = {
                                    VoicePreferences.update(context) {
                                        it.copy(
                                            voiceModeEngine = VoiceModeEngine.AUTO,
                                            dictationProvider = SttProviderKind.AUTO,
                                            voiceModeSttProvider = SttProviderKind.AUTO,
                                            ttsProvider = TtsProviderKind.AUTO
                                        )
                                    }
                                },
                                kind = DsButtonKind.Secondary,
                                size = DsButtonSize.Small,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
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
                    VoiceExpandableRow(
                        title = stringResource(R.string.voice_settings_language),
                        value = settings.dictationLanguage.trim().ifEmpty { autoLabel },
                        expanded = expandedSection == "language",
                        onToggle = { toggleSection("language") }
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
                    DsAnchoredChoiceRow(
                        title = stringResource(R.string.voice_settings_agy_voice),
                        options = agyVoiceOptions,
                        selected = agyVoiceSelected,
                        onSelect = { voice ->
                            VoicePreferences.update(context) { it.copy(agyVoiceName = voice) }
                        }
                    )
                }
            }
            DsSettingsGroup(count = primaryRows.size, containerColor = cardBg) { index ->
                primaryRows[index]()
            }
        }

        // 2. Call & Playback Experience
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.voice_settings_section_experience))
            val experienceRows = buildList<@Composable () -> Unit> {
                add {
                    val clampedSpeed = settings.ttsSpeed.coerceIn(0.75f, 2.0f)
                    val speedLabel = stringResource(R.string.voice_settings_tts_speed)
                    VoiceExpandableRow(
                        title = speedLabel,
                        value = stringResource(R.string.voice_settings_tts_speed_value, clampedSpeed),
                        expanded = expandedSection == "tts_speed",
                        onToggle = { toggleSection("tts_speed") }
                    ) {
                        DsSlider(
                            value = clampedSpeed,
                            accessibilityLabel = speedLabel,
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
                add {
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
                add {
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
                add {
                    DsSettingsRow(
                        title = stringResource(R.string.voice_settings_concise_prompt),
                        subtitle = stringResource(R.string.voice_settings_concise_prompt_desc),
                        trailing = {
                            DsSwitch(
                                checked = settings.voiceConcisePromptEnabled,
                                onCheckedChange = { enabled ->
                                    VoicePreferences.update(context) { it.copy(voiceConcisePromptEnabled = enabled) }
                                }
                            )
                        }
                    )
                }
            }
            DsSettingsGroup(count = experienceRows.size, containerColor = cardBg) { index ->
                experienceRows[index]()
            }
        }

        // 3. Advanced: Optional Manual Engine Override & Custom API Keys (collapsed by default)
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(title = stringResource(R.string.voice_settings_section_advanced))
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
            val ttsVoiceOptions = remember(settings.ttsVoice) {
                choiceOptionsWithCurrent(OPENAI_TTS_VOICES, settings.ttsVoice)
            }

            DsSettingsGroup(count = 1, containerColor = cardBg) {
                VoiceExpandableRow(
                    title = stringResource(R.string.voice_settings_advanced_override),
                    subtitle = stringResource(R.string.voice_settings_advanced_override_desc),
                    value = stringResource(
                        if (hasManualOverride) R.string.voice_settings_auto_routing_custom
                        else R.string.voice_settings_auto_routing_active
                    ),
                    expanded = expandedSection == "advanced_override",
                    onToggle = { toggleSection("advanced_override") }
                ) {
                    DsAnchoredChoiceRow(
                        title = stringResource(R.string.voice_settings_engine),
                        options = voiceModeEngineOptions,
                        selected = settings.voiceModeEngine,
                        onSelect = { engine ->
                            VoicePreferences.update(context) { it.copy(voiceModeEngine = engine) }
                        }
                    )
                    DsAnchoredChoiceRow(
                        title = stringResource(R.string.voice_settings_section_dictation),
                        options = sttProviderOptions,
                        selected = settings.dictationProvider,
                        onSelect = { provider ->
                            VoicePreferences.update(context) { it.copy(dictationProvider = provider) }
                        }
                    )
                    if (settings.dictationProvider == SttProviderKind.OPENAI_COMPATIBLE) {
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
                    DsAnchoredChoiceRow(
                        title = stringResource(R.string.voice_settings_section_tts),
                        options = ttsProviderOptions,
                        selected = settings.ttsProvider,
                        onSelect = { provider ->
                            VoicePreferences.update(context) { it.copy(ttsProvider = provider) }
                        }
                    )
                    if (settings.ttsProvider == TtsProviderKind.OPENAI_COMPATIBLE) {
                        DsAnchoredChoiceRow(
                            title = stringResource(R.string.voice_settings_voice),
                            options = ttsVoiceOptions,
                            selected = settings.ttsVoice,
                            onSelect = { voice ->
                                VoicePreferences.update(context) { it.copy(ttsVoice = voice) }
                            }
                        )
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
                    if (settings.voiceModeEngine == VoiceModeEngine.AGENT_CASCADED) {
                        DsAnchoredChoiceRow(
                            title = stringResource(R.string.voice_settings_voice_mode_stt_override),
                            options = sttProviderOptions,
                            selected = settings.voiceModeSttProvider,
                            onSelect = { provider ->
                                VoicePreferences.update(context) { it.copy(voiceModeSttProvider = provider) }
                            }
                        )
                        if (settings.voiceModeSttProvider == SttProviderKind.OPENAI_COMPATIBLE) {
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
                    if (settings.voiceModeEngine == VoiceModeEngine.OPENAI_REALTIME) {
                        DsAnchoredChoiceRow(
                            title = stringResource(R.string.voice_settings_model),
                            options = realtimeModelOptions,
                            selected = settings.realtimeModel,
                            onSelect = { model ->
                                VoicePreferences.update(context) { it.copy(realtimeModel = model) }
                            }
                        )
                        DsAnchoredChoiceRow(
                            title = stringResource(R.string.voice_settings_voice),
                            options = realtimeVoiceOptions,
                            selected = settings.realtimeVoice,
                            onSelect = { voice ->
                                VoicePreferences.update(context) { it.copy(realtimeVoice = voice) }
                            }
                        )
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
                    if (settings.voiceModeEngine == VoiceModeEngine.GEMINI_LIVE) {
                        DsAnchoredChoiceRow(
                            title = stringResource(R.string.voice_settings_model),
                            options = geminiModelOptions,
                            selected = settings.geminiLiveModel,
                            onSelect = { model ->
                                VoicePreferences.update(context) { it.copy(geminiLiveModel = model) }
                            }
                        )
                        DsAnchoredChoiceRow(
                            title = stringResource(R.string.voice_settings_voice),
                            options = geminiVoiceOptions,
                            selected = settings.geminiLiveVoice,
                            onSelect = { voice ->
                                VoicePreferences.update(context) { it.copy(geminiLiveVoice = voice) }
                            }
                        )
                        VoiceApiKeyField(
                            slot = VoiceCredentialSlot.GEMINI_LIVE,
                            onHasKeyChange = { geminiHasKey = it }
                        )
                    }
                    if (settings.voiceModeEngine == VoiceModeEngine.OPENAI_REALTIME ||
                        settings.voiceModeEngine == VoiceModeEngine.GEMINI_LIVE
                    ) {
                        DsSettingsRow(
                            title = stringResource(R.string.voice_settings_live_agent_bridge),
                            subtitle = stringResource(R.string.voice_settings_live_agent_bridge_desc),
                            trailing = {
                                DsSwitch(
                                    checked = settings.liveAgentBridgeEnabled,
                                    onCheckedChange = { enabled ->
                                        VoicePreferences.update(context) { it.copy(liveAgentBridgeEnabled = enabled) }
                                    }
                                )
                            }
                        )
                    }
                    DsTextField(
                        value = settings.dictationPromptHint,
                        onValueChange = { hint ->
                            VoicePreferences.update(context) { it.copy(dictationPromptHint = hint) }
                        },
                        label = stringResource(R.string.voice_settings_prompt_hint),
                        placeholder = stringResource(R.string.voice_settings_prompt_hint_placeholder),
                        supportingText = stringResource(R.string.voice_settings_prompt_hint_supporting),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)
                    )
                    // Keep endpoint summary helpers referenced cleanly without unused warnings.
                    @Suppress("UNUSED_VARIABLE")
                    val summarySnapshot = voiceEndpointSummary(
                        baseUrl = settings.dictationBaseUrl,
                        hasApiKey = dictationHasKey || ttsHasKey || realtimeHasKey || geminiHasKey || voiceModeSttHasKey,
                        configuredLabel = configuredLabel,
                        notConfiguredLabel = notConfiguredLabel
                    )
                    @Suppress("UNUSED_VARIABLE")
                    val endpointTitleRef = endpointRowTitle
                }
            }
            DsSectionFooter(text = stringResource(R.string.voice_settings_section_voice_mode_subtitle))
        }

        VoiceOfflineModels(settings.dictationLanguage, cardBg)
        VoiceLocalServerCard(settings, cardBg)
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
    if (!hasApiKey && !OpenAiAudioClient.isLoopbackUrl(baseUrl)) return notConfiguredLabel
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
