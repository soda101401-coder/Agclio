package ai.antigem.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import ai.antigem.core.resources.R
import ai.antigem.core.voice.SttProviderKind
import ai.antigem.core.voice.TtsProviderKind
import ai.antigem.core.voice.VoicePreferences
import ai.antigem.core.voice.VoiceSettings
import ai.antigem.data.local.LocalVoiceInstallTarget
import ai.antigem.data.local.LocalVoiceServerManager
import ai.antigem.data.local.LocalVoiceServerPhase
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import android.content.Context
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

@Composable
internal fun VoiceLocalServerCard(settings: VoiceSettings, cardBg: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by LocalVoiceServerManager.state.collectAsStateWithLifecycle()
    val runtimeId = state.runtimeId
    var useMirror by rememberSaveable { mutableStateOf(false) }
    var deleteSttRuntimeId by remember { mutableStateOf<String?>(null) }
    var deleteTtsRuntimeId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        LocalVoiceServerManager.check(context)
    }

    val isActiveSttEndpoint = settings.dictationProvider == SttProviderKind.OPENAI_COMPATIBLE &&
        settings.dictationBaseUrl.trimEnd('/') == LocalVoiceServerManager.DEFAULT_ENDPOINT.trimEnd('/')
    val isActiveTtsEndpoint = settings.ttsProvider == TtsProviderKind.OPENAI_COMPATIBLE &&
        settings.ttsBaseUrl.trimEnd('/') == LocalVoiceServerManager.DEFAULT_ENDPOINT.trimEnd('/')

    fun applyCurrentTarget(target: LocalVoiceInstallTarget) {
        if (runtimeId == null || !LocalVoiceServerManager.isSelected(context, runtimeId)) return
        applyLocalVoicePreferences(context, target)
    }

    val isBusy = state.phase == LocalVoiceServerPhase.INSTALLING || state.phase == LocalVoiceServerPhase.STARTING

    val showServiceActions = runtimeId != null && !isBusy &&
        state.phase != LocalVoiceServerPhase.IDLE && state.phase != LocalVoiceServerPhase.CHECKING

    val sttTransferActive = isBusy && (state.activeTarget == LocalVoiceInstallTarget.STT || state.activeTarget == null)
    val ttsTransferActive = isBusy && state.activeTarget == LocalVoiceInstallTarget.TTS
    val transferProcessingLabel = when {
        state.phase == LocalVoiceServerPhase.STARTING -> stringResource(R.string.voice_local_srv_starting)
        state.phase == LocalVoiceServerPhase.INSTALLING && state.downloadedBytes == null && state.progress == null ->
            state.detail.ifBlank { stringResource(R.string.voice_local_srv_installing) }
        else -> null
    }

    val sttSubtitle = when {
        state.phase == LocalVoiceServerPhase.IDLE || state.phase == LocalVoiceServerPhase.CHECKING ->
            stringResource(R.string.voice_local_srv_checking)
        sttTransferActive -> null
        state.phase == LocalVoiceServerPhase.ERROR ->
            state.detail.ifBlank { stringResource(R.string.voice_error) }
        state.hasModel && !state.hasEngine -> stringResource(R.string.voice_local_engine_missing)
        !state.hasModel ->
            if (state.reusedDshEngine) stringResource(R.string.voice_local_srv_not_installed_reuse_dsh)
            else stringResource(R.string.voice_local_srv_not_installed)
        state.phase == LocalVoiceServerPhase.STOPPED ->
            stringResource(R.string.voice_local_srv_stopped)
        state.phase == LocalVoiceServerPhase.RUNNING ->
            if (state.reusedDshEngine) stringResource(R.string.voice_local_srv_running_reuse_dsh, state.endpoint)
            else stringResource(R.string.voice_local_srv_running, state.endpoint)
        else -> stringResource(R.string.voice_local_srv_not_installed)
    }

    val ttsSubtitle = when {
        state.phase == LocalVoiceServerPhase.IDLE || state.phase == LocalVoiceServerPhase.CHECKING ->
            stringResource(R.string.voice_local_srv_checking)
        ttsTransferActive -> null
        state.phase == LocalVoiceServerPhase.ERROR ->
            state.detail.ifBlank { stringResource(R.string.voice_error) }
        state.hasTtsModel && !state.hasEngine -> stringResource(R.string.voice_local_engine_missing)
        !state.hasTtsModel ->
            if (state.reusedDshEngine || state.hasEngine) stringResource(R.string.voice_local_tts_not_installed_reuse)
            else stringResource(R.string.voice_local_tts_not_installed)
        state.phase == LocalVoiceServerPhase.STOPPED ->
            stringResource(R.string.voice_local_srv_stopped)
        state.phase == LocalVoiceServerPhase.RUNNING ->
            if (isActiveTtsEndpoint) stringResource(R.string.voice_local_tts_active)
            else stringResource(R.string.voice_local_tts_ready)
        else -> stringResource(R.string.voice_local_tts_not_installed)
    }

    val rows = buildList<@Composable () -> Unit> {
        add {
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = stringResource(R.string.voice_local_srv_title),
                    subtitle = sttSubtitle,
                    trailing = {
                        when {
                            !showServiceActions -> Unit
                            !state.hasModel || !state.hasEngine -> {
                                DsButton(
                                    text = stringResource(R.string.voice_local_srv_install),
                                    onClick = {
                                        if (runtimeId != null) {
                                            LocalVoiceServerManager.requestInstall(context, useMirror, runtimeId, LocalVoiceInstallTarget.STT) { app ->
                                                applyLocalVoicePreferences(app, LocalVoiceInstallTarget.STT, settings)
                                            }
                                        }
                                    },
                                    kind = DsButtonKind.PRIMARY,
                                    size = DsButtonSize.COMPACT
                                )
                            }
                            state.phase == LocalVoiceServerPhase.STOPPED || state.phase == LocalVoiceServerPhase.ERROR -> {
                                DsButton(
                                    text = stringResource(R.string.voice_local_srv_start),
                                    onClick = { scope.launch { runtimeId?.let { LocalVoiceServerManager.start(context, it) } } },
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT
                                )
                            }
                            state.phase == LocalVoiceServerPhase.RUNNING && !isActiveSttEndpoint -> {
                                DsButton(
                                    text = stringResource(R.string.voice_local_srv_use),
                                    onClick = { applyCurrentTarget(LocalVoiceInstallTarget.STT) },
                                    kind = DsButtonKind.PRIMARY,
                                    size = DsButtonSize.COMPACT
                                )
                            }
                        }
                    }
                )
                if (sttTransferActive) {
                    ComponentTransferProgress(
                        label = state.detail.ifBlank { stringResource(R.string.voice_local_srv_installing) },
                        downloaded = state.downloadedBytes,
                        total = state.totalBytes,
                        progress = state.progress?.let { (it / 100f).coerceIn(0f, 1f) },
                        processingLabel = transferProcessingLabel,
                        modifier = Modifier.padding(
                            start = AgclioDesign.spacing.lg,
                            end = AgclioDesign.spacing.lg,
                            bottom = AgclioDesign.spacing.md
                        )
                    )
                }
            }
        }
        add {
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = stringResource(R.string.voice_local_tts_title),
                    subtitle = ttsSubtitle,
                    trailing = {
                        when {
                            !showServiceActions -> Unit
                            !state.hasTtsModel || !state.hasEngine -> {
                                DsButton(
                                    text = stringResource(R.string.voice_local_tts_install),
                                    onClick = {
                                        if (runtimeId != null) {
                                            LocalVoiceServerManager.requestInstall(context, useMirror, runtimeId, LocalVoiceInstallTarget.TTS) { app ->
                                                applyLocalVoicePreferences(app, LocalVoiceInstallTarget.TTS, settings)
                                            }
                                        }
                                    },
                                    kind = DsButtonKind.PRIMARY,
                                    size = DsButtonSize.COMPACT
                                )
                            }
                            state.phase == LocalVoiceServerPhase.STOPPED || state.phase == LocalVoiceServerPhase.ERROR -> {
                                DsButton(
                                    text = stringResource(R.string.voice_local_srv_start),
                                    onClick = {
                                        scope.launch {
                                            if (runtimeId != null && LocalVoiceServerManager.start(context, runtimeId).isSuccess) {
                                                applyCurrentTarget(LocalVoiceInstallTarget.TTS)
                                            }
                                        }
                                    },
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT
                                )
                            }
                            state.phase == LocalVoiceServerPhase.RUNNING && !isActiveTtsEndpoint -> {
                                DsButton(
                                    text = stringResource(R.string.voice_local_tts_use),
                                    onClick = { applyCurrentTarget(LocalVoiceInstallTarget.TTS) },
                                    kind = DsButtonKind.PRIMARY,
                                    size = DsButtonSize.COMPACT
                                )
                            }
                        }
                    }
                )
                if (ttsTransferActive) {
                    ComponentTransferProgress(
                        label = state.detail.ifBlank { stringResource(R.string.voice_local_srv_installing) },
                        downloaded = state.downloadedBytes,
                        total = state.totalBytes,
                        progress = state.progress?.let { (it / 100f).coerceIn(0f, 1f) },
                        processingLabel = transferProcessingLabel,
                        modifier = Modifier.padding(
                            start = AgclioDesign.spacing.lg,
                            end = AgclioDesign.spacing.lg,
                            bottom = AgclioDesign.spacing.md
                        )
                    )
                }
            }
        }
        if (showServiceActions && state.phase == LocalVoiceServerPhase.RUNNING) {
            add {
                DsSettingsRow(
                    title = stringResource(R.string.voice_local_srv_stop),
                    icon = DsRoundedIcons.Stop,
                    onClick = { scope.launch { runtimeId?.let { LocalVoiceServerManager.stop(context, it) } } }
                )
            }
        }
        if (runtimeId != null && (!state.hasModel || !state.hasTtsModel)) {
            add {
                DsSettingsRow(
                    title = stringResource(R.string.voice_local_srv_mirror),
                    subtitle = stringResource(R.string.voice_local_srv_mirror_desc),
                    trailing = {
                        DsSwitch(checked = useMirror, onCheckedChange = { useMirror = it })
                    }
                )
            }
        }
        if (state.hasModel && !isBusy) {
            add {
                DsSettingsRow(
                    title = stringResource(R.string.voice_local_srv_remove_model),
                    subtitle = stringResource(R.string.voice_local_srv_remove_model_desc),
                    onClick = { deleteSttRuntimeId = runtimeId }
                )
            }
        }
        if (state.hasTtsModel && !isBusy) {
            add {
                DsSettingsRow(
                    title = stringResource(R.string.voice_local_tts_remove_model),
                    subtitle = stringResource(R.string.voice_local_tts_remove_model_desc),
                    onClick = { deleteTtsRuntimeId = runtimeId }
                )
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(title = stringResource(R.string.voice_local_srv_section))
        DsSettingsGroup(count = rows.size, containerColor = cardBg) { index -> rows[index]() }
        DsSectionFooter(text = stringResource(R.string.voice_local_srv_footer))
    }

    deleteSttRuntimeId?.let { targetRuntimeId ->
        DsConfirmDialog(
            title = stringResource(R.string.voice_local_srv_remove_title),
            message = stringResource(R.string.voice_local_srv_remove_message),
            confirmLabel = stringResource(R.string.voice_settings_model_delete),
            dismissLabel = stringResource(R.string.voice_settings_model_cancel),
            destructive = true,
            onConfirm = {
                deleteSttRuntimeId = null
                scope.launch { LocalVoiceServerManager.uninstallModel(context, targetRuntimeId) }
            },
            onDismiss = { deleteSttRuntimeId = null }
        )
    }

    deleteTtsRuntimeId?.let { targetRuntimeId ->
        DsConfirmDialog(
            title = stringResource(R.string.voice_local_tts_remove_title),
            message = stringResource(R.string.voice_local_tts_remove_message),
            confirmLabel = stringResource(R.string.voice_settings_model_delete),
            dismissLabel = stringResource(R.string.voice_settings_model_cancel),
            destructive = true,
            onConfirm = {
                deleteTtsRuntimeId = null
                scope.launch { LocalVoiceServerManager.uninstallTtsModel(context, targetRuntimeId) }
            },
            onDismiss = { deleteTtsRuntimeId = null }
        )
    }
}


private fun applyLocalVoicePreferences(context: Context, target: LocalVoiceInstallTarget, expected: VoiceSettings? = null) {
    VoicePreferences.update(context) { current ->
        when (target) {
            LocalVoiceInstallTarget.STT -> {
                if (expected != null && (current.dictationProvider != expected.dictationProvider ||
                            current.dictationBaseUrl != expected.dictationBaseUrl ||
                            current.dictationModel != expected.dictationModel ||
                            current.voiceModeSttProvider != expected.voiceModeSttProvider ||
                            current.voiceModeSttBaseUrl != expected.voiceModeSttBaseUrl ||
                            current.voiceModeSttModel != expected.voiceModeSttModel)) return@update current
                current.copy(
                    dictationProvider = SttProviderKind.OPENAI_COMPATIBLE,
                    dictationBaseUrl = LocalVoiceServerManager.DEFAULT_ENDPOINT,
                    dictationModel = LocalVoiceServerManager.MODEL_ID,
                    voiceModeSttProvider = SttProviderKind.OPENAI_COMPATIBLE,
                    voiceModeSttBaseUrl = LocalVoiceServerManager.DEFAULT_ENDPOINT,
                    voiceModeSttModel = LocalVoiceServerManager.MODEL_ID
                )
            }
            LocalVoiceInstallTarget.TTS -> {
                if (expected != null && (current.ttsProvider != expected.ttsProvider ||
                            current.ttsBaseUrl != expected.ttsBaseUrl ||
                            current.ttsModel != expected.ttsModel)) return@update current
                current.copy(
                    ttsProvider = TtsProviderKind.OPENAI_COMPATIBLE,
                    ttsBaseUrl = LocalVoiceServerManager.DEFAULT_ENDPOINT,
                    ttsModel = LocalVoiceServerManager.TTS_MODEL_ID
                )
            }
        }
    }
}
