package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.core.voice.AgyVoiceClient
import ai.antigem.core.voice.SttProviderKind
import ai.antigem.core.voice.TtsProviderKind
import ai.antigem.core.voice.VoiceModeEngine
import ai.antigem.core.voice.VoicePreferences
import ai.antigem.core.voice.VoiceSettings
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSlider
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
                        imageVector = Icons.Outlined.GraphicEq,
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
                    TextButton(
                        onClick = { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                    ) {
                        Icon(Icons.Outlined.Mic, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(stringResource(R.string.voice_settings_grant_mic))
                    }
                }

                DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm))

                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_dictation_enable),
                    subtitle = stringResource(R.string.voice_settings_dictation_enable_desc),
                    checked = settings.dictationEnabled,
                    onCheckedChange = { enabled ->
                        VoicePreferences.update(context) { it.copy(dictationEnabled = enabled) }
                    }
                )

                DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm))

                DsTextField(
                    label = stringResource(R.string.voice_settings_language),
                    value = settings.dictationLanguage,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = stringResource(R.string.voice_settings_language_placeholder),
                    onValueChange = { v -> VoicePreferences.update(context) { it.copy(dictationLanguage = v) } }
                )

                DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm))

                Text(
                    text = stringResource(R.string.voice_settings_agy_voice_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = c.onSurface
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.voice_settings_agy_voice_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = c.onSurfaceVariant
                )
                Spacer(Modifier.height(AgclioDesign.spacing.xs))
                DsAdaptiveSlidingSelector(
                    options = agyVoiceOptions.take(5),
                    selected = agyVoiceSelected,
                    onSelect = { chosen -> VoicePreferences.update(context) { it.copy(agyVoiceName = chosen) } },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(AgclioDesign.spacing.xs))
                DsAdaptiveSlidingSelector(
                    options = agyVoiceOptions.drop(5),
                    selected = agyVoiceSelected,
                    onSelect = { chosen -> VoicePreferences.update(context) { it.copy(agyVoiceName = chosen) } },
                    modifier = Modifier.fillMaxWidth()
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
                        imageVector = Icons.Outlined.RecordVoiceOver,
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
                val speedValueLabel = stringResource(
                    R.string.voice_settings_tts_speed,
                    (settings.ttsSpeed * 100f).roundToInt() / 100f
                )
                DsSlider(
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

                DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.xs))

                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_speakable_code_filter),
                    subtitle = stringResource(R.string.voice_settings_speakable_code_filter_desc),
                    checked = settings.speakableCodeFilterEnabled,
                    onCheckedChange = { checked ->
                        VoicePreferences.update(context) { it.copy(speakableCodeFilterEnabled = checked) }
                    }
                )
                DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm))
                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_hardware_aec),
                    subtitle = stringResource(R.string.voice_settings_hardware_aec_desc),
                    checked = settings.hardwareAecEnabled,
                    onCheckedChange = { checked ->
                        VoicePreferences.update(context) { it.copy(hardwareAecEnabled = checked) }
                    }
                )
                DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm))
                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_barge_in),
                    subtitle = stringResource(R.string.voice_settings_barge_in_desc),
                    checked = settings.bargeInEnabled,
                    onCheckedChange = { checked ->
                        VoicePreferences.update(context) { it.copy(bargeInEnabled = checked) }
                    }
                )
                DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm))
                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_auto_send_silence),
                    subtitle = stringResource(R.string.voice_settings_auto_send_silence_desc),
                    checked = settings.autoSendOnSilence,
                    onCheckedChange = { checked ->
                        VoicePreferences.update(context) { it.copy(autoSendOnSilence = checked) }
                    }
                )
                DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm))
                VoiceSwitchRow(
                    title = stringResource(R.string.voice_settings_concise_prompt),
                    subtitle = stringResource(R.string.voice_settings_concise_prompt_desc),
                    checked = settings.voiceConcisePromptEnabled,
                    onCheckedChange = { checked ->
                        VoicePreferences.update(context) { it.copy(voiceConcisePromptEnabled = checked) }
                    }
                )
                DsHairlineDivider(modifier = Modifier.padding(vertical = AgclioDesign.spacing.sm))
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
        VoiceLocalServerCard(settings, cardBg)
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
        modifier = Modifier.fillMaxWidth(),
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

