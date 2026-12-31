package com.agclio.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.core.resources.R
import com.agclio.core.voice.*
import com.agclio.data.local.AppVoiceModels
import com.agclio.data.remote.AgyHubClient
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.ui.agents.AgentStatusEntry
import com.agclio.ui.cloud.OnAppResume
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.designsystem.*
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

@Composable
internal fun VoiceSettingsScreen(
    cardBg: Color,
    enabledAgents: Set<AgentKind>,
    agyAuthInfo: StateFlow<AgyHubClient.AgyAuthInfo>,
    agyStatus: AgentStatusEntry?,
    agyUseAcp: Boolean,
) {
    val context = LocalContext.current
    remember(context) { VoicePreferences.init(context) }
    val settings by VoicePreferences.settings.collectAsStateWithLifecycle()
    fun hasMic() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    var micGranted by remember { mutableStateOf(hasMic()) }
    OnAppResume { micGranted = hasMic() }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micGranted = granted
        if (!granted) AppToastHelper.showToast(context.getString(R.string.voice_permission_required), ChatToastType.ERROR)
    }
    var useMirror by rememberSaveable { mutableStateOf(false) }

    SettingsPageBody(verticalSpacing = AgclioDesign.spacing.md) {
        DsSettingsGroup(count = 1, containerColor = cardBg) {
            VoiceToggle(R.string.voice_settings_master_enable, settings.voiceEnabled) { value ->
                VoicePreferences.update(context) { it.copy(voiceEnabled = value) }
            }
        }
        if (settings.voiceEnabled) {
            LaunchedEffect(Unit) { AppVoiceModels.check(context) }
            val previewScope = rememberCoroutineScope()
            val previewReader = remember(context, previewScope) { VoiceReadAloudController(context, previewScope) }
            DisposableEffect(previewReader) { onDispose { previewReader.release() } }
            val native = rememberNativeVoiceStatus(enabledAgents, agyAuthInfo, agyStatus, agyUseAcp)

            DsSectionHeader(stringResource(R.string.voice_input_section))
            DsSettingsGroup(count = if (micGranted) 2 else 3, containerColor = cardBg) { index ->
                when (index) {
                    0 -> VoiceToggle(R.string.voice_settings_dictation_enable, settings.dictationEnabled) { value ->
                        VoicePreferences.update(context) { it.copy(dictationEnabled = value) }
                    }
                    1 -> VoiceInputLanguage(settings.dictationLanguage)
                    else -> DsSettingsRow(
                        title = stringResource(R.string.voice_settings_grant_mic),
                        showChevron = true,
                        onClick = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                    )
                }
            }
            VoiceInputServiceCard(settings, cardBg, native.firstOrNull { it.agent == AgentKind.AGY })
            VoiceLocalModelCard(settings, cardBg, input = true, useMirror = useMirror, onMirrorChange = { useMirror = it }, previewReader = previewReader)
            if (settings.dictationProvider in setOf(SttProviderKind.AUTO, SttProviderKind.SYSTEM_OFFLINE)) {
                VoiceOfflineModels(settings.dictationLanguage, cardBg)
            }

            DsSectionHeader(stringResource(R.string.voice_read_section))
            VoiceReadingServiceCard(settings, cardBg, previewReader)
            DsSettingsGroup(count = 2, containerColor = cardBg) { index ->
                if (index == 0) VoicePlaybackSpeed(settings.ttsSpeed)
                else VoiceToggle(R.string.voice_settings_speakable_code_filter, settings.speakableCodeFilterEnabled) { value ->
                    VoicePreferences.update(context) { it.copy(speakableCodeFilterEnabled = value) }
                }
            }
            VoiceLocalModelCard(settings, cardBg, input = false, useMirror = useMirror, onMirrorChange = { useMirror = it }, previewReader = previewReader)

            DsSectionHeader(stringResource(R.string.voice_call_section))
            VoiceCallSettings(settings, cardBg, native)
        }
    }
}

@Composable
private fun VoiceInputLanguage(language: String) {
    val context = LocalContext.current
    var editing by remember { mutableStateOf(false) }
    DsSettingsRow(
        title = stringResource(R.string.voice_settings_language),
        trailingText = language.ifBlank { stringResource(R.string.voice_ext_mode_auto) },
        showChevron = true,
        onClick = { editing = true },
    )
    if (editing) DsInputDialog(
        title = stringResource(R.string.voice_settings_language),
        initialValue = language,
        confirmLabel = stringResource(android.R.string.ok),
        dismissLabel = stringResource(android.R.string.cancel),
        placeholder = stringResource(R.string.voice_settings_language_placeholder),
        resetValue = "",
        resetLabel = stringResource(R.string.codex_fx_reset),
        onDismiss = { editing = false },
        onConfirm = { value ->
            VoicePreferences.update(context) { it.copy(dictationLanguage = value.trim()) }
            editing = false
        },
    )
}

@Composable
private fun VoicePlaybackSpeed(speed: Float) {
    val context = LocalContext.current
    var draft by remember(speed) { mutableStateOf(speed) }
    Column(Modifier.padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm)) {
        Text(stringResource(R.string.voice_settings_tts_speed) + " · ${(draft * 100f).roundToInt() / 100f}×")
        DsSlider(
            value = draft.coerceIn(0.6f, 2.0f),
            onValueChange = { draft = ((it * 20f).roundToInt() / 20f).coerceIn(0.6f, 2.0f) },
            onValueChangeFinished = { if (draft != speed) VoicePreferences.update(context) { it.copy(ttsSpeed = draft) } },
            valueRange = 0.6f..2.0f,
        )
    }
}

@Composable
internal fun VoiceToggle(titleRes: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    DsSettingsRow(
        title = stringResource(titleRes),
        trailing = { DsSwitch(checked = checked, onCheckedChange = onChange) },
        onClick = { onChange(!checked) },
    )
}
