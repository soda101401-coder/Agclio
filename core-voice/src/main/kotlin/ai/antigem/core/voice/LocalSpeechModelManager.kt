package ai.antigem.core.voice

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

object LocalSpeechModelCatalog {
    val models: List<LocalSpeechModelSpec> = listOf(
        LocalSpeechModelSpec(
            id = "sensevoice-small-int8",
            displayName = "SenseVoice Small (int8)",
            role = "STT",
            languages = "zh / en / ja / ko / yue",
            approxSizeMb = 238,
            downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17.tar.bz2",
            fileName = "sensevoice-small-int8.tar.bz2"
        ),
        LocalSpeechModelSpec(
            id = "silero-vad",
            displayName = "Silero VAD",
            role = "VAD",
            languages = "Multilingual",
            approxSizeMb = 1,
            downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
            fileName = "silero_vad.onnx"
        ),
        LocalSpeechModelSpec(
            id = "ten-vad",
            displayName = "TEN-VAD",
            role = "VAD",
            languages = "Multilingual",
            approxSizeMb = 1,
            downloadUrl = "https://github.com/TEN-framework/ten-vad/raw/main/include/onnx/ten-vad.onnx",
            fileName = "ten_vad.onnx"
        ),
        LocalSpeechModelSpec(
            id = "kokoro-82m-multi-int8",
            displayName = "Kokoro-82M Multi-Lang (int8)",
            role = "TTS",
            languages = "en / zh / ja / es / fr",
            approxSizeMb = 132,
            downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-multi-lang-v1_0.tar.bz2",
            fileName = "kokoro-82m-multi-int8.tar.bz2"
        )
    )
}

/**
 * Manages optional on-device speech model artifacts (SenseVoice, Silero VAD, TEN-VAD, Kokoro)
 * stored under app-private filesDir/voice_models.
 */
class LocalSpeechModelManager(
    private val context: Context
) {
    private val modelsDir: File = File(context.applicationContext.filesDir, "voice_models")
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _statuses = MutableStateFlow(buildStatuses())
    val statuses: StateFlow<List<LocalSpeechModelStatus>> = _statuses.asStateFlow()

    fun refresh() {
        _statuses.value = buildStatuses()
    }

    suspend fun download(modelId: String): Result<Unit> = withContext(Dispatchers.IO) {
        val spec = LocalSpeechModelCatalog.models.firstOrNull { it.id == modelId }
            ?: return@withContext Result.failure(IllegalArgumentException("Unknown model: $modelId"))

        if (!modelsDir.exists() && !modelsDir.mkdirs()) {
            val err = IOException("Unable to create model directory: ${modelsDir.absolutePath}")
            updateSingle(modelId) { it.copy(isDownloading = false, error = err.message) }
            return@withContext Result.failure(err)
        }

        val targetFile = File(modelsDir, spec.fileName)
        val partFile = File(modelsDir, "${spec.fileName}.part")

        updateSingle(modelId) {
            it.copy(isDownloading = true, progress = 0f, error = null)
        }

        val result = runCatching {
            val request = Request.Builder().url(spec.downloadUrl).get().build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Download failed (${response.code}) for ${spec.displayName}")
                }
                val body = response.body ?: throw IOException("Empty download response")
                val totalBytes = body.contentLength()
                val buffer = ByteArray(16 * 1024)
                var downloaded = 0L
                var lastReportedProgress = -1f

                FileOutputStream(partFile).use { out ->
                    body.byteStream().use { input ->
                        while (isActive) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                val progress = (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                if (progress - lastReportedProgress >= 0.02f || progress >= 1f) {
                                    lastReportedProgress = progress
                                    updateSingle(modelId) {
                                        it.copy(isDownloading = true, progress = progress)
                                    }
                                }
                            }
                        }
                    }
                    out.flush()
                }

                if (!isActive) {
                    partFile.delete()
                    throw IOException("Download cancelled")
                }

                if (targetFile.exists()) {
                    targetFile.delete()
                }
                if (!partFile.renameTo(targetFile)) {
                    throw IOException("Failed to finalize model file ${spec.fileName}")
                }
            }
        }

        if (result.isFailure) {
            partFile.delete()
            val message = result.exceptionOrNull()?.message ?: "Download failed"
            updateSingle(modelId) {
                it.copy(isDownloading = false, progress = 0f, error = message)
            }
        } else {
            refresh()
        }
        result
    }

    fun delete(modelId: String): Boolean {
        val spec = LocalSpeechModelCatalog.models.firstOrNull { it.id == modelId } ?: return false
        val targetFile = File(modelsDir, spec.fileName)
        val partFile = File(modelsDir, "${spec.fileName}.part")
        if (partFile.exists()) partFile.delete()
        val deleted = if (targetFile.exists()) targetFile.delete() else false
        refresh()
        return deleted
    }

    fun totalInstalledBytes(): Long =
        LocalSpeechModelCatalog.models.sumOf { spec ->
            val file = File(modelsDir, spec.fileName)
            if (file.isFile) file.length() else 0L
        }

    private fun buildStatuses(): List<LocalSpeechModelStatus> =
        LocalSpeechModelCatalog.models.map { spec ->
            val file = File(modelsDir, spec.fileName)
            val installed = file.isFile && file.length() > 0L
            LocalSpeechModelStatus(
                spec = spec,
                isInstalled = installed,
                installedBytes = if (installed) file.length() else 0L
            )
        }

    private fun updateSingle(
        modelId: String,
        transform: (LocalSpeechModelStatus) -> LocalSpeechModelStatus
    ) {
        _statuses.value = _statuses.value.map { status ->
            if (status.spec.id == modelId) transform(status) else status
        }
    }
}
