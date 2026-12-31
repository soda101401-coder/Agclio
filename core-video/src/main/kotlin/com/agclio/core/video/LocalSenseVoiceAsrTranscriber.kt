package com.agclio.core.video

import android.content.Context
import com.agclio.data.local.AndroidVoiceInference
import com.agclio.data.local.AppVoiceModels
import java.io.File

/**
 * On-device SenseVoice ASR adapter implementing [AsrTranscriber] directly via
 * `:core-platform`'s in-process sherpa-onnx [AndroidVoiceInference].
 * Shares the exact same downloaded SenseVoice model with Agclio voice input.
 */
class LocalSenseVoiceAsrTranscriber(
    context: Context,
    private val onSound: ((Long, Long, String, String) -> Unit)? = null,
) : AsrTranscriber {
    private val appContext = context.applicationContext

    fun isAvailable(): Boolean = AppVoiceModels.observe(appContext).hasModel

    internal val usesDefaultCacheContract: Boolean get() = onSound == null

    override suspend fun transcribe(wavFile: File, language: String): Transcript {
        val timed = AndroidVoiceInference.transcribeTimed(
            context = appContext,
            wavFile = wavFile,
            language = language,
            onSound = onSound,
        )
        return Transcript(
            language = language,
            tokens = timed.mapIndexed { idx, token ->
                Token(
                    id = idx,
                    text = token.text,
                    startMs = token.startMs,
                    endMs = token.endMs,
                    kind = TokenKind.WORD,
                    deleted = false,
                    timingAccuracy = "estimated",
                )
            },
        )
    }
}

