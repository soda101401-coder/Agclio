package com.agclio.ui.settings

import android.content.Context
import com.agclio.core.resources.R
import com.agclio.core.voice.SttProviderKind
import com.agclio.core.voice.TtsProviderKind
import com.agclio.core.voice.VoicePreferences
import com.agclio.core.voice.VoiceReadAloudController
import com.agclio.core.voice.VoiceSettings
import com.agclio.data.local.AppVoiceModels
import com.agclio.data.local.LocalVoiceInstallTarget
import com.agclio.data.local.LocalVoiceModelPhase
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsConfirmDialog
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSelectionSheet
import com.agclio.ui.designsystem.DsSettingsGroup
import com.agclio.ui.designsystem.DsSettingsRow
import com.agclio.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
internal fun VoiceLocalModelCard(settings: VoiceSettings, cardBg: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by AppVoiceModels.state.collectAsStateWithLifecycle()
    val previewReader = remember(context, scope) { VoiceReadAloudController(context, scope) }
    val previewState by previewReader.state.collectAsStateWithLifecycle()
    DisposableEffect(previewReader) { onDispose { previewReader.release() } }
    var useMirror by rememberSaveable { mutableStateOf(false) }
    var remove by remember { mutableStateOf<LocalVoiceInstallTarget?>(null) }
    var pickVoice by remember { mutableStateOf(false) }
    var requestRejected by remember { mutableStateOf<LocalVoiceInstallTarget?>(null) }
    LaunchedEffect(Unit) { AppVoiceModels.check(context) }

    val zh = Locale.getDefault().language == "zh"
    val busy = state.phase == LocalVoiceModelPhase.INSTALLING
    val targets = listOf(LocalVoiceInstallTarget.STT, LocalVoiceInstallTarget.TTS_V10, LocalVoiceInstallTarget.TTS)
    val availableVoices = remember(state.hasTtsV10, state.hasTtsV11) { AppVoiceModels.availableTtsVoices(state) }
    val effectiveVoice = remember(settings.localTtsVoice, availableVoices) {
        settings.localTtsVoice.takeIf { it in availableVoices } ?: availableVoices.firstOrNull().orEmpty()
    }
    val rows = buildList<@Composable () -> Unit> {
        for (target in targets) add {
            val stt = target == LocalVoiceInstallTarget.STT
            val v10 = target == LocalVoiceInstallTarget.TTS_V10
            val installed = when (target) {
                LocalVoiceInstallTarget.STT -> state.hasModel
                LocalVoiceInstallTarget.TTS_V10 -> state.hasTtsV10
                LocalVoiceInstallTarget.TTS -> state.hasTtsV11
            }
            val selected = if (stt) settings.dictationProvider == SttProviderKind.APP_LOCAL
                else settings.ttsProvider == TtsProviderKind.APP_LOCAL &&
                    (if (v10) effectiveVoice in AppVoiceModels.KOKORO_V10_VOICES else effectiveVoice in AppVoiceModels.KOKORO_VOICES)
            val installing = busy && state.activeTarget == target
            val subtitle = when {
                installing -> null
                state.phase == LocalVoiceModelPhase.ERROR && state.activeTarget == target ->
                    state.detail.ifBlank { stringResource(R.string.voice_error) }
                requestRejected == target -> stringResource(R.string.voice_local_install_rejected)
                state.phase == LocalVoiceModelPhase.IDLE || state.phase == LocalVoiceModelPhase.CHECKING ->
                    stringResource(R.string.voice_local_srv_checking)
                installed && selected -> stringResource(R.string.voice_local_model_active)
                installed -> stringResource(R.string.voice_local_model_ready)
                stt -> stringResource(R.string.voice_local_srv_not_installed)
                v10 -> stringResource(R.string.voice_local_tts_v10_not_installed)
                else -> stringResource(R.string.voice_local_tts_not_installed)
            }
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = stringResource(when (target) {
                        LocalVoiceInstallTarget.STT -> R.string.voice_local_srv_title
                        LocalVoiceInstallTarget.TTS_V10 -> R.string.voice_local_tts_v10_title
                        LocalVoiceInstallTarget.TTS -> R.string.voice_local_tts_title
                    }),
                    subtitle = subtitle,
                    trailing = {
                        when {
                            installing -> DsButton(
                                text = stringResource(R.string.voice_settings_model_cancel),
                                onClick = { AppVoiceModels.cancelInstall() },
                                kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT
                            )
                            busy || state.phase == LocalVoiceModelPhase.IDLE || state.phase == LocalVoiceModelPhase.CHECKING -> Unit
                            !installed -> DsButton(
                                text = stringResource(if (stt) R.string.voice_local_srv_install else R.string.voice_local_tts_install),
                                onClick = {
                                    requestRejected = null
                                    val accepted = AppVoiceModels.requestInstall(context, useMirror, target) { app ->
                                        applyLocalVoicePreferences(app, target, settings)
                                    }
                                    if (!accepted) requestRejected = target
                                },
                                kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT
                            )
                            !selected -> DsButton(
                                text = stringResource(if (stt) R.string.voice_local_srv_use else R.string.voice_local_tts_use),
                                onClick = { applyLocalVoicePreferences(context, target) },
                                kind = DsButtonKind.SECONDARY, size = DsButtonSize.COMPACT
                            )
                        }
                    }
                )
                if (installing) ComponentTransferProgress(
                    label = state.detail.ifBlank { stringResource(R.string.voice_local_srv_installing) },
                    downloaded = state.downloadedBytes,
                    total = state.totalBytes,
                    progress = state.progress?.let { (it / 100f).coerceIn(0f, 1f) },
                    processingLabel = state.detail.takeIf { state.progress == null },
                    modifier = Modifier.padding(start = AgclioDesign.spacing.lg,
                        end = AgclioDesign.spacing.lg, bottom = AgclioDesign.spacing.md)
                )
            }
        }
        if (!state.hasModel || !state.hasTtsV10 || !state.hasTtsV11) add {
            DsSettingsRow(title = stringResource(R.string.voice_local_srv_mirror),
                subtitle = stringResource(R.string.voice_local_srv_mirror_desc),
                trailing = { DsSwitch(checked = useMirror, onCheckedChange = { useMirror = it }) })
        }
        if (state.hasTtsModel && !busy) add {
            DsSettingsRow(title = stringResource(R.string.voice_local_tts_voice),
                trailingText = AppVoiceModels.voiceLabel(effectiveVoice, zh), showChevron = true, onClick = { pickVoice = true })
        }
        if (state.hasTtsModel && !busy && effectiveVoice.isNotBlank()) add {
            val previewing = previewState.isSpeaking && previewState.speakingMessageId == "local-voice-preview"
            DsSettingsRow(
                title = stringResource(R.string.voice_local_tts_preview),
                subtitle = previewState.error ?: AppVoiceModels.voiceSubtitle(effectiveVoice, zh),
                trailing = {
                    DsButton(
                        text = stringResource(if (previewing) R.string.voice_local_tts_preview_stop else R.string.voice_local_tts_preview_play),
                        onClick = {
                            previewReader.toggleLocalVoicePreview(
                                voice = effectiveVoice,
                                sampleText = AppVoiceModels.previewSampleText(effectiveVoice, zh),
                                speed = settings.ttsSpeed,
                            )
                        },
                        kind = DsButtonKind.SECONDARY,
                        size = DsButtonSize.COMPACT,
                    )
                }
            )
        }
        if (state.hasModel && !busy) add {
            DsSettingsRow(title = stringResource(R.string.voice_local_srv_remove_model),
                subtitle = stringResource(R.string.voice_local_srv_remove_model_desc),
                onClick = { remove = LocalVoiceInstallTarget.STT })
        }
        if (state.hasTtsV10 && !busy) add {
            DsSettingsRow(title = stringResource(R.string.voice_local_tts_v10_remove_model),
                subtitle = stringResource(R.string.voice_local_tts_v10_remove_model_desc),
                onClick = { remove = LocalVoiceInstallTarget.TTS_V10 })
        }
        if (state.hasTtsV11 && !busy) add {
            DsSettingsRow(title = stringResource(R.string.voice_local_tts_remove_model),
                subtitle = stringResource(R.string.voice_local_tts_remove_model_desc),
                onClick = { remove = LocalVoiceInstallTarget.TTS })
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(title = stringResource(R.string.voice_local_srv_section))
        DsSettingsGroup(count = rows.size, containerColor = cardBg) { index -> rows[index]() }
        DsSectionFooter(text = stringResource(R.string.voice_local_srv_footer))
    }
    if (pickVoice) DsSelectionSheet(
        title = stringResource(R.string.voice_local_tts_voice),
        items = availableVoices,
        selectedItem = effectiveVoice,
        itemLabel = { AppVoiceModels.voiceLabel(it, zh) },
        itemSubtitle = { AppVoiceModels.voiceSubtitle(it, zh) },
        itemBadge = { AppVoiceModels.voiceBadge(it, zh) },
        onSelect = { voice -> VoicePreferences.update(context) { it.copy(localTtsVoice = voice) }; pickVoice = false },
        onDismiss = { pickVoice = false },
        searchPlaceholder = stringResource(R.string.voice_local_tts_search),
        clearSearchDescription = stringResource(R.string.voice_local_tts_clear_search),
        emptyTitle = stringResource(R.string.voice_local_tts_no_match),
        searchPredicate = { id, q ->
            id.contains(q, ignoreCase = true) ||
                AppVoiceModels.voiceLabel(id, zh).contains(q, ignoreCase = true) ||
                (AppVoiceModels.voiceSubtitle(id, zh)?.contains(q, ignoreCase = true) == true)
        },
    )
    remove?.let { target ->
        val titleRes = when (target) {
            LocalVoiceInstallTarget.STT -> R.string.voice_local_srv_remove_title
            LocalVoiceInstallTarget.TTS_V10 -> R.string.voice_local_tts_v10_remove_title
            LocalVoiceInstallTarget.TTS -> R.string.voice_local_tts_remove_title
        }
        val msgRes = when (target) {
            LocalVoiceInstallTarget.STT -> R.string.voice_local_srv_remove_message
            LocalVoiceInstallTarget.TTS_V10 -> R.string.voice_local_tts_v10_remove_message
            LocalVoiceInstallTarget.TTS -> R.string.voice_local_tts_remove_message
        }
        DsConfirmDialog(
            title = stringResource(titleRes),
            message = stringResource(msgRes),
            confirmLabel = stringResource(R.string.voice_settings_model_delete),
            dismissLabel = stringResource(R.string.voice_settings_model_cancel),
            destructive = true,
            onConfirm = { remove = null; previewReader.stop(); scope.launch { AppVoiceModels.remove(context, target) } },
            onDismiss = { remove = null }
        )
    }
}

private fun applyLocalVoicePreferences(context: Context, target: LocalVoiceInstallTarget, expected: VoiceSettings? = null) {
    VoicePreferences.update(context) { current ->
        when (target) {
            LocalVoiceInstallTarget.STT -> {
                if (expected != null && (current.dictationProvider != expected.dictationProvider ||
                        current.voiceModeSttProvider != expected.voiceModeSttProvider ||
                        current.dictationBaseUrl != expected.dictationBaseUrl ||
                        current.voiceModeSttBaseUrl != expected.voiceModeSttBaseUrl ||
                        current.dictationModel != expected.dictationModel ||
                        current.voiceModeSttModel != expected.voiceModeSttModel)) return@update current
                current.copy(dictationProvider = SttProviderKind.APP_LOCAL,
                    voiceModeSttProvider = SttProviderKind.APP_LOCAL)
            }
            LocalVoiceInstallTarget.TTS, LocalVoiceInstallTarget.TTS_V10 -> {
                if (expected != null && (current.ttsProvider != expected.ttsProvider ||
                        current.ttsBaseUrl != expected.ttsBaseUrl ||
                        current.ttsModel != expected.ttsModel)) return@update current
                val validVoices = if (target == LocalVoiceInstallTarget.TTS_V10) AppVoiceModels.KOKORO_V10_VOICES else AppVoiceModels.KOKORO_VOICES
                val nextVoice = current.localTtsVoice.takeIf { it in validVoices }
                    ?: if (target == LocalVoiceInstallTarget.TTS_V10) AppVoiceModels.DEFAULT_TTS_V10_VOICE else AppVoiceModels.DEFAULT_TTS_VOICE
                current.copy(ttsProvider = TtsProviderKind.APP_LOCAL, localTtsVoice = nextVoice)
            }
        }
    }
}
