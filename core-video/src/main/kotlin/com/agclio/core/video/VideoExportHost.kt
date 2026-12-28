package com.agclio.core.video

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.util.Log
import androidx.core.content.FileProvider
import com.agclio.data.local.RustLocalBridge
import com.agclio.data.local.videoJobEvents
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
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

/** Lives in the same Android owner as the Rust host, even when no editing screen is mounted. */
object VideoExportHost {
    private data class Active(val id: String, val task: Deferred<Artifact>)
    private data class Output(val video: File, val subtitles: File) {
        fun remove() { video.delete(); subtitles.delete() }
    }
    private data class Artifact(val video: File, val subtitles: File?, val receipt: JSONObject) {
        fun remove() {
            video.delete()
            subtitles?.delete()
        }
    }

    suspend fun serve(context: Context, host: RustLocalBridge.Session): Unit = coroutineScope {
        val workerId = UUID.randomUUID().toString()
        val wake = Channel<Unit>(Channel.CONFLATED)
        val active = AtomicReference<Active?>(null)
        val cancelling = AtomicReference<String?>(null)

        fun cancel(id: String) {
            cancelling.set(id)
            active.get()?.takeIf { it.id == id }?.task?.cancel(CancellationException("Video export cancelled"))
        }

        val events = launch {
            try {
                while (host.isAlive) {
                    try {
                        host.videoJobEvents().collect { event ->
                            when (event.optString("type")) {
                                "connected", "WsResyncRequired" -> {
                                    // Only after reconnect/resync: recover canonical cancellation state.
                                    active.get()?.let { running ->
                                        val status = host.videoJobStatus(running.id).optString("status")
                                        if (status == "cancelling" || status == "cancelled") cancel(running.id)
                                    }
                                    wake.trySend(Unit)
                                }
                                "video.export.requested" -> wake.trySend(Unit)
                                "video.export.cancelled" -> {
                                    val payload = event.optJSONObject("payload") ?: return@collect
                                    val id = payload.optString("jobId")
                                    if (id.isNotBlank() &&
                                        (payload.optString("status") == "cancelling" || active.get()?.id == id)) cancel(id)
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w(TAG, "Video event connection ended", failure)
                    }
                    if (host.isAlive) delay(500L) // reconnect on actual disconnect, not a job polling loop
                }
            } finally {
                active.get()?.task?.cancel()
                wake.close()
            }
        }

        try {
            for (signal in wake) {
                while (host.isAlive) {
                    val claimed = try {
                        try { host.claimVideoJob(workerId) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) {
                            // Retry the same claim identity once after an unconfirmed transport result.
                            delay(350L)
                            host.claimVideoJob(workerId)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w(TAG, "Video claim not confirmed", failure)
                        // A disconnected request may have claimed one job; never execute an unconfirmed payload.
                        break
                    } ?: break
                    val id = claimed.getString("jobId")
                    var artifact: Artifact? = null
                    val ownedOutput = AtomicReference<Output?>(null)
                    val result = JSONObject().put("workerId", workerId)
                    // supervisorScope isolates a cancelled or failed export from the owner listener.
                    kotlinx.coroutines.supervisorScope {
                        val task = async(start = CoroutineStart.LAZY) {
                            val spec = VideoBridgeClient.json.decodeFromString<ClaimedVideoJob>(claimed.toString()).validate()
                            render(context.applicationContext, spec, ownedOutput)
                        }
                        val running = Active(id, task)
                        active.set(running)
                        if (claimed.optString("status") == "cancelling" || cancelling.get() == id) task.cancel(CancellationException("Video export cancelled"))
                        try {
                            artifact = task.await()
                            result.put("status", "completed").put("artifact", artifact.receipt)
                        } catch (cancelled: CancellationException) {
                            ownedOutput.get()?.remove()
                            currentCoroutineContext().ensureActive()
                            result.put("status", "cancelled").put("error", "Video export cancelled")
                        } catch (failure: Exception) {
                            ownedOutput.get()?.remove()
                            result.put("status", "failed").put("error", failure.message ?: failure.javaClass.simpleName)
                        } finally {
                            active.compareAndSet(running, null)
                        }
                    }
                    if (cancelling.compareAndSet(id, null) && result.optString("status") == "completed") {
                        artifact?.remove()
                        artifact = null
                        result.remove("artifact")
                        result.put("status", "cancelled").put("error", "Video export cancelled")
                    }
                    finish(host, id, result, artifact)
                }
            }
        } finally {
            events.cancel()
            active.getAndSet(null)?.task?.cancel()
            wake.close()
        }
    }

    private suspend fun finish(host: RustLocalBridge.Session, id: String, result: JSONObject, artifact: Artifact?) {
        try {
            val receipt = host.finishVideoJob(id, result)
            if (receipt.optJSONObject("job")?.optString("status") == "cancelled") artifact?.remove()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Never re-render. A receipt can have arrived even if the HTTP response was lost.
            val state = try { host.videoJobStatus(id).optString("status") }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            if (state == "cancelled") artifact?.remove()
            else if (state == "cancelling") {
                artifact?.remove()
                try {
                    host.finishVideoJob(id, JSONObject().put("workerId", result.getString("workerId"))
                        .put("status", "cancelled").put("error", "Video export cancelled"))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (retry: Exception) { Log.w(TAG, "Video cancellation receipt not confirmed", retry) }
            } else if (state == "running") {
                // Submit the same receipt after the authoritative job proves it was not terminal; never replay Media3.
                try { host.finishVideoJob(id, result) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (retry: Exception) { Log.w(TAG, "Video terminal receipt not confirmed", retry) }
            } else if (state != "completed" && state != "failed") {
                Log.w(TAG, "Video terminal receipt not confirmed", failure)
            }
        }
    }

    private suspend fun render(context: Context, spec: ClaimedVideoJob, owned: AtomicReference<Output?>): Artifact = withContext(Dispatchers.IO) {
        val sourceUri = authorizedSource(context, spec.plan.probe.contentUri)
        val dir = File(context.filesDir, "video_exports").apply { mkdirs() }
        val output = File.createTempFile("agclio_export_", ".mp4", dir)
        val srtFile = File(dir, output.nameWithoutExtension + ".srt")
        owned.set(Output(output,srtFile))
        var committed = false
        try {
            val terminal = Media3VideoEngine.exportPlan(context, sourceUri, spec.plan, output,
                spec.resolutionValue(), spec.srt.takeIf { spec.includeSrt })
                .first { it is Media3VideoEngine.ExportState.Completed || it is Media3VideoEngine.ExportState.Failed }
            if (terminal is Media3VideoEngine.ExportState.Failed) throw terminal.cause ?: IllegalStateException(terminal.message)
            val complete = terminal as Media3VideoEngine.ExportState.Completed
            check(complete.outputFile == output && output.isFile && output.length() > 0) { "导出文件不存在或为空" }
            val duration = complete.durationMs
            check(duration > 0) { "导出文件没有可核验的时长" }
            val hasSrt = spec.includeSrt && !spec.srt.isNullOrBlank()
            if (hasSrt) check(complete.srtFile == srtFile && srtFile.isFile && srtFile.length() > 0) {
                "所选版本的字幕文件未正确生成"
            }
            val authority = context.packageName + ".fileprovider"
            val body = JSONObject().put("fileUri", FileProvider.getUriForFile(context, authority, output).toString())
                .put("sizeBytes", output.length()).put("durationMs", duration)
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

    private fun authorizedSource(context: Context, raw: String?): Uri {
        val uri = Uri.parse(requireNotNull(raw) { "视频工程没有源文件 URI" })
        when (uri.scheme) {
            "content" -> {
                val granted = context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission } ||
                    context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
                    PackageManager.PERMISSION_GRANTED
                check(granted) { "源视频访问授权已失效，请重新选择源文件" }
            }
            "file" -> {
                val file = File(requireNotNull(uri.path)).canonicalFile
                val imports = listOf(File(context.filesDir, "video_imports"), File(context.cacheDir, "video_imports"))
                check(imports.any { file.toPath().startsWith(it.canonicalFile.toPath()) } && file.isFile) {
                    "源视频不是已导入的本地文件或已不存在"
                }
                return Uri.fromFile(file)
            }
            else -> error("视频工程必须引用已授权的本地源文件")
        }
        return uri
    }

    private const val TAG = "VideoExportHost"
}
