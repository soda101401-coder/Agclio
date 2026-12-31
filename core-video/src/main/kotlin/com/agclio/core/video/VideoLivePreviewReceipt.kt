package com.agclio.core.video

import android.content.Context
import android.os.FileObserver
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.collect
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/** Ephemeral host receipt, not a second edit-plan store. Both app processes use the same cache. */
internal object VideoLivePreviewReceipt {
    private fun root(context: Context): File = File(context.cacheDir, "video-live-preview")

    private fun directory(context: Context, generation: String): File {
        require(generation.isNotBlank() && File(generation).name == generation)
        return File(root(context), generation)
    }

    private fun filename(planId: String): String {
        require(planId.isNotBlank() && File(planId).name == planId)
        return "$planId.json"
    }

    private fun frameFile(dir: File, planId: String): File = File(dir, filename(planId) + ".frame")

    // The runtime service owns one confirmed shared bridge generation. A newly confirmed
    // owner retires the preceding generation's transient IPC files, never project assets.
    fun retirePreviousGenerations(context: Context, generation: String) {
        val current = directory(context, generation)
        root(context).listFiles().orEmpty().filter { it.isDirectory && it != current }.forEach { it.deleteRecursively() }
    }

    fun write(context: Context, generation: String, state: VideoLivePreviewState, previous: VideoLivePreviewState?) {
        val dir = directory(context, generation).apply { mkdirs() }
        // Frame bytes are replaced only for a new real capture. Phase/metadata updates
        // do not repeatedly Base64-encode or write the same JPEG.
        val jpeg = state.previewJpegBytes
        val framePath = frameFile(dir, state.planId)
        if (jpeg != null && (previous?.frameSeq != state.frameSeq || !framePath.isFile)) {
            val file = AtomicFile(framePath)
            val out = file.startWrite()
            try {
                val frame = DataOutputStream(out)
                frame.writeLong(state.frameSeq)
                frame.writeInt(state.frameVersion)
                frame.write(jpeg)
                frame.flush()
                file.finishWrite(out)
            } catch (failure: Exception) {
                file.failWrite(out)
                throw failure
            }
        }
        val file = AtomicFile(File(dir, filename(state.planId)))
        val bytes = encode(state).toString().toByteArray(Charsets.UTF_8)
        val out = file.startWrite()
        try {
            out.write(bytes)
            file.finishWrite(out)
        } catch (failure: Exception) {
            file.failWrite(out)
            throw failure
        }
    }

    fun observe(context: Context, generation: String, planId: String): Flow<VideoLivePreviewState?> =
        callbackFlow {
            val dir = directory(context, generation).apply { mkdirs() }
            val name = filename(planId)
            val watcher = object : FileObserver(dir, MOVED_TO or CLOSE_WRITE or DELETE) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == name) trySend(Unit)
                }
            }
            watcher.startWatching()
            // Watch first: publication between subscription and first read is not lost.
            trySend(Unit)
            awaitClose { watcher.stopWatching() }
        }.conflate().let { changes ->
            // One receipt reader owns this frame cache. The frame sidecar carries its own
            // sequence/version, so a concurrent new file cannot impersonate older metadata.
            kotlinx.coroutines.flow.flow {
                var previous: VideoLivePreviewState? = null
                changes.collect {
                    val current = runCatching {
                        val dir = directory(context, generation)
                        // Do not call AtomicFile recovery in the other process while it writes .new.
                        val metadata = decode(JSONObject(File(dir, filename(planId)).readText()))
                            .takeIf { it.planId == planId } ?: return@runCatching null
                        val jpeg = if (metadata.frameSeq == 0L) null
                        else if (previous?.frameSeq == metadata.frameSeq && previous?.frameVersion == metadata.frameVersion) {
                            previous?.previewJpegBytes
                        } else null
                        val frame = jpeg ?: if (metadata.frameSeq > 0L) {
                            runCatching {
                                DataInputStream(frameFile(dir, planId).inputStream()).use {
                                    if (it.readLong() == metadata.frameSeq && it.readInt() == metadata.frameVersion) it.readBytes()
                                    else null
                                }
                            }.getOrNull()
                        } else null
                        metadata.copy(previewJpegBytes = frame)
                    }.getOrNull()
                    previous = current
                    emit(current)
                }
            }
        }.flowOn(Dispatchers.IO)

    private fun encode(state: VideoLivePreviewState): JSONObject = JSONObject()
        .put("planId", state.planId).put("phase", state.phase.wire).put("running", state.running)
        .put("version", state.version).put("outputDurationMs", state.outputDurationMs)
        .put("aspectRatio", state.aspectRatio ?: JSONObject.NULL)
        .put("frameWidth", state.frameWidth).put("frameHeight", state.frameHeight)
        .put("frameVersion", state.frameVersion).put("frameSeq", state.frameSeq)
        .put("previewError", state.previewError ?: JSONObject.NULL)
        .put("updatedAtMs", state.updatedAtMs)

    private fun decode(value: JSONObject): VideoLivePreviewState = VideoLivePreviewState(
        planId = value.getString("planId"),
        phase = VideoLivePhase.fromWire(value.getString("phase")),
        running = value.getBoolean("running"),
        version = value.getInt("version"),
        outputDurationMs = value.getLong("outputDurationMs"),
        aspectRatio = value.optString("aspectRatio").takeUnless { it.isBlank() || it == "null" },
        frameWidth = value.getInt("frameWidth"),
        frameHeight = value.getInt("frameHeight"),
        frameVersion = value.getInt("frameVersion"),
        frameSeq = value.getLong("frameSeq"),
        previewError = value.optString("previewError").takeUnless { it.isBlank() || it == "null" },
        updatedAtMs = value.getLong("updatedAtMs"),
    )
}
