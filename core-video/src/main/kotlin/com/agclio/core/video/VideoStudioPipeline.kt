package com.agclio.core.video

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.util.Locale

/**
 * End-to-end Android video studio orchestrator bridging:
 * SAF zero-copy probe -> 16 kHz mono audio extract (+ silence guard) ->
 * On-device SenseVoice / Cloud ASR -> Rust `local-bridge` versioned `EditPlan` ->
 * Media3 hardware export.
 */
class VideoStudioPipeline(
    context: Context,
    private val bridgeClient: VideoBridgeClient = VideoBridgeClient(context),
) {
    private val appContext = context.applicationContext

    sealed interface IngestStage {
        data object Probing : IngestStage
        data object ExtractingAudio : IngestStage
        data object Transcribing : IngestStage
        data object Planning : IngestStage
    }

    data class IngestResult(
        val probe: MediaProbe,
        val plan: EditPlan,
        val audioSkippedReason: String? = null,
    )

    /**
     * Ingests a SAF [videoUri] into a versioned `EditPlan v1` stored in Rust `local-bridge`.
     * Gracefully handles silent or audio-less recordings without failing or wasting ASR calls.
     */
    suspend fun ingestVideo(
        videoUri: Uri,
        asrTranscriber: AsrTranscriber? = null,
        language: String = "zh",
        initialRequest: EditRequest = EditRequest(),
        onStage: (IngestStage) -> Unit = {},
    ): IngestResult {
        onStage(IngestStage.Probing)
        val probe = SafMediaProber.probe(appContext, videoUri)

        var skippedReason: String? = null
        val transcript = if (!probe.hasAudio) {
            skippedReason = "源视频无音轨，已跳过语音转写。"
            Transcript(language = language, tokens = emptyList())
        } else {
            onStage(IngestStage.ExtractingAudio)
            val tempWav = File(
                appContext.cacheDir,
                "agclio_video_asr_${System.currentTimeMillis()}.wav",
            )
            try {
                when (val extracted = AudioTrackExtractor.extractTo16kMonoWav(appContext, videoUri, tempWav)) {
                    AudioTrackExtractor.Result.NoAudioTrack -> {
                        skippedReason = "未检测到有效音轨，已跳过语音转写。"
                        Transcript(language = language, tokens = emptyList())
                    }
                    is AudioTrackExtractor.Result.Silent -> {
                        skippedReason = "音轨峰值为 %.1f dBFS（判定为静音），已跳过转写。".format(Locale.US, extracted.peakDbfs)
                        Transcript(language = language, tokens = emptyList())
                    }
                    is AudioTrackExtractor.Result.Extracted -> {
                        onStage(IngestStage.Transcribing)
                        if (asrTranscriber != null) {
                            asrTranscriber.transcribe(extracted.wavFile, language = language)
                        } else {
                            val vadTranscript = LocalSilenceVadFallback.detectSpeechAndSilence(
                                wavFile = extracted.wavFile,
                                sampleRate = extracted.sampleRate,
                                language = language,
                            )
                            val pauseCount = vadTranscript.tokens.count { it.kind == TokenKind.SILENCE }
                            skippedReason = if (pauseCount > 0) {
                                "未安装离线语音模型，已用本地音频能量 VAD 自动识别 $pauseCount 处静音停顿；安装离线模型或配置云端转写可解锁逐词文稿与字幕。"
                            } else {
                                "未安装离线语音模型且未配置云端转写，已创建无字幕基础工程。"
                            }
                            vadTranscript
                        }
                    }
                }
            } finally {
                runCatching { tempWav.delete() }
            }
        }

        onStage(IngestStage.Planning)
        val plan = bridgeClient.createSession(
            probe = probe,
            transcript = transcript,
            initialRequest = initialRequest,
        )
        return IngestResult(
            probe = probe,
            plan = plan,
            audioSkippedReason = skippedReason,
        )
    }

    suspend fun applyPatch(planId: String, patch: EditPatch): EditPlan =
        bridgeClient.applyPatch(planId, patch)

    suspend fun getSession(planId: String): VideoBridgeClient.SessionSnapshot =
        bridgeClient.getSession(planId)

    suspend fun selectVersion(planId: String, version: Int): EditPlan =
        bridgeClient.selectVersion(planId, version)

    suspend fun listSessions(): List<VideoBridgeClient.SessionSummary> =
        bridgeClient.listSessions()

    suspend fun export(
        sourceUri: Uri,
        plan: EditPlan,
        outputFile: File,
        resolution: Media3VideoEngine.ExportResolution = Media3VideoEngine.ExportResolution.P1080,
        includeSrt: Boolean = true,
    ): Flow<Media3VideoEngine.ExportState> {
        val srt = if (includeSrt && plan.captionPreset != CaptionPreset.OFF) {
            runCatching { bridgeClient.getSrt(plan.planId) }.getOrNull()
        } else {
            null
        }
        return Media3VideoEngine.exportPlan(
            context = appContext,
            sourceUri = sourceUri,
            plan = plan,
            outputFile = outputFile,
            resolution = resolution,
            srtContent = srt,
        )
    }
}
