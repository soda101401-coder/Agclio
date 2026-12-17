package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.core.voice.SttProviderKind
import ai.antigem.core.voice.VoicePreferences
import ai.antigem.core.voice.VoiceSettings
import ai.antigem.data.local.LocalVoiceServerManager
import ai.antigem.data.local.LocalVoiceServerPhase
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSwitch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

@Composable
internal fun VoiceLocalServerCard(settings: VoiceSettings, cardBg: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by LocalVoiceServerManager.state.collectAsStateWithLifecycle()
    val runtimeId = state.runtimeId
    var useMirror by rememberSaveable { mutableStateOf(false) }
    var deleteRuntimeId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        LocalVoiceServerManager.check(context)
    }

    val isActiveEndpoint = settings.dictationProvider == SttProviderKind.OPENAI_COMPATIBLE &&
        settings.dictationBaseUrl.trimEnd('/') == LocalVoiceServerManager.DEFAULT_ENDPOINT.trimEnd('/')

    fun applyAsDictation() {
        if (runtimeId == null || !LocalVoiceServerManager.isSelected(context, runtimeId)) return
        VoicePreferences.update(context) {
            it.copy(
                dictationProvider = SttProviderKind.OPENAI_COMPATIBLE,
                dictationBaseUrl = LocalVoiceServerManager.DEFAULT_ENDPOINT,
                dictationModel = LocalVoiceServerManager.MODEL_ID,
                voiceModeSttProvider = SttProviderKind.OPENAI_COMPATIBLE,
                voiceModeSttBaseUrl = LocalVoiceServerManager.DEFAULT_ENDPOINT,
                voiceModeSttModel = LocalVoiceServerManager.MODEL_ID
            )
        }
    }

    val subtitle = when (state.phase) {
        LocalVoiceServerPhase.IDLE, LocalVoiceServerPhase.CHECKING ->
            stringResource(R.string.voice_local_srv_checking)
        LocalVoiceServerPhase.NOT_INSTALLED ->
            if (state.reusedDshEngine) stringResource(R.string.voice_local_srv_not_installed_reuse_dsh)
            else stringResource(R.string.voice_local_srv_not_installed)
        LocalVoiceServerPhase.INSTALLING ->
            if (state.progress != null) stringResource(R.string.voice_local_srv_downloading, state.detail, state.progress!!)
            else state.detail.ifBlank { stringResource(R.string.voice_local_srv_installing) }
        LocalVoiceServerPhase.STOPPED -> stringResource(R.string.voice_local_srv_stopped)
        LocalVoiceServerPhase.STARTING -> stringResource(R.string.voice_local_srv_starting)
        LocalVoiceServerPhase.RUNNING ->
            if (state.reusedDshEngine) stringResource(R.string.voice_local_srv_running_reuse_dsh, state.endpoint)
            else stringResource(R.string.voice_local_srv_running, state.endpoint)
        LocalVoiceServerPhase.ERROR -> state.detail.ifBlank { stringResource(R.string.voice_error) }
    }

    val rows = buildList<@Composable () -> Unit> {
        add {
            DsSettingsRow(
                title = stringResource(R.string.voice_local_srv_title),
                subtitle = subtitle,
                trailing = {
                    when (state.phase) {
                        LocalVoiceServerPhase.NOT_INSTALLED, LocalVoiceServerPhase.ERROR -> {
                            DsButton(
                                text = stringResource(R.string.voice_local_srv_install),
                                onClick = {
                                    scope.launch {
                                        if (runtimeId != null && LocalVoiceServerManager.installAndStart(context, useMirror, runtimeId).isSuccess) {
                                            applyAsDictation()
                                        }
                                    }
                                },
                                kind = DsButtonKind.PRIMARY,
                                size = DsButtonSize.COMPACT
                            )
                        }
                        LocalVoiceServerPhase.STOPPED -> {
                            DsButton(
                                text = stringResource(R.string.voice_local_srv_start),
                                onClick = { scope.launch { runtimeId?.let { LocalVoiceServerManager.start(context, it) } } },
                                kind = DsButtonKind.SECONDARY,
                                size = DsButtonSize.COMPACT
                            )
                        }
                        LocalVoiceServerPhase.RUNNING -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!isActiveEndpoint) {
                                    DsButton(
                                        text = stringResource(R.string.voice_local_srv_use),
                                        onClick = ::applyAsDictation,
                                        kind = DsButtonKind.PRIMARY,
                                        size = DsButtonSize.COMPACT
                                    )
                                }
                                DsButton(
                                    text = stringResource(R.string.voice_local_srv_stop),
                                    onClick = { scope.launch { runtimeId?.let { LocalVoiceServerManager.stop(context, it) } } },
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT
                                )
                            }
                        }
                        else -> Unit
                    }
                }
            )
        }
        if (state.phase == LocalVoiceServerPhase.NOT_INSTALLED || state.phase == LocalVoiceServerPhase.ERROR) {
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
        if (state.hasModel && state.phase != LocalVoiceServerPhase.INSTALLING && state.phase != LocalVoiceServerPhase.STARTING) {
            add {
                DsSettingsRow(
                    title = stringResource(R.string.voice_local_srv_remove_model),
                    subtitle = stringResource(R.string.voice_local_srv_remove_model_desc),
                    onClick = { deleteRuntimeId = runtimeId }
                )
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(title = stringResource(R.string.voice_local_srv_section))
        DsSettingsGroup(count = rows.size, containerColor = cardBg) { index -> rows[index]() }
        DsSectionFooter(text = stringResource(R.string.voice_local_srv_footer))
    }

    deleteRuntimeId?.let { targetRuntimeId ->
        DsConfirmDialog(
            title = stringResource(R.string.voice_local_srv_remove_title),
            message = stringResource(R.string.voice_local_srv_remove_message),
            confirmLabel = stringResource(R.string.voice_settings_model_delete),
            dismissLabel = stringResource(R.string.voice_settings_model_cancel),
            destructive = true,
            onConfirm = {
                deleteRuntimeId = null
                scope.launch { LocalVoiceServerManager.uninstallModel(context, targetRuntimeId) }
            },
            onDismiss = { deleteRuntimeId = null }
        )
    }
}
