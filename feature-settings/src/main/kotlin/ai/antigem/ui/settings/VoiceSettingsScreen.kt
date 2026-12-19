package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.core.voice.AgyVoiceClient
import ai.antigem.core.voice.SttProviderKind
import ai.antigem.core.voice.TtsProviderKind
import ai.antigem.core.voice.VoiceModeEngine
import ai.antigem.core.voice.VoicePreferences
import ai.antigem.core.voice.VoiceSettings
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsListDivider
import ai.antigem.ui.designsystem.DsScreenTopBar
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedControl
import ai.antigem.ui.designsystem.DsSpacing
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTheme
import ai.antigem.ui.designsystem.DsTypography
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt

@Composable
fun VoiceSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val c = DsTheme.colors
    remember(context) { VoicePreferences.init(context) }
    val settings by VoicePreferences.settings.collectAsStateWithLifecycle()

    // Silently normalize any legacy manual overrides back to per-model automatic routing.
    LaunchedEffect(
        settings.voiceModeEngine,
        settings.dictationProvider,
        settings.voiceModeSttProvider,
        settings.ttsProvider
    ) {
        if (settings.voiceModeEngine != VoiceModeEngine.AUTO ||
            settings.dictationProvider != SttProviderKind.AUTO ||
            settings.voiceModeSttProvider != SttProviderKind.AUTO ||
            settings.ttsProvider != TtsProviderKind.AUTO
        ) {
            VoicePreferences.update(context) {
                it.copy(
                    voiceModeEngine = VoiceModeEngine.AUTO,
                    dictationProvider = SttProviderKind.AUTO,
                    voiceModeSttProvider = SttProviderKind.AUTO,
                    ttsProvider = TtsProviderKind.AUTO
                )
            }
        }
    }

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

    Scaffold(
        containerColor = c.background,
        topBar = {
            DsScreenTopBar(
                title = stringResource(R.string.voice_settings_title),
                onBack = onBack
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DsSpacing.lg)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(DsSpacing.md)
        ) {
            Spacer(Modifier.height(DsSpacing.xs))

            // 1. Automatic per-model voice routing & AGY voice
            DsSectionHeader(stringResource(R.string.voice_settings_section_smart_routing))
            DsGroupedCard {
                Column(modifier = Modifier.padding(DsSpacing.md)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(DsSpacing.sm)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.GraphicEq,
                            contentDescription = null,
                            tint = c.accent,
                            modifier = Modifier.size(20.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.voice_settings_auto_routing_title),
                                style = DsTypography.titleSmall,
                                color = c.textPrimary
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.voice_settings_auto_routing_desc),
                                style = DsTypography.caption,
                                color = c.textSecondary
                            )
                        }
                    }

                    if (!micGranted) {
                        Spacer(Modifier.height(DsSpacing.sm))
                        TextButton(
                            onClick = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                        ) {
                            Icon(Icons.Outlined.Mic, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(stringResource(R.string.voice_settings_grant_mic))
                        }
                    }

                    DsListDivider(modifier = Modifier.padding(vertical = DsSpacing.sm))

                    VoiceSwitchRow(
                        title = stringResource(R.string.voice_settings_dictation_enabled),
                        subtitle = stringResource(R.string.voice_settings_dictation_enabled_desc),
                        checked = settings.dictationEnabled,
                        onCheckedChange = { enabled ->
                            VoicePreferences.update(context) { it.copy(dictationEnabled = enabled) }
                        }
                    )

                    DsListDivider(modifier = Modifier.padding(vertical = DsSpacing.sm))

                    VoiceTextField(
                        label = stringResource(R.string.voice_settings_language_label),
                        value = settings.dictationLanguage,
                        placeholder = stringResource(R.string.voice_settings_language_hint),
                        onValueChange = { v -> VoicePreferences.update(context) { it.copy(dictationLanguage = v) } }
                    )

                    DsListDivider(modifier = Modifier.padding(vertical = DsSpacing.sm))

                    Text(
                        text = stringResource(R.string.voice_settings_agy_voice_label),
                        style = DsTypography.labelLarge,
                        color = c.textPrimary
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.voice_settings_agy_voice_desc),
                        style = DsTypography.caption,
                        color = c.textSecondary
                    )
                    Spacer(Modifier.height(DsSpacing.xs))
                    DsSegmentedControl(
                        options = agyVoiceOptions.take(5),
                        selected = agyVoiceSelected,
                        onSelect = { chosen -> VoicePreferences.update(context) { it.copy(agyVoiceName = chosen) } },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(DsSpacing.xs))
                    DsSegmentedControl(
                        options = agyVoiceOptions.drop(5),
                        selected = agyVoiceSelected,
                        onSelect = { chosen -> VoicePreferences.update(context) { it.copy(agyVoiceName = chosen) } },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // 2. Call & playback experience
            DsSectionHeader(stringResource(R.string.voice_settings_section_experience))
            DsGroupedCard {
                Column(modifier = Modifier.padding(DsSpacing.md)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(DsSpacing.sm)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.RecordVoiceOver,
                            contentDescription = null,
                            tint = c.accent,
                            modifier = Modifier.size(20.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(
                                    R.string.voice_settings_tts_speed,
                                    (settings.ttsSpeed * 100f).roundToInt() / 100f
                                ),
                                style = DsTypography.bodyMedium,
                                color = c.textPrimary
                            )
                        }
                    }
                    val speedValueLabel = stringResource(
                        R.string.voice_settings_tts_speed,
                        (settings.ttsSpeed * 100f).roundToInt() / 100f
                    )
                    Slider(
                        value = settings.ttsSpeed,
                        onValueChange = { speed ->
                            val snapped = (speed * 20f).roundToInt() / 20f
                            VoicePreferences.update(context) { it.copy(ttsSpeed = snapped.coerceIn(0.6f, 2.0f)) }
                        },
                        valueRange = 0.6f..2.0f,
                        modifier = Modifier.semantics {
                            stateDescription = speedValueLabel
                        }
                    )

                    DsListDivider(modifier = Modifier.padding(vertical = DsSpacing.xs))

                    VoiceSwitchRow(
                        title = stringResource(R.string.voice_settings_code_filter),
                        subtitle = stringResource(R.string.voice_settings_code_filter_desc),
                        checked = settings.speakableCodeFilterEnabled,
                        onCheckedChange = { checked ->
                            VoicePreferences.update(context) { it.copy(speakableCodeFilterEnabled = checked) }
                        }
                    )
                    DsListDivider(modifier = Modifier.padding(vertical = DsSpacing.sm))
                    VoiceSwitchRow(
                        title = stringResource(R.string.voice_settings_aec),
                        subtitle = stringResource(R.string.voice_settings_aec_desc),
                        checked = settings.hardwareAecEnabled,
                        onCheckedChange = { checked ->
                            VoicePreferences.update(context) { it.copy(hardwareAecEnabled = checked) }
                        }
                    )
                    DsListDivider(modifier = Modifier.padding(vertical = DsSpacing.sm))
                    VoiceSwitchRow(
                        title = stringResource(R.string.voice_settings_barge_in),
                        subtitle = stringResource(R.string.voice_settings_barge_in_desc),
                        checked = settings.bargeInEnabled,
                        onCheckedChange = { checked ->
                            VoicePreferences.update(context) { it.copy(bargeInEnabled = checked) }
                        }
                    )
                    DsListDivider(modifier = Modifier.padding(vertical = DsSpacing.sm))
                    VoiceSwitchRow(
                        title = stringResource(R.string.voice_settings_auto_send),
                        subtitle = stringResource(R.string.voice_settings_auto_send_desc),
                        checked = settings.autoSendOnSilence,
                        onCheckedChange = { checked ->
                            VoicePreferences.update(context) { it.copy(autoSendOnSilence = checked) }
                        }
                    )
                    DsListDivider(modifier = Modifier.padding(vertical = DsSpacing.sm))
                    VoiceSwitchRow(
                        title = stringResource(R.string.voice_settings_concise_prompt),
                        subtitle = stringResource(R.string.voice_settings_concise_prompt_desc),
                        checked = settings.voiceConcisePromptEnabled,
                        onCheckedChange = { checked ->
                            VoicePreferences.update(context) { it.copy(voiceConcisePromptEnabled = checked) }
                        }
                    )
                }
            }

            // 3. Offline models & local SenseVoice / Kokoro server
            VoiceLocalServerCard(settings = settings)
            VoiceOfflineModels(settings = settings)

            Spacer(Modifier.height(DsSpacing.xl))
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
    val c = DsTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(DsSpacing.md)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = DsTypography.bodyMedium, color = c.textPrimary, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = DsTypography.caption, color = c.textSecondary)
        }
        DsSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun VoiceTextField(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
}
