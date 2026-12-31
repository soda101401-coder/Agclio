package com.agclio.core.video

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.core.content.FileProvider
import com.agclio.data.local.RustLocalBridge
import com.agclio.data.local.videoJobEvents
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.json.JSONObject

@Serializable
internal data class ClaimedVideoJob(
    val jobId: String,
    val planId: String,
    val version: Int,
    val resolution: String,
    val includeSrt: Boolean,
    val plan: EditPlan,
    val srt: String? = null,
    val aiInterpolation: Boolean = false,
) {
    fun validate(): ClaimedVideoJob {
        require(jobId.isNotBlank() && planId == plan.planId && version == plan.version) {
            "视频导出任务与剪辑版本不一致"
        }
        if (includeSrt && plan.captions.isNotEmpty()) {
            require(!srt.isNullOrBlank()) { "导出任务缺少所选版本的字幕" }
        }
        resolutionValue()
        return this
    }

    fun resolutionValue() = when (resolution) {
        "720p" -> Media3VideoEngine.ExportResolution.P720
        "1080p" -> Media3VideoEngine.ExportResolution.P1080
        "source" -> Media3VideoEngine.ExportResolution.SOURCE
        else -> error("无法识别导出分辨率：$resolution")
    }
}

@Serializable
internal data class ClaimedVoiceoverJob(
    val jobId: String,
    val planId: String,
    val voiceoverScript: String,
    val alignToCaptions: Boolean = false,
    val plan: EditPlan? = null,
    val voiceoverSpeaker: String? = null,
    val voiceoverSpeed: Float? = null,
    val voiceoverPitch: Float? = null,
    val voiceoverStyle: String? = null,
    val voiceoverInstructions: String? = null,
) {
    fun validate(): ClaimedVoiceoverJob {
        require(jobId.isNotBlank() && planId.isNotBlank() && voiceoverScript.isNotBlank()) {
            "配音合成任务缺少有效文案或会话标识"
        }
        return this
    }
}

/** Lives in the same Android owner as the Rust host, even when no editing screen is mounted. */
object VideoExportHost {
    internal fun exportDirectory(context: Context) = File(context.filesDir, "video_exports")

    private data class Active(val id: String, val task: Job, val preview: PreviewRevision? = null)
    private data class Output(val video: File, val subtitles: File?) {
        fun remove() { video.delete(); subtitles?.delete() }
    }
    private data class Artifact(val video: File, val subtitles: File?, val receipt: JSONObject) {
        fun remove() {
            video.delete()
            subtitles?.delete()
        }
    }
    private data class Outcome(
        val artifact: Artifact? = null,
        val visual: JSONObject? = null,
        val voiceover: JSONObject? = null,
        val transcribe: JSONObject? = null,
    )
    private class Lane(val kind: String) {
        val workerId = UUID.randomUUID().toString()
        val wake = Channel<Unit>(Channel.CONFLATED)
        val active = AtomicReference<Active?>(null)
        val cancelling = AtomicReference<String?>(null)

        fun cancel(id: String) {
            cancelling.set(id)
            active.get()?.takeIf { it.id == id }?.task?.cancel(CancellationException("Video job cancelled"))
        }

        fun close() {
            active.getAndSet(null)?.task?.cancel()
            wake.close()
        }
    }

    suspend fun serve(context: Context, host: RustLocalBridge.Session): Unit = coroutineScope {
        val export = Lane("export")
        val frames = Lane("frames")
        val voiceover = Lane("voiceover")
        val transcribe = Lane("transcribe")
        val lanes = listOf(export, frames, voiceover, transcribe)
        val appContext = context.applicationContext
        val fallbackPreviewJobs = ConcurrentHashMap<String, PreviewCaptureSlot>()
        VideoLivePreviewBridge.resetHostReceipts()
        val previewReceipts = launch(Dispatchers.IO) {
            VideoLivePreviewBridge.publishHostReceipts(appContext, host.generation)
        }
        fun schedulePreview(planId: String, version: Int) {
            if (version <= 0) return
            val revision = PreviewRevision(planId, version)
            scheduleFallbackCapture(fallbackPreviewJobs, revision, isAlreadyCovered = {
                VideoLivePreviewBridge.hasFrameForVersion(planId, version) || frames.active.get()?.preview == revision
            }) capture@{
                delay(500L)
                if (VideoLivePreviewBridge.current(planId)?.version != version ||
                    VideoLivePreviewBridge.hasFrameForVersion(planId, version)) return@capture
                try {
                    val planJson = host.getVideoSessionPlan(planId) ?: return@capture
                    val plan = VideoBridgeClient.json.decodeFromString<EditPlan>(planJson.toString())
                    if (plan.version != version || VideoLivePreviewBridge.hasFrameForVersion(planId, version)) return@capture
                    val frame = CompositionFrames.capturePreviewFrame(appContext, plan)
                    if (frame != null) {
                        val (jpeg, w, h) = frame
                        VideoLivePreviewBridge.onFrameCaptured(planId, plan.version, jpeg, w, h)
                    } else {
                        VideoLivePreviewBridge.onFrameFailed(planId, plan.version, "No preview frame")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "Live preview capture failed for $planId v$version", failure)
                    VideoLivePreviewBridge.onFrameFailed(planId, version, failure.message ?: failure.javaClass.simpleName)
                }
            }
        }

        val events = launch {
            try {
                while (host.isAlive) {
                    try {
                        host.videoJobEvents().collect { event ->
                            when (event.optString("type")) {
                                "connected", "WsResyncRequired" -> {
                                    // Reconcile only plans already projected by this runtime generation.
                                    // The existing canonical session endpoint includes actual active tool leases.
                                    for (planId in VideoLivePreviewBridge.entries.value.keys.toList()) {
                                        try {
                                            val snapshot = host.getVideoSessionSnapshot(planId)
                                            val plan = snapshot.optJSONObject("plan") ?: continue
                                            if (plan.optString("planId") != planId) continue
                                            val version = plan.optInt("version", 0)
                                            if (version <= 0) continue
                                            val duration = plan.optJSONObject("stats")?.optLong("outputDurationMs", -1L) ?: -1L
                                            VideoLivePreviewBridge.onPlanUpdated(planId, version, duration,
                                                plan.optString("aspectRatio").takeIf { it.isNotBlank() })
                                            snapshot.optJSONObject("activity")?.takeIf { it.has("running") }?.let { activity ->
                                                VideoLivePreviewBridge.onActivityUpdated(planId, activity.optString("phase"),
                                                    activity.optBoolean("running"), version, duration)
                                            }
                                            schedulePreview(planId, version)
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (failure: Exception) {
                                            Log.w(TAG, "Could not resync live video plan $planId", failure)
                                        }
                                    }
                                    for (lane in lanes) {
                                        // Only after reconnect/resync: recover canonical cancellation state.
                                        lane.active.get()?.let { running ->
                                            val status = host.videoJobStatus(running.id).optString("status")
                                            if (status == "cancelling" || status == "cancelled") lane.cancel(running.id)
                                        }
                                        lane.wake.trySend(Unit)
                                    }
                                }
                                "video.export.requested" -> export.wake.trySend(Unit)
                                "video.frames.requested" -> frames.wake.trySend(Unit)
                                "video.voiceover.requested" -> voiceover.wake.trySend(Unit)
                                "video.transcribe.requested" -> transcribe.wake.trySend(Unit)
                                "video.activity.updated" -> {
                                    val payload = event.optJSONObject("payload") ?: return@collect
                                    val planId = payload.optString("planId")
                                    if (planId.isNotBlank()) {
                                        VideoLivePreviewBridge.onActivityUpdated(
                                            planId = planId,
                                            phaseWire = payload.optString("phase").takeIf { it.isNotBlank() },
                                            running = payload.optBoolean("running", false),
                                            version = payload.optInt("version", 0).takeIf { it > 0 },
                                            outputDurationMs = if (payload.has("outputDurationMs")) {
                                                payload.optLong("outputDurationMs", -1L).takeIf { it >= 0L }
                                            } else null,
                                            tsMs = payload.optLong("tsMs", System.currentTimeMillis()),
                                        )
                                        if (!payload.optBoolean("running", false)) {
                                            schedulePreview(planId, payload.optInt("version", 0))
                                        }
                                    }
                                }
                                "video.plan.updated" -> {
                                    val payload = event.optJSONObject("payload") ?: return@collect
                                    val planId = payload.optString("planId")
                                    val version = payload.optInt("version", 0)
                                    val outputDurationMs = payload.optJSONObject("stats")?.optLong("outputDurationMs", 0L) ?: 0L
                                    val aspectRatio = payload.optString("aspectRatio").takeIf { it.isNotBlank() }
                                    if (planId.isNotBlank()) {
                                        VideoLivePreviewBridge.onPlanUpdated(
                                            planId = planId,
                                            version = version,
                                            outputDurationMs = outputDurationMs,
                                            aspectRatio = aspectRatio,
                                        )
                                        schedulePreview(planId, version)
                                    }
                                }
                                "video.export.cancelled", "video.frames.cancelled", "video.voiceover.cancelled", "video.transcribe.cancelled" -> {
                                    val lane = when (event.optString("type")) {
                                        "video.frames.cancelled" -> frames
                                        "video.voiceover.cancelled" -> voiceover
                                        "video.transcribe.cancelled" -> transcribe
                                        else -> export
                                    }
                                    val payload = event.optJSONObject("payload") ?: return@collect
                                    val id = payload.optString("jobId")
                                    if (id.isNotBlank() &&
                                        (payload.optString("status") == "cancelling" || lane.active.get()?.id == id)) lane.cancel(id)
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w(TAG, "Video event connection ended", failure)
                    }
                    if (host.isAlive) delay(500L) // reconnect after disconnect, never poll jobs
                }
            } finally {
                fallbackPreviewJobs.values.forEach { it.job.cancel() }
                fallbackPreviewJobs.clear()
                lanes.forEach(Lane::close)
            }
        }

        // A short read never queues behind a long Media3 encode; each lane claims serially.
        val workers = lanes.map { lane -> launch {
            runLane(context.applicationContext, host, lane) { revision ->
                retireMatchingFallbackCapture(fallbackPreviewJobs, revision)
            }
        } }
        try {
            workers.joinAll()
        } finally {
            events.cancel()
            previewReceipts.cancel()
            lanes.forEach(Lane::close)
        }
    }

    private suspend fun runLane(
        context: Context, host: RustLocalBridge.Session, lane: Lane,
        beforeEditedPreview: suspend (PreviewRevision) -> Unit,
    ) {
        for (signal in lane.wake) {
            while (host.isAlive) {
                val claimed = try {
                    try {
                        host.claimVideoJob(lane.workerId, lane.kind)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Retry the same claim identity once after an unconfirmed transport result.
                        delay(350L)
                        host.claimVideoJob(lane.workerId, lane.kind)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Log.w(TAG, "Video claim not confirmed", failure)
                    break
                } ?: break
                val id = claimed.getString("jobId")
                // A source/contact-sheet read does not replace the composed live preview.
                // Only the actual owned frame claim can suppress/cancel its optional fallback.
                val preview = if (lane.kind == "frames" && publishesEditedPreview(claimed.optString("sampling", "nearest"),
                        claimed.optString("exportUri").takeUnless { claimed.isNull("exportUri") })) {
                    PreviewRevision(claimed.optString("planId"), claimed.optInt("version", 0))
                        .takeIf { it.planId.isNotBlank() && it.version > 0 }
                } else null
                var artifact: Artifact? = null
                val ownedOutput = AtomicReference<Output?>(null)
                val result = JSONObject().put("workerId", lane.workerId)
                // Isolate cancellation/failure from the event collector and other lane.
                kotlinx.coroutines.supervisorScope {
                    val task = async(start = CoroutineStart.LAZY) {
                        check(claimed.optString("kind", "export") == lane.kind) { "Video job kind changed" }
                        when (lane.kind) {
                            "export" -> {
                                val spec = VideoBridgeClient.json.decodeFromString<ClaimedVideoJob>(claimed.toString()).validate()
                                Outcome(artifact = render(context, spec, ownedOutput))
                            }
                            "voiceover" -> {
                                val spec = VideoBridgeClient.json.decodeFromString<ClaimedVoiceoverJob>(claimed.toString()).validate()
                                Outcome(voiceover = synthesizeVoiceoverReceipt(context, spec, ownedOutput))
                            }
                            "transcribe" -> {
                                val spec = VideoBridgeClient.json.decodeFromString<ClaimedTranscribeJob>(claimed.toString()).validate()
                                val execution = VideoMediaTranscriber.execute(context, spec)
                                execution.savedAudioFile?.let { ownedOutput.set(Output(it, null)) }
                                Outcome(transcribe = execution.receipt)
                            }
                            else -> {
                                val spec = VideoBridgeClient.json.decodeFromString<ClaimedFrameJob>(claimed.toString()).validate()
                                preview?.let { beforeEditedPreview(it) }
                                val visual = VideoFrameReader.read(context, spec)
                                // Source/contact-sheet inspection is not an edited output preview.
                                if (publishesEditedPreview(spec.sampling, spec.exportUri)) {
                                    publishVisualPreview(spec.planId, spec.version, visual)
                                }
                                Outcome(visual = visual)
                            }
                        }
                    }
                    val running = Active(id, task, preview)
                    lane.active.set(running)
                    if (claimed.optString("status") == "cancelling" || lane.cancelling.get() == id) task.cancel()
                    try {
                        val outcome = task.await()
                        artifact = outcome.artifact
                        result.put("status", "completed")
                        outcome.artifact?.let { result.put("artifact", it.receipt) }
                        outcome.visual?.let { result.put("visual", it) }
                        outcome.voiceover?.let { result.put("voiceover", it) }
                        outcome.transcribe?.let { result.put("transcribe", it) }
                    } catch (cancelled: CancellationException) {
                        ownedOutput.get()?.remove()
                        currentCoroutineContext().ensureActive()
                        result.put("status", "cancelled").put("error", "Video job cancelled")
                    } catch (failure: Exception) {
                        ownedOutput.get()?.remove()
                        result.put("status", "failed").put("error", failure.message ?: failure.javaClass.simpleName)
                    } finally {
                        lane.active.compareAndSet(running, null)
                    }
                }
                if (lane.cancelling.compareAndSet(id, null) && result.optString("status") == "completed") {
                    artifact?.remove()
                    if (artifact == null) ownedOutput.get()?.remove()
                    artifact = null
                    result.remove("artifact")
                    result.remove("visual")
                    result.remove("voiceover")
                    result.remove("transcribe")
                    result.put("status", "cancelled").put("error", "Video job cancelled")
                }
                finish(host, id, result, artifact)
            }
        }
    }

    private fun publishVisualPreview(planId: String, version: Int, visual: JSONObject) {
        val b64 = visual.optString("imageData")
        if (b64.isBlank()) return
        val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return
        if (bytes.isEmpty()) return
        VideoLivePreviewBridge.onFrameCaptured(
            planId = planId,
            version = version,
            jpegBytes = bytes,
            width = visual.optInt("width", 0),
            height = visual.optInt("height", 0),
        )
    }

    private suspend fun finish(host: RustLocalBridge.Session, id: String, result: JSONObject, artifact: Artifact?) {
        try {
            val receipt = host.finishVideoJob(id, result)
            if (receipt.optJSONObject("job")?.optString("status") == "cancelled") artifact?.remove()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Never re-render. A receipt can have arrived even if the HTTP response was lost.
            val state = try {
                host.videoJobStatus(id).optString("status")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (state == "cancelled") artifact?.remove()
            else if (state == "cancelling") {
                artifact?.remove()
                try {
                    host.finishVideoJob(id, JSONObject().put("workerId", result.getString("workerId"))
                        .put("status", "cancelled").put("error", "Video export cancelled"))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (retry: Exception) {
                    Log.w(TAG, "Video cancellation receipt not confirmed", retry)
                }
            } else if (state == "running") {
                // Submit the same receipt after the authoritative job proves it was not terminal; never replay Media3.
                try {
                    host.finishVideoJob(id, result)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (retry: Exception) {
                    Log.w(TAG, "Video terminal receipt not confirmed", retry)
                }
            } else if (state != "completed" && state != "failed") {
                Log.w(TAG, "Video terminal receipt not confirmed", failure)
            }
        }
    }

    private suspend fun render(context: Context, spec: ClaimedVideoJob, owned: AtomicReference<Output?>): Artifact = withContext(Dispatchers.IO) {
        val sourceUri = VideoSourceAccess.authorized(context, spec.plan.probe.contentUri)
        val assetUris = VideoPlanSources.resolve(context, spec.plan, sourceUri)
        val dir = exportDirectory(context).apply { mkdirs() }
        val output = File.createTempFile("agclio_export_", ".mp4", dir)
        val srtFile = File(dir, output.nameWithoutExtension + ".srt")
        owned.set(Output(output, srtFile))
        var committed = false
        try {
            val terminal = Media3VideoEngine.exportPlan(
                context = context,
                sourceUri = sourceUri,
                plan = spec.plan,
                outputFile = output,
                resolution = spec.resolutionValue(),
                srtContent = spec.srt.takeIf { spec.includeSrt },
                aiInterpolation = spec.aiInterpolation,
                assetUris = assetUris,
            ).first { it is Media3VideoEngine.ExportState.Completed || it is Media3VideoEngine.ExportState.Failed }
            if (terminal is Media3VideoEngine.ExportState.Failed) throw terminal.cause ?: IllegalStateException(terminal.message)
            val complete = terminal as Media3VideoEngine.ExportState.Completed
            check(complete.outputFile == output && output.isFile && output.length() > 0) { "导出文件不存在或为空" }
            val duration = complete.durationMs
            check(duration > 0) { "导出文件没有可核验的时长" }
            val qa = requireNotNull(complete.qa) { "缺少成品质检回执" }
            check(qa.passed) { qa.failureReason ?: "导出成品机械质检未通过" }
            val hasSrt = spec.includeSrt && !spec.srt.isNullOrBlank()
            if (hasSrt) check(complete.srtFile == srtFile && srtFile.isFile && srtFile.length() > 0) {
                "所选版本的字幕文件未正确生成"
            }
            val authority = context.packageName + ".fileprovider"
            val body = JSONObject().put("fileUri", FileProvider.getUriForFile(context, authority, output).toString())
                .put("sizeBytes", output.length()).put("durationMs", qa.actualDurationMs)
            complete.quality?.let { quality ->
                val receipt = quality.receipt()
                complete.interpolatedFrames?.let { receipt.put("interpolatedFrames", it) }
                body.put("quality", receipt)
            }
            body.put("qa", qa.receipt())
            if (hasSrt) body.put("srtUri", FileProvider.getUriForFile(context, authority, srtFile).toString())
            committed = true
            Artifact(output, srtFile.takeIf { hasSrt }, body)
        } finally {
            if (!committed) {
                output.delete()
                srtFile.delete()
            }
        }
    }

    private const val TAG = "VideoExportHost"

    private suspend fun synthesizeVoiceoverReceipt(
        context: Context,
        spec: ClaimedVoiceoverJob,
        owned: AtomicReference<Output?>,
    ): JSONObject = withContext(Dispatchers.IO) {
        val dir = VideoMediaFolder.VOICEOVER.directory(context).apply { mkdirs() }
        val wavFile = File(dir, "vo_${spec.planId}_${System.currentTimeMillis()}.wav")
        owned.set(Output(wavFile, null))
        val synthesized = VideoVoiceoverSynthesizer.synthesizeScriptAuto(
            context = context,
            script = spec.voiceoverScript,
            alignPlan = if (spec.alignToCaptions) requireNotNull(spec.plan) else null,
            outputFile = wavFile,
            voice = spec.voiceoverSpeaker?.takeIf { it.isNotBlank() },
            speed = spec.voiceoverSpeed?.coerceIn(0.7f, 1.5f) ?: 1.05f,
            pitchSemitones = spec.voiceoverPitch?.coerceIn(-6f, 6f),
            style = spec.voiceoverStyle?.takeIf { it.isNotBlank() },
            instructions = spec.voiceoverInstructions?.takeIf { it.isNotBlank() },
        )
        val audioProfile = AudioBeatAnalyzer.analyzeWav(synthesized.wavFile)
        JSONObject().apply {
            put("planId", spec.planId)
            put("contentUri", synthesized.contentUri)
            put("probe", JSONObject(VideoBridgeClient.json.encodeToString(synthesized.probe)))
            put("transcript", JSONObject(VideoBridgeClient.json.encodeToString(synthesized.transcript)))
            if (audioProfile != null) {
                put("audioProfile", JSONObject(VideoBridgeClient.json.encodeToString(audioProfile)))
            }
            put("label", synthesized.providerLabel)
        }
    }
}
