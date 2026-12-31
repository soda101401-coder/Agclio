package com.agclio.core.video

import android.content.Context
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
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

/** Graph assembly is pure plan work plus asset/font/LUT I/O; Transformer itself stays on its looper. */
internal suspend fun <T> prepareExportGraph(outputFile: File, build: () -> T): T = withContext(Dispatchers.IO) {
    currentCoroutineContext().ensureActive()
    outputFile.parentFile?.mkdirs()
    if (outputFile.exists()) outputFile.delete()
    build()
}

/** Complete the existing video/SRT file receipt before publishing Progress(100) and Completed. */
internal suspend fun finalizeExportFiles(outputFile: File, srtContent: String?, publish: (File?) -> Unit) {
    val srtFile = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        check(outputFile.isFile && outputFile.length() > 0L) { "导出未生成有效文件" }
        if (!srtContent.isNullOrBlank()) {
            File(outputFile.parentFile, outputFile.nameWithoutExtension + ".srt").also {
                it.writeText(srtContent, Charsets.UTF_8)
                currentCoroutineContext().ensureActive()
            }
        } else null
    }
    currentCoroutineContext().ensureActive()
    publish(srtFile)
}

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
        val preparedComposition = try {
            prepareExportGraph(outputFile) {
                Media3VideoEngine.buildComposition(
                    sourceUri, plan, resolution, null, assetUris, appContext, model, generated,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            trySend(ExportState.Failed(failure.message ?: "初始化导出管线失败", failure))
            close()
            return@callbackFlow
        }

        var transformer: Transformer? = null
        val progressHolder = ProgressHolder()
        var pollRunnable: Runnable? = null
        val policy = VideoExportPolicy.forPlan(plan, resolution)
        var terminal = false
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)

        fun launchTransformer() {
            if (cancelled.get()) return
            runCatching {
                val listener = object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        pollRunnable?.let(mainHandler::removeCallbacks)
                        if (cancelled.get()) return
                        terminal = true
                        // The listener runs on Transformer's application looper. File validation
                        // and SRT writes belong to this flow's child, not to the Android UI thread.
                        launch {
                            try {
                                finalizeExportFiles(outputFile, srtContent) { srtFile ->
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
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                trySend(ExportState.Failed(failure.message ?: "保存导出失败", failure))
                            } finally {
                                close()
                            }
                        }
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
                built.start(preparedComposition, outputFile.absolutePath)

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

        mainHandler.post { launchTransformer() }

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
        if (state !is ExportState.Completed) return@map state
        val qa = withContext(Dispatchers.IO) { VideoExportQa.inspect(state.outputFile, plan, state.durationMs) }
        if (qa.passed) state.copy(durationMs = qa.actualDurationMs, qa = qa)
        else ExportState.Failed(qa.failureReason ?: "导出成品质检失败")
    }
}
