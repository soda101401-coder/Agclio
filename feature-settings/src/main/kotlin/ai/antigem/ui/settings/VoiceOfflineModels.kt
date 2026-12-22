package ai.antigem.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import ai.antigem.core.resources.R
import ai.antigem.core.voice.LegacySpeechFile
import ai.antigem.core.voice.LegacySpeechFiles
import ai.antigem.core.voice.LocalSpeechModelManager
import ai.antigem.core.voice.OfflineSpeechPack
import ai.antigem.core.voice.SpeechPackPhase
import ai.antigem.core.voice.offlineSpeechLanguage
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun VoiceOfflineModels(language: String, cardBg: Color) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val result by LocalSpeechModelManager.status.collectAsStateWithLifecycle()
    val downloading = result.phase == SpeechPackPhase.DOWNLOADING
    val requested = offlineSpeechLanguage(language) ?: language
    val pack = if (downloading || result.language == requested) result
        else OfflineSpeechPack(requested, SpeechPackPhase.CHECKING)
    val files = remember(context) { LegacySpeechFiles(File(context.filesDir, "voice_models")) }
    var legacy by remember { mutableStateOf<List<LegacySpeechFile>>(emptyList()) }
    var pendingDelete by remember { mutableStateOf<LegacySpeechFile?>(null) }
    var deleting by remember { mutableStateOf<LegacySpeechFile?>(null) }
    var deleteFailed by remember { mutableStateOf(false) }
    LaunchedEffect(files, deleting) {
        val target = deleting
        if (target != null) deleteFailed = withContext(Dispatchers.IO) { !files.delete(target.id) }
        legacy = withContext(Dispatchers.IO) { files.files() }
        deleting = null
    }

    // A scheduled download has no more callbacks. Recheck it on return, not by polling.
    // Re-evaluate a language edit made while a previous download was in progress.
    val changedDuringDownload = downloading && result.language != requested
    LaunchedEffect(lifecycle, language, changedDuringDownload) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(350) // The language is a free-text field.
            LocalSpeechModelManager.check(context, language)
            try {
                awaitCancellation()
            } finally {
                LocalSpeechModelManager.releaseCheck()
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(title = stringResource(R.string.voice_settings_section_local_models))
        val packActive = pack.phase == SpeechPackPhase.DOWNLOADING || pack.phase == SpeechPackPhase.CHECKING
        DsSettingsGroup(count = 1, containerColor = cardBg) {
            Column(Modifier.fillMaxWidth()) {
                DsSettingsRow(
                    title = stringResource(R.string.voice_settings_language),
                    subtitle = if (packActive) null else packDescription(pack),
                    trailing = {
                        if (pack.phase == SpeechPackPhase.AVAILABLE || pack.phase == SpeechPackPhase.UNKNOWN ||
                            pack.phase == SpeechPackPhase.FAILED) {
                            DsButton(
                                text = stringResource(R.string.voice_settings_model_download),
                                onClick = { LocalSpeechModelManager.download(context, language) },
                                kind = DsButtonKind.SECONDARY,
                                size = DsButtonSize.COMPACT
                            )
                        }
                    }
                )
                if (packActive) {
                    val activeLabel = when (pack.phase) {
                        SpeechPackPhase.CHECKING -> stringResource(R.string.voice_pack_checking)
                        else -> stringResource(R.string.voice_pack_requesting)
                    }.let { msg -> if (pack.language.isBlank()) msg else "${pack.language} · $msg" }
                    ComponentTransferProgress(
                        label = activeLabel,
                        progress = if (pack.phase == SpeechPackPhase.DOWNLOADING) {
                            pack.progress?.let { (it / 100f).coerceIn(0f, 1f) }
                        } else null,
                        modifier = Modifier.padding(
                            start = AgclioDesign.spacing.lg,
                            end = AgclioDesign.spacing.lg,
                            bottom = AgclioDesign.spacing.md
                        )
                    )
                }
            }
        }
        DsSectionFooter(text = stringResource(R.string.voice_settings_section_local_models_subtitle))
        if (legacy.isNotEmpty()) {
            DsSectionHeader(title = stringResource(R.string.voice_legacy_files))
            DsSettingsGroup(count = legacy.size, containerColor = cardBg) { index ->
                val file = legacy[index]
                DsSettingsRow(
                    title = file.name,
                    subtitle = Formatter.formatShortFileSize(context, file.bytes),
                    trailing = {
                        DsButton(
                            text = stringResource(R.string.voice_settings_model_delete),
                            onClick = { pendingDelete = file },
                            enabled = deleting == null,
                            kind = DsButtonKind.TEXT,
                            contentColor = AppColors.danger,
                            size = DsButtonSize.COMPACT
                        )
                    }
                )
            }
            DsSectionFooter(text = stringResource(
                if (deleteFailed) R.string.voice_legacy_delete_failed else R.string.voice_legacy_files_hint
            ))
        }
    }

    pendingDelete?.let { target ->
        DsConfirmDialog(
            title = stringResource(R.string.voice_settings_model_delete_title),
            message = stringResource(R.string.voice_settings_model_delete_message, target.name),
            confirmLabel = stringResource(R.string.voice_settings_model_delete),
            dismissLabel = stringResource(R.string.voice_settings_model_cancel),
            destructive = true,
            onConfirm = { pendingDelete = null; deleting = target },
            onDismiss = { pendingDelete = null }
        )
    }
}

@Composable
private fun packDescription(pack: OfflineSpeechPack): String {
    val message = when (pack.phase) {
        SpeechPackPhase.CHECKING -> stringResource(R.string.voice_pack_checking)
        SpeechPackPhase.NO_SERVICE -> stringResource(R.string.voice_pack_no_service)
        SpeechPackPhase.INVALID_LANGUAGE -> stringResource(R.string.voice_pack_invalid_language)
        SpeechPackPhase.UNSUPPORTED -> stringResource(R.string.voice_pack_unsupported)
        SpeechPackPhase.UNKNOWN -> stringResource(R.string.voice_pack_unknown)
        SpeechPackPhase.AVAILABLE -> stringResource(R.string.voice_pack_available)
        SpeechPackPhase.DOWNLOADING -> pack.progress?.let { stringResource(R.string.voice_settings_model_downloading, it) }
            ?: stringResource(R.string.voice_pack_requesting)
        SpeechPackPhase.REQUESTED -> stringResource(R.string.voice_pack_requested)
        SpeechPackPhase.SCHEDULED -> stringResource(R.string.voice_pack_scheduled)
        SpeechPackPhase.READY -> stringResource(R.string.voice_pack_ready)
        SpeechPackPhase.FAILED -> stringResource(R.string.voice_settings_model_download_failed, pack.errorCode.toString())
    }
    return if (pack.language.isBlank()) message else "${pack.language} · $message"
}
