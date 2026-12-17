package ai.antigem.core.voice

import java.io.File

data class LegacySpeechFile(val id: String, val name: String, val bytes: Long)

/** Older versions could save these artifacts but never included their inference engines. */
class LegacySpeechFiles(private val directory: File) {
    private val knownFiles = mapOf(
        "sensevoice-small-int8.tar.bz2" to "SenseVoice Small",
        "silero_vad.onnx" to "Silero VAD",
        "ten_vad.onnx" to "TEN-VAD",
        "kokoro-82m-multi-int8.tar.bz2" to "Kokoro-82M Multi-Lang",
    )

    fun files(): List<LegacySpeechFile> = knownFiles.mapNotNull { (id, name) ->
        File(directory, id).takeIf { it.isFile }?.let { LegacySpeechFile(id, name, it.length()) }
    }

    fun delete(id: String): Boolean = id in knownFiles && File(directory, id).delete()
}
