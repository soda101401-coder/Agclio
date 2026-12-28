package ai.antigem.ui.settings

import android.content.Context
import ai.antigem.core.resources.R
import ai.antigem.core.voice.SttProviderKind
import ai.antigem.core.voice.TtsProviderKind
import ai.antigem.core.voice.VoicePreferences
import ai.antigem.core.voice.VoiceSettings
import ai.antigem.data.local.AppVoiceModels
import ai.antigem.data.local.LocalVoiceInstallTarget
import ai.antigem.data.local.LocalVoiceModelPhase
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSelectionSheet
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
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

@Composable
internal fun VoiceLocalModelCard(settings: VoiceSettings, cardBg: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by AppVoiceModels.state.collectAsStateWithLifecycle()
    var useMirror by rememberSaveable { mutableStateOf(false) }
    var remove by remember { mutableStateOf<LocalVoiceInstallTarget?>(null) }
    var pickVoice by remember { mutableStateOf(false) }
    var requestRejected by remember { mutableStateOf<LocalVoiceInstallTarget?>(null) }
    LaunchedEffect(Unit) { AppVoiceModels.check(context) }

    val busy = state.phase == LocalVoiceModelPhase.INSTALLING
    val targets = listOf(LocalVoiceInstallTarget.STT, LocalVoiceInstallTarget.TTS)
    val rows = buildList<@Composable () -> Unit> {
        for (target in targets) add {
            val stt = target == LocalVoiceInstallTarget.STT
            val installed = if (stt) state.hasModel else state.hasTtsModel
            val selected = if (stt) settings.dictationProvider == SttProviderKind.APP_LOCAL
                else settings.ttsProvider == TtsProviderKind.APP_LOCAL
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
                else -> stringResource(R.string.voice_local_tts_not_installed)
            }
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = stringResource(if (stt) R.string.voice_local_srv_title else R.string.voice_local_tts_title),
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
        if (!state.hasModel || !state.hasTtsModel) add {
            DsSettingsRow(title = stringResource(R.string.voice_local_srv_mirror),
                subtitle = stringResource(R.string.voice_local_srv_mirror_desc),
                trailing = { DsSwitch(checked = useMirror, onCheckedChange = { useMirror = it }) })
        }
        if (state.hasTtsModel && !busy) add {
            DsSettingsRow(title = stringResource(R.string.voice_local_tts_voice),
                trailingText = settings.localTtsVoice, showChevron = true, onClick = { pickVoice = true })
        }
        if (state.hasModel && !busy) add {
            DsSettingsRow(title = stringResource(R.string.voice_local_srv_remove_model),
                subtitle = stringResource(R.string.voice_local_srv_remove_model_desc),
                onClick = { remove = LocalVoiceInstallTarget.STT })
        }
        if (state.hasTtsModel && !busy) add {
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
        items = AppVoiceModels.KOKORO_VOICES,
        selectedItem = settings.localTtsVoice,
        itemLabel = { it },
        onSelect = { voice -> VoicePreferences.update(context) { it.copy(localTtsVoice = voice) }; pickVoice = false },
        onDismiss = { pickVoice = false },
        searchPlaceholder = stringResource(R.string.voice_local_tts_search),
        clearSearchDescription = stringResource(R.string.voice_local_tts_clear_search),
        emptyTitle = stringResource(R.string.voice_local_tts_no_match),
    )
    remove?.let { target ->
        val stt = target == LocalVoiceInstallTarget.STT
        DsConfirmDialog(
            title = stringResource(if (stt) R.string.voice_local_srv_remove_title else R.string.voice_local_tts_remove_title),
            message = stringResource(if (stt) R.string.voice_local_srv_remove_message else R.string.voice_local_tts_remove_message),
            confirmLabel = stringResource(R.string.voice_settings_model_delete),
            dismissLabel = stringResource(R.string.voice_settings_model_cancel),
            destructive = true,
            onConfirm = { remove = null; scope.launch { AppVoiceModels.remove(context, target) } },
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
            LocalVoiceInstallTarget.TTS -> {
                if (expected != null && (current.ttsProvider != expected.ttsProvider ||
                        current.ttsBaseUrl != expected.ttsBaseUrl ||
                        current.ttsModel != expected.ttsModel)) return@update current
                current.copy(ttsProvider = TtsProviderKind.APP_LOCAL)
            }
        }
    }
}
