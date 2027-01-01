package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaPlayer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.agclio.core.video.VideoVoiceoverRecorder
import kotlinx.coroutines.launch
import java.util.Locale
import com.agclio.ui.designsystem.dsBorder
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.video.AzureSpeechTtsClient
import com.agclio.core.video.AzureSpeechTtsConfig
import com.agclio.core.video.OpenAiCompatibleTtsClient
import com.agclio.core.video.OpenAiCompatibleTtsConfig
import com.agclio.core.video.VideoVoiceoverSynthesizer
import com.agclio.core.video.VoiceoverProvider
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight

internal data class VoiceoverSubmitRequest(
    val provider: VoiceoverProvider,
    val script: String,
    val speed: Float,
    // Custom OpenAI-compatible fields
    val customBaseUrl: String,
    val customApiKey: String,
    val customModel: String,
    val customVoice: String,
    val customInstructions: String,
    // Azure Speech fields
    val azureRegion: String,
    val azureApiKey: String,
    val azureVoice: String,
    val azureStyle: String,
    val azurePitchSemitones: Float,
    // Local Kokoro fields
    val localVoice: String,
)

private enum class VoiceoverSheetMode {
    AI_TTS,
    DIRECT_MIC,
}

@Composable
internal fun VideoVoiceoverSheet(
    initialProvider: VoiceoverProvider,
    initialCustomConfig: OpenAiCompatibleTtsConfig,
    initialAzureConfig: AzureSpeechTtsConfig,
    isSynthesizing: Boolean,
    initialScript: String = "",
    currentOutMs: Long = 0L,
    recordedClip: VideoVoiceoverRecorder.RecordedClip?,
    attachmentError: String?,
    onRecordedClip: (VideoVoiceoverRecorder.RecordedClip?) -> Unit,
    onAttachRecordedVoiceover: (VideoVoiceoverRecorder.RecordedClip) -> Unit,
    onSaveCustomConfig: (baseUrl: String, apiKey: String, model: String, voice: String, instructions: String) -> Unit,
    onSaveAzureConfig: (region: String, apiKey: String, voice: String, style: String, pitchSemitones: Float) -> Unit,
    onSynthesize: (VoiceoverSubmitRequest) -> Unit,
    onDismiss: () -> Unit,
) {
    val defaultTab = remember(initialProvider, initialCustomConfig.isConfigured, initialAzureConfig.isConfigured) {
        when (initialProvider) {
            VoiceoverProvider.CUSTOM_OPENAI -> VoiceoverProvider.CUSTOM_OPENAI
            VoiceoverProvider.AZURE -> VoiceoverProvider.AZURE
            VoiceoverProvider.LOCAL_KOKORO -> VoiceoverProvider.LOCAL_KOKORO
            VoiceoverProvider.AUTO -> when {
                initialCustomConfig.isConfigured -> VoiceoverProvider.CUSTOM_OPENAI
                initialAzureConfig.isConfigured -> VoiceoverProvider.AZURE
                else -> VoiceoverProvider.CUSTOM_OPENAI
            }
        }
    }
    var sheetMode by remember { mutableStateOf(if (recordedClip != null) VoiceoverSheetMode.DIRECT_MIC else VoiceoverSheetMode.AI_TTS) }
    var selectedProvider by remember(defaultTab) { mutableStateOf(defaultTab) }

    val context = LocalContext.current
    val micScope = rememberCoroutineScope()
    val recorder = remember(micScope) { VideoVoiceoverRecorder(micScope) }
    val recStatus by recorder.status.collectAsState()
    var micError by remember { mutableStateOf<String?>(null) }
    var isStoppingRecording by remember { mutableStateOf(false) }
    var isAuditioning by remember { mutableStateOf(false) }
    var auditionPlayer by remember { mutableStateOf<MediaPlayer?>(null) }

    val stopAudition: () -> Unit = {
        runCatching { auditionPlayer?.stop() }
        runCatching { auditionPlayer?.release() }
        auditionPlayer = null
        isAuditioning = false
    }

    val startMicRecording: () -> Unit = {
        stopAudition()
        micError = null
        val res = recorder.start(context)
        if (res.isFailure) {
            micError = res.exceptionOrNull()?.message ?: context.getString(R.string.video_vo_start_record_failed)
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startMicRecording()
        } else {
            micError = context.getString(R.string.video_vo_mic_permission_denied)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            stopAudition()
            recorder.cancel()
        }
    }

    // Custom OpenAI-compatible state
    var customBaseUrl by remember(initialCustomConfig.baseUrl) { mutableStateOf(initialCustomConfig.baseUrl) }
    var customApiKey by remember(initialCustomConfig.apiKey) { mutableStateOf(initialCustomConfig.apiKey) }
    var customModel by remember(initialCustomConfig.model) {
        mutableStateOf(initialCustomConfig.model.ifBlank { OpenAiCompatibleTtsConfig.DEFAULT_MODEL })
    }
    var customVoice by remember(initialCustomConfig.voice) {
        mutableStateOf(initialCustomConfig.voice.ifBlank { OpenAiCompatibleTtsConfig.DEFAULT_VOICE })
    }
    var customInstructions by remember(initialCustomConfig.instructions) {
        mutableStateOf(initialCustomConfig.instructions)
    }
    var showCustomConfig by remember(initialCustomConfig.isConfigured) {
        mutableStateOf(!initialCustomConfig.isConfigured)
    }

    // Azure Speech state
    var azureRegion by remember(initialAzureConfig.region) {
        mutableStateOf(initialAzureConfig.region.ifBlank { AzureSpeechTtsConfig.DEFAULT_REGION })
    }
    var azureApiKey by remember(initialAzureConfig.apiKey) { mutableStateOf(initialAzureConfig.apiKey) }
    var azureVoice by remember(initialAzureConfig.voice) {
        mutableStateOf(initialAzureConfig.voice.ifBlank { AzureSpeechTtsConfig.DEFAULT_VOICE })
    }
    var azureStyle by remember(initialAzureConfig.style) { mutableStateOf(initialAzureConfig.style) }
    var azurePitch by remember(initialAzureConfig.pitchSemitones) {
        mutableFloatStateOf(initialAzureConfig.pitchSemitones)
    }
    var showAzureConfig by remember(initialAzureConfig.isConfigured) {
        mutableStateOf(!initialAzureConfig.isConfigured)
    }

    // Local Kokoro state
    var localVoice by remember { mutableStateOf("zf_xiaobei") }

    // Shared script & speed state
    var speed by remember { mutableFloatStateOf(1.05f) }
    var script by remember(initialScript) { mutableStateOf(initialScript) }

    val customReady = customBaseUrl.trim().isNotEmpty()
    val azureReady = azureApiKey.trim().isNotEmpty() && azureRegion.trim().isNotEmpty()
    val canSynthesize = when (selectedProvider) {
        VoiceoverProvider.CUSTOM_OPENAI -> customReady
        VoiceoverProvider.AZURE -> azureReady
        VoiceoverProvider.LOCAL_KOKORO, VoiceoverProvider.AUTO -> true
    }
    val charCount = script.trim().length

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        dismissible = !isSynthesizing && !recStatus.isRecording && !isStoppingRecording,
    ) { dismiss ->
        SheetHeader(
            title = if (sheetMode == VoiceoverSheetMode.DIRECT_MIC) stringResource(R.string.video_vo_title_mic) else stringResource(R.string.video_vo_title_default),
            onDone = if (isSynthesizing || recStatus.isRecording || isStoppingRecording) null else dismiss,
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(VoiceoverSheetMode.AI_TTS, stringResource(R.string.video_vo_mode_ai)),
                    DsSegmentOption(VoiceoverSheetMode.DIRECT_MIC, stringResource(R.string.video_vo_mode_mic)),
                ),
                selected = sheetMode,
                onSelect = {
                    if (!isSynthesizing && !recStatus.isRecording && !isStoppingRecording) {
                        stopAudition()
                        sheetMode = it
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Standard,
            )

            if (sheetMode == VoiceoverSheetMode.DIRECT_MIC) {
                val startSecText = String.format(Locale.US, "%.1fs", currentOutMs.coerceAtLeast(0L) / 1000.0)
                DsCard(
                    containerColor = dsGroupedCardColor(),
                    contentPadding = PaddingValues(AgclioDesign.spacing.md),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        Text(
                            text = stringResource(R.string.video_vo_insert_position, startSecText),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val elapsedSec = if (recStatus.isRecording) {
                            recStatus.elapsedMs / 1000.0
                        } else {
                            (recordedClip?.durationMs ?: 0L) / 1000.0
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = when {
                                    recStatus.isRecording -> stringResource(R.string.video_vo_recording_in_progress)
                                    recordedClip != null -> stringResource(R.string.video_vo_recording_done)
                                    else -> stringResource(R.string.video_vo_recording_ready)
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (recStatus.isRecording) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                            Text(
                                text = String.format(Locale.US, "%.1fs", elapsedSec),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        // Share the actual capture meter; finished clips are not fake full-amplitude recordings.
                        if (recStatus.isRecording) {
                            com.agclio.ui.components.VoiceRecordingWaveform(
                                amplitude = { recorder.status.value.amplitude },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        val recordingError = micError ?: recStatus.error ?: attachmentError
                        if (!recordingError.isNullOrBlank()) {
                            Text(
                                text = recordingError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }

                DsButton(
                    text = if (recStatus.isRecording) stringResource(R.string.video_vo_stop_recording) else if (recordedClip != null) stringResource(R.string.video_vo_rerecord) else stringResource(R.string.video_vo_start_recording),
                    onClick = {
                        if (isStoppingRecording) return@DsButton
                        if (recStatus.isRecording) {
                            isStoppingRecording = true
                            micScope.launch {
                                try {
                                    recorder.stop().onSuccess { clip ->
                                        onRecordedClip(clip)
                                    }.onFailure { error ->
                                        micError = error.message ?: context.getString(R.string.video_vo_record_failed_retry)
                                    }
                                } finally {
                                    isStoppingRecording = false
                                }
                            }
                        } else {
                            val granted = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.RECORD_AUDIO,
                            ) == PackageManager.PERMISSION_GRANTED
                            if (granted) {
                                startMicRecording()
                            } else {
                                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        }
                    },
                    enabled = !isSynthesizing && !isStoppingRecording,
                    kind = if (recStatus.isRecording) DsButtonKind.DANGER else DsButtonKind.PRIMARY,
                    modifier = Modifier.fillMaxWidth(),
                )

                val readyClip = recordedClip
                if (readyClip != null && !recStatus.isRecording && !isStoppingRecording) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        DsButton(
                            text = if (isAuditioning) stringResource(R.string.video_vo_stop_audition) else stringResource(R.string.video_vo_audition_recording),
                            onClick = {
                                if (isAuditioning) {
                                    stopAudition()
                                } else {
                                    runCatching {
                                        val mp = MediaPlayer().apply {
                                            setDataSource(readyClip.file.absolutePath)
                                            setOnCompletionListener { stopAudition() }
                                            prepare()
                                            start()
                                        }
                                        auditionPlayer = mp
                                        isAuditioning = true
                                    }.onFailure {
                                        micError = context.getString(R.string.video_vo_audition_failed, it.message.orEmpty())
                                    }
                                }
                            },
                            kind = DsButtonKind.SECONDARY,
                            modifier = Modifier.weight(1f),
                        )
                        DsButton(
                            text = if (isSynthesizing) stringResource(R.string.video_vo_attaching) else stringResource(R.string.video_vo_attach_to_timeline),
                            onClick = {
                                stopAudition()
                                onAttachRecordedVoiceover(readyClip)
                            },
                            enabled = !isSynthesizing,
                            kind = DsButtonKind.PRIMARY,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    DsButton(
                        text = stringResource(R.string.video_vo_discard_recording),
                        onClick = {
                            stopAudition()
                            micError = null
                            // A previous unconfirmed mount may already reference the file. Only clear the draft.
                            onRecordedClip(null)
                        },
                        enabled = !isSynthesizing,
                        kind = DsButtonKind.TEXT,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(VoiceoverProvider.CUSTOM_OPENAI, stringResource(R.string.video_vo_provider_custom)),
                    DsSegmentOption(VoiceoverProvider.AZURE, stringResource(R.string.video_vo_provider_azure)),
                    DsSegmentOption(VoiceoverProvider.LOCAL_KOKORO, stringResource(R.string.video_vo_provider_local)),
                ),
                selected = selectedProvider,
                onSelect = { if (!isSynthesizing) selectedProvider = it },
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Slim,
            )

            when (selectedProvider) {
                VoiceoverProvider.CUSTOM_OPENAI -> {
                    CustomTtsSection(
                        baseUrl = customBaseUrl,
                        apiKey = customApiKey,
                        model = customModel,
                        voice = customVoice,
                        instructions = customInstructions,
                        showConfigEditor = showCustomConfig,
                        isSynthesizing = isSynthesizing,
                        onToggleConfig = { showCustomConfig = !showCustomConfig },
                        onBaseUrlChange = { customBaseUrl = it },
                        onApiKeyChange = { customApiKey = it },
                        onModelChange = { customModel = it },
                        onVoiceChange = { customVoice = it },
                        onInstructionsChange = { customInstructions = it },
                        onApplyPreset = { preset ->
                            customBaseUrl = preset.baseUrl
                            customModel = preset.model
                            customVoice = preset.voice
                        },
                        onSaveConfig = {
                            onSaveCustomConfig(customBaseUrl, customApiKey, customModel, customVoice, customInstructions)
                            if (customBaseUrl.trim().isNotEmpty()) {
                                showCustomConfig = false
                            }
                        },
                    )
                }

                VoiceoverProvider.AZURE -> {
                    AzureTtsSection(
                        region = azureRegion,
                        apiKey = azureApiKey,
                        selectedVoice = azureVoice,
                        selectedStyle = azureStyle,
                        pitchSemitones = azurePitch,
                        showConfigEditor = showAzureConfig,
                        isSynthesizing = isSynthesizing,
                        onToggleConfig = { showAzureConfig = !showAzureConfig },
                        onRegionChange = { azureRegion = it },
                        onApiKeyChange = { azureApiKey = it },
                        onVoiceChange = { azureVoice = it },
                        onStyleChange = { azureStyle = it },
                        onPitchChange = { azurePitch = it },
                        onSaveConfig = {
                            onSaveAzureConfig(azureRegion, azureApiKey, azureVoice, azureStyle, azurePitch)
                            if (azureApiKey.trim().isNotEmpty() && azureRegion.trim().isNotEmpty()) {
                                showAzureConfig = false
                            }
                        },
                    )
                }

                VoiceoverProvider.LOCAL_KOKORO, VoiceoverProvider.AUTO -> {
                    LocalKokoroSection(
                        selectedVoiceId = localVoice,
                        enabled = !isSynthesizing,
                        onSelect = { localVoice = it },
                    )
                }
            }

            DsSectionHeader(stringResource(R.string.video_vo_speed_section))
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(0.9f, "0.9x"),
                    DsSegmentOption(1.05f, stringResource(R.string.video_vo_speed_recommended)),
                    DsSegmentOption(1.15f, "1.15x"),
                    DsSegmentOption(1.25f, "1.25x"),
                ),
                selected = speed,
                onSelect = { if (!isSynthesizing) speed = it },
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Slim,
            )

            DsSectionHeader(
                title = stringResource(R.string.video_vo_script_title),
                trailingAction = {
                    Text(
                        text = stringResource(R.string.video_vo_char_count, charCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
            val inputShape = DsSquircleShape(AgclioDesign.radii.md)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 112.dp, max = 220.dp)
                    .clip(inputShape)
                    .background(dsGroupedCardColor())
                    .dsBorder(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        shape = inputShape,
                    )
                    .padding(AgclioDesign.spacing.md),
            ) {
                if (script.isEmpty()) {
                    Text(
                        text = stringResource(R.string.video_vo_script_placeholder),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                }
                BasicTextField(
                    value = script,
                    onValueChange = { script = it },
                    enabled = !isSynthesizing,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (isSynthesizing) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DsBlockScanIndicator(color = MaterialTheme.colorScheme.primary, blockCount = 4)
                    Text(
                        text = stringResource(R.string.video_vo_synthesizing_sync),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            DsButton(
                text = if (isSynthesizing) stringResource(R.string.video_vo_synthesizing) else stringResource(R.string.video_vo_generate_and_attach),
                onClick = {
                    onSynthesize(
                        VoiceoverSubmitRequest(
                            provider = selectedProvider,
                            script = script.trim(),
                            speed = speed,
                            customBaseUrl = customBaseUrl,
                            customApiKey = customApiKey,
                            customModel = customModel,
                            customVoice = customVoice,
                            customInstructions = customInstructions,
                            azureRegion = azureRegion,
                            azureApiKey = azureApiKey,
                            azureVoice = azureVoice,
                            azureStyle = azureStyle,
                            azurePitchSemitones = azurePitch,
                            localVoice = localVoice,
                        ),
                    )
                },
                kind = DsButtonKind.PRIMARY,
                enabled = !isSynthesizing && canSynthesize && charCount > 0,
                modifier = Modifier.fillMaxWidth(),
            )
            }
        }
    }
}

@Composable
private fun CustomTtsSection(
    baseUrl: String,
    apiKey: String,
    model: String,
    voice: String,
    instructions: String,
    showConfigEditor: Boolean,
    isSynthesizing: Boolean,
    onToggleConfig: () -> Unit,
    onBaseUrlChange: (String) -> Unit,
    onApiKeyChange: (String) -> Unit,
    onModelChange: (String) -> Unit,
    onVoiceChange: (String) -> Unit,
    onInstructionsChange: (String) -> Unit,
    onApplyPreset: (com.agclio.core.video.OpenAiTtsPreset) -> Unit,
    onSaveConfig: () -> Unit,
) {
    val isReady = baseUrl.trim().isNotEmpty()
    DsCard(
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(0.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .dsRowPressHighlight()
                .clickable(
                    enabled = !isSynthesizing,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onToggleConfig() }
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = if (isReady) stringResource(R.string.video_vo_custom_ready, voice.ifBlank { "default" }) else stringResource(R.string.video_vo_custom_configure),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.video_vo_custom_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = if (showConfigEditor) stringResource(R.string.video_caption_collapse) else stringResource(R.string.video_vo_configure),
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.primary,
            )
        }

        if (showConfigEditor) {
            SheetRowDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                OpenAiCompatibleTtsClient.CURATED_PRESETS.forEach { preset ->
                    DsButton(
                        text = preset.displayName.removeSuffix(" 自托管").removeSuffix(" 兼容接口"),
                        onClick = { onApplyPreset(preset) },
                        kind = DsButtonKind.SECONDARY,
                        size = DsButtonSize.COMPACT,
                        enabled = !isSynthesizing,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            SheetRowDivider()
            BorderlessFormFieldRow(
                label = stringResource(R.string.video_vo_endpoint_label),
                value = baseUrl,
                placeholder = "http://192.168.x.x:8000",
                onValueChange = onBaseUrlChange,
            )
            SheetRowDivider()
            BorderlessFormFieldRow(
                label = stringResource(R.string.video_vo_model_label),
                value = model,
                placeholder = OpenAiCompatibleTtsConfig.DEFAULT_MODEL,
                onValueChange = onModelChange,
            )
            SheetRowDivider()
            BorderlessFormFieldRow(
                label = stringResource(R.string.video_vo_voice_label),
                value = voice,
                placeholder = "Vivian / alloy",
                onValueChange = onVoiceChange,
            )
            SheetRowDivider()
            BorderlessFormFieldRow(
                label = stringResource(R.string.video_vo_api_key_label),
                value = apiKey,
                placeholder = stringResource(R.string.video_vo_api_key_optional_placeholder),
                secret = true,
                onValueChange = onApiKeyChange,
            )
            SheetRowDivider()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
            ) {
                DsButton(
                    text = stringResource(R.string.video_vo_save_custom_config),
                    onClick = onSaveConfig,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isSynthesizing && isReady,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    DsSectionHeader(stringResource(R.string.video_vo_style_instruct_section))
    val instShape = DsSquircleShape(AgclioDesign.radii.md)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp, max = 120.dp)
            .clip(instShape)
            .background(dsGroupedCardColor())
            .dsBorder(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                shape = instShape,
            )
            .padding(AgclioDesign.spacing.md),
    ) {
        if (instructions.isEmpty()) {
            Text(
                text = stringResource(R.string.video_vo_style_instruct_placeholder),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            )
        }
        BasicTextField(
            value = instructions,
            onValueChange = { onInstructionsChange(it.take(400)) },
            enabled = !isSynthesizing,
            textStyle = MaterialTheme.typography.bodySmall.copy(
                color = MaterialTheme.colorScheme.onSurface,
            ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun AzureTtsSection(
    region: String,
    apiKey: String,
    selectedVoice: String,
    selectedStyle: String,
    pitchSemitones: Float,
    showConfigEditor: Boolean,
    isSynthesizing: Boolean,
    onToggleConfig: () -> Unit,
    onRegionChange: (String) -> Unit,
    onApiKeyChange: (String) -> Unit,
    onVoiceChange: (String) -> Unit,
    onStyleChange: (String) -> Unit,
    onPitchChange: (Float) -> Unit,
    onSaveConfig: () -> Unit,
) {
    val isReady = apiKey.trim().isNotEmpty() && region.trim().isNotEmpty()
    DsCard(
        containerColor = dsGroupedCardColor(),
        contentPadding = PaddingValues(0.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .dsRowPressHighlight()
                .clickable(
                    enabled = !isSynthesizing,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onToggleConfig() }
                .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = if (isReady) stringResource(R.string.video_vo_azure_ready, region.trim()) else stringResource(R.string.video_vo_azure_configure),
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.video_vo_azure_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = if (showConfigEditor) stringResource(R.string.video_caption_collapse) else stringResource(R.string.video_vo_configure),
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.primary,
            )
        }

        if (showConfigEditor) {
            SheetRowDivider()
            BorderlessFormFieldRow(
                label = stringResource(R.string.video_vo_region_label),
                value = region,
                placeholder = "eastasia / southeastasia / eastus",
                onValueChange = onRegionChange,
            )
            SheetRowDivider()
            BorderlessFormFieldRow(
                label = stringResource(R.string.video_vo_api_key_label),
                value = apiKey,
                placeholder = stringResource(R.string.video_vo_azure_key_placeholder),
                secret = true,
                onValueChange = onApiKeyChange,
            )
            SheetRowDivider()
            BorderlessFormFieldRow(
                label = stringResource(R.string.video_vo_voice_label),
                value = selectedVoice,
                placeholder = AzureSpeechTtsConfig.DEFAULT_VOICE,
                onValueChange = onVoiceChange,
            )
            SheetRowDivider()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
            ) {
                DsButton(
                    text = stringResource(R.string.video_vo_save_azure_config),
                    onClick = onSaveConfig,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isSynthesizing && isReady,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    DsSectionHeader(stringResource(R.string.video_vo_select_voice))
    AzureVoiceGrid(
        selectedVoiceId = selectedVoice,
        enabled = !isSynthesizing,
        onSelect = onVoiceChange,
    )

    DsSectionHeader(stringResource(R.string.video_vo_emotion_style))
    AzureStyleGrid(
        selectedStyleId = selectedStyle,
        enabled = !isSynthesizing,
        onSelect = onStyleChange,
    )

    DsSectionHeader(stringResource(R.string.video_vo_pitch_section))
    DsSlidingSelector(
        options = listOf(
            DsSegmentOption(-2f, stringResource(R.string.video_vo_pitch_low)),
            DsSegmentOption(0f, stringResource(R.string.video_vo_pitch_normal)),
            DsSegmentOption(2f, stringResource(R.string.video_vo_pitch_bright)),
        ),
        selected = when {
            pitchSemitones <= -1f -> -2f
            pitchSemitones >= 1f -> 2f
            else -> 0f
        },
        onSelect = { if (!isSynthesizing) onPitchChange(it) },
        modifier = Modifier.fillMaxWidth(),
        equalWidth = true,
        size = DsSlidingSelectorSize.Slim,
    )
}

@Composable
private fun LocalKokoroSection(
    selectedVoiceId: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    val chipShape = DsSquircleShape(AgclioDesign.radii.md)
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
        Text(
            text = stringResource(R.string.video_vo_local_kokoro_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
        ) {
            VideoVoiceoverSynthesizer.LOCAL_KOKORO_VOICES.forEach { voice ->
                val selected = voice.id == selectedVoiceId
                val container = if (selected) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                } else {
                    dsGroupedCardColor()
                }
                val borderColor = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(chipShape)
                        .background(container)
                        .dsBorder(1.dp, borderColor, chipShape)
                        .clickable(
                            enabled = enabled,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { onSelect(voice.id) }
                        .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = voice.displayName,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = voice.styleHint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun AzureStyleGrid(
    selectedStyleId: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    val rows = remember { AzureSpeechTtsClient.CURATED_STYLES.chunked(3) }
    val chipShape = DsSquircleShape(AgclioDesign.radii.md)
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
        rows.forEach { triple ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                triple.forEach { style ->
                    val selected = style.id.equals(selectedStyleId.trim(), ignoreCase = true)
                    val container = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                    } else {
                        dsGroupedCardColor()
                    }
                    val borderColor = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(chipShape)
                            .background(container)
                            .dsBorder(1.dp, borderColor, chipShape)
                            .clickable(
                                enabled = enabled,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onSelect(style.id) }
                            .padding(vertical = AgclioDesign.spacing.sm),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = style.displayName,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AzureVoiceGrid(
    selectedVoiceId: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    val rows = remember { AzureSpeechTtsClient.CURATED_VOICES.chunked(2) }
    val chipShape = DsSquircleShape(AgclioDesign.radii.md)
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
        rows.forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                pair.forEach { voice ->
                    val selected = voice.id.equals(selectedVoiceId.trim(), ignoreCase = true)
                    val container = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                    } else {
                        dsGroupedCardColor()
                    }
                    val borderColor = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(chipShape)
                            .background(container)
                            .dsBorder(1.dp, borderColor, chipShape)
                            .clickable(
                                enabled = enabled,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onSelect(voice.id) }
                            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = voice.displayName,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = voice.styleHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
