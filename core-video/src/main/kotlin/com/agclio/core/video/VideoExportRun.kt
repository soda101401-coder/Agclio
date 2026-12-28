package com.agclio.core.video

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.agclio.core.video.Media3VideoEngine.ExportState
import com.agclio.core.video.Media3VideoEngine.ExportResolution

@OptIn(UnstableApi::class)
internal object VideoExportRun {
    fun exportPlan(
        context: Context,
        sourceUri: Uri,
        plan: EditPlan,
        outputFile: File,
        resolution: ExportResolution = ExportResolution.P1080,
        srtContent: String? = null,
        assetUris: Map<String, Uri> = emptyMap(),
        aiInterpolation: Boolean = false,
    ): Flow<ExportState> = callbackFlow<ExportState> {
        val appContext = context.applicationContext
        val generated = AtomicInteger()
        val model = if (aiInterpolation && SlowMotion.needed(plan)) {
            try {
                RifeModel.prepare(appContext)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                trySend(ExportState.Failed("无法准备 AI 补帧模型 · " + e.message, e))
                close()
                return@callbackFlow
            }
        } else null
        val mainHandler = Handler(Looper.getMainLooper())
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        var transformer: Transformer? = null
        val progressHolder = ProgressHolder()
        var pollRunnable: Runnable? = null
        val policy = VideoExportPolicy.forPlan(plan, resolution)
        var terminal = false
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)

        fun launchTransformer(hdrModeOverride: Int?) {
            if (cancelled.get()) return
            runCatching {
                if (outputFile.exists()) outputFile.delete()
                val composition = Media3VideoEngine.buildComposition(
                    sourceUri, plan, resolution, hdrModeOverride, assetUris, appContext, model, generated,
                )
                val listener = object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        pollRunnable?.let(mainHandler::removeCallbacks)
                        if (cancelled.get()) return
                        terminal = true
                        try {
                            check(outputFile.isFile && outputFile.length() > 0L) { "导出未生成有效文件" }
                            val srtFile = if (!srtContent.isNullOrBlank()) {
                                File(outputFile.parentFile, outputFile.nameWithoutExtension + ".srt").also {
                                    it.writeText(srtContent, Charsets.UTF_8)
                                }
                            } else null
                            trySend(ExportState.Progress(100))
                            trySend(
                                ExportState.Completed(
                                    outputFile = outputFile,
                                    srtFile = srtFile,
                                    durationMs = exportResult.approximateDurationMs,
                                    quality = VideoExportQuality.from(exportResult),
                                    interpolatedFrames = generated.get().takeIf { aiInterpolation },
                                ),
                            )
                        } catch (failure: Exception) {
                            trySend(ExportState.Failed(failure.message ?: "保存导出失败", failure))
                        }
                        close()
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        pollRunnable?.let(mainHandler::removeCallbacks)
                        if (cancelled.get()) return
                        terminal = true
                        trySend(
                            ExportState.Failed(
                                message = exportException.message ?: "视频硬件导出失败",
                                cause = exportException,
                            ),
                        )
                        close()
                    }
                }

                val builder = Transformer.Builder(appContext).addListener(listener)
                if (model != null) builder.setMaxDelayBetweenMuxerSamplesMs(120_000L)
                if (policy.forceVideoEncoding) {
                    // A single finite end trim needs the decoded frame-discard path, not
                    // sample copy; default multi-segment composition already re-encodes.
                    val encoder = DefaultEncoderFactory.Builder(appContext).build()
                    builder.setEncoderFactory(object : Codec.EncoderFactory by encoder {
                        override fun videoNeedsEncoding(): Boolean = true
                    })
                } else if (policy.optimizeStartTrim) {
                    // Native optimizer verifies single MP4 input and compatible formats itself.
                    builder.experimentalSetTrimOptimizationEnabled(true)
                }
                val built = builder.build()
                transformer = built
                built.start(composition, outputFile.absolutePath)

                val poller = object : Runnable {
                    override fun run() {
                        val active = transformer ?: return
                        val state = active.getProgress(progressHolder)
                        if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                            trySend(ExportState.Progress(progressHolder.progress.coerceIn(0, 99)))
                        }
                        mainHandler.postDelayed(this, 200L)
                    }
                }
                pollRunnable = poller
                mainHandler.postDelayed(poller, 200L)
            }.onFailure { err ->
                trySend(ExportState.Failed(err.message ?: "初始化导出管线失败", err))
                close()
            }
        }

        mainHandler.post { launchTransformer(hdrModeOverride = null) }

        try {
            awaitClose { cancelled.set(true) }
        } finally {
            // Media3 must be cancelled on its application looper before the owner can clean up output.
            cancelled.set(true)
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                pollRunnable?.let(mainHandler::removeCallbacks)
                if (!terminal) runCatching { transformer?.cancel() }
                transformer = null
            }
        }
    }.map { state ->
        if (state is ExportState.Completed && state.durationMs <= 0) {
            val duration = withContext(Dispatchers.IO) { readOutputDurationMs(state.outputFile) }
            if (duration > 0) state.copy(durationMs = duration)
            else ExportState.Failed("导出文件没有可核验的时长")
        } else state
    }

    private fun readOutputDurationMs(file: File): Long {
        val metadata = MediaMetadataRetriever()
        return try {
            metadata.setDataSource(file.absolutePath)
            metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally { metadata.release() }
    }
}
