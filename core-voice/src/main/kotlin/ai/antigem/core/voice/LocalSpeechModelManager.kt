package ai.antigem.core.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.ModelDownloadListener
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.MainThread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.IllformedLocaleException
import java.util.Locale

enum class SpeechPackPhase {
    CHECKING, NO_SERVICE, INVALID_LANGUAGE, UNSUPPORTED, UNKNOWN, AVAILABLE,
    DOWNLOADING, REQUESTED, SCHEDULED, READY, FAILED
}

data class OfflineSpeechPack(
    val language: String,
    val phase: SpeechPackPhase,
    val progress: Int? = null,
    val errorCode: Int? = null,
)

fun offlineSpeechLanguage(value: String, device: Locale = Locale.getDefault()): String? {
    val tag = value.trim().ifBlank { device.toLanguageTag() }.replace('_', '-')
    return try {
        Locale.Builder().setLanguageTag(tag).build().takeIf { it.language.isNotEmpty() }?.toLanguageTag()
    } catch (_: IllformedLocaleException) {
        null
    }
}

internal fun offlineSpeechStatus(
    tag: String,
    installed: List<String>,
    pending: List<String>,
    supported: List<String>,
): SpeechPackPhase {
    fun List<String>.includesTag() = any { it.replace('_', '-').equals(tag, ignoreCase = true) }
    return when {
        installed.includesTag() -> SpeechPackPhase.READY
        pending.includesTag() -> SpeechPackPhase.SCHEDULED
        supported.includesTag() -> SpeechPackPhase.AVAILABLE
        installed.isEmpty() && pending.isEmpty() && supported.isEmpty() -> SpeechPackPhase.UNKNOWN
        else -> SpeechPackPhase.UNSUPPORTED
    }
}

internal const val OFFLINE_SPEECH_SUPPORT_TIMEOUT_MS = 8_000L

internal fun createOfflineSpeechRecognizer(context: Context): SpeechRecognizer =
    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)

internal fun offlineSpeechStatus(tag: String, result: RecognitionSupport): SpeechPackPhase =
    offlineSpeechStatus(tag, result.installedOnDeviceLanguages,
        result.pendingOnDeviceLanguages, result.supportedOnDeviceLanguages)

internal fun requestWithoutListener(error: Int): Boolean =
    error == SpeechRecognizer.ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS

// The request queried/downloaded in Settings must be identical to the microphone's request.
internal fun offlineSpeechIntent(language: String) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
    putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
}

/** Android owns the installed language data. No microphone or model network call is made by check(). */
object LocalSpeechModelManager {
    private val current = MutableStateFlow(OfflineSpeechPack("", SpeechPackPhase.CHECKING))
    val status = current.asStateFlow()
    private var recognizer: SpeechRecognizer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var supportTimeout: Runnable? = null

    @MainThread
    fun check(context: Context, language: String) {
        // Keep an outstanding user-initiated download alive across navigation and rotation.
        if (current.value.phase == SpeechPackPhase.DOWNLOADING) return
        releaseCheck()
        val tag = offlineSpeechLanguage(language)
        if (tag == null) {
            current.value = OfflineSpeechPack(language, SpeechPackPhase.INVALID_LANGUAGE)
            return
        }
        request(context.applicationContext, tag, download = false)
    }

    @MainThread
    fun releaseCheck() {
        if (current.value.phase == SpeechPackPhase.CHECKING) close()
    }

    @MainThread
    fun download(context: Context, language: String) {
        val pack = current.value
        if (pack.language != offlineSpeechLanguage(language) ||
            pack.phase !in setOf(SpeechPackPhase.AVAILABLE, SpeechPackPhase.UNKNOWN, SpeechPackPhase.FAILED)) return
        request(context.applicationContext, pack.language, download = true)
    }

    private fun close() {
        supportTimeout?.let(handler::removeCallbacks)
        supportTimeout = null
        val owner = recognizer
        recognizer = null
        owner?.destroy()
    }

    private fun request(app: Context, tag: String, download: Boolean) {
        current.value = OfflineSpeechPack(tag, if (download) SpeechPackPhase.DOWNLOADING else SpeechPackPhase.CHECKING)
        try {
            val owner = createOfflineSpeechRecognizer(app)
            recognizer = owner
            fun finish(phase: SpeechPackPhase, code: Int? = null) {
                if (recognizer !== owner) return
                close()
                current.value = OfflineSpeechPack(tag, phase, errorCode = code)
            }
            val intent = offlineSpeechIntent(tag)
            // Binding failures reach RecognitionListener even when the caller only queries support.
            owner.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onResults(results: Bundle?) = Unit
                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
                override fun onError(error: Int) = finish(
                    when (error) {
                        SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> SpeechPackPhase.NO_SERVICE
                        else -> SpeechPackPhase.FAILED
                    },
                    error,
                )
            })
            if (download) {
                owner.triggerModelDownload(intent, app.mainExecutor, object : ModelDownloadListener {
                    override fun onProgress(completedPercent: Int) {
                        if (recognizer === owner) current.value = current.value.copy(progress = completedPercent)
                    }

                    override fun onSuccess() = finish(SpeechPackPhase.READY)
                    override fun onScheduled() = finish(SpeechPackPhase.SCHEDULED)
                    override fun onError(error: Int) {
                        if (recognizer !== owner) return
                        if (!requestWithoutListener(error)) {
                            finish(SpeechPackPhase.FAILED, error)
                            return
                        }
                        // Some device services implement only the original, untracked download.
                        // That API has no receipt; only a later support query can confirm readiness.
                        try {
                            owner.triggerModelDownload(intent)
                            finish(SpeechPackPhase.REQUESTED)
                        } catch (_: UnsupportedOperationException) {
                            finish(SpeechPackPhase.FAILED, error)
                        } catch (_: SecurityException) {
                            finish(SpeechPackPhase.FAILED, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
                        }
                    }
                })
            } else {
                val timeout = Runnable { finish(SpeechPackPhase.FAILED) }
                supportTimeout = timeout
                handler.postDelayed(timeout, OFFLINE_SPEECH_SUPPORT_TIMEOUT_MS)
                owner.checkRecognitionSupport(intent, app.mainExecutor, object : RecognitionSupportCallback {
                    override fun onSupportResult(result: RecognitionSupport) {
                        finish(offlineSpeechStatus(tag, result))
                    }

                    override fun onError(error: Int) = finish(
                        when (error) {
                            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> SpeechPackPhase.UNSUPPORTED
                            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> SpeechPackPhase.AVAILABLE
                            SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> SpeechPackPhase.NO_SERVICE
                            else -> SpeechPackPhase.UNKNOWN
                        }, error
                    )
                })
            }
        } catch (_: UnsupportedOperationException) {
            close()
            current.value = OfflineSpeechPack(tag, SpeechPackPhase.NO_SERVICE)
        } catch (_: SecurityException) {
            close()
            current.value = OfflineSpeechPack(tag, SpeechPackPhase.FAILED,
                errorCode = SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
        }
    }
}
