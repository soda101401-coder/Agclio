package com.agclio.core.voice

import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class OfflineSpeechPackTest {
    @Test fun downloadAndRecognitionUseOneTag() {
        val device = Locale.forLanguageTag("zh-CN")
        assertEquals("zh-CN", offlineSpeechLanguage("", device))
        assertEquals("en-US", offlineSpeechLanguage(" en_us ", device))
        assertEquals("zh-Hant-TW", offlineSpeechLanguage("zh-Hant-TW", device))
        assertNull(offlineSpeechLanguage("en--US", device))
        assertNull(offlineSpeechLanguage("???", device))
    }

    @Test fun onlyTheRequestedInstalledLanguageIsReady() {
        fun state(tag: String) = offlineSpeechStatus(tag,
            installed = listOf("en-us"), pending = listOf("ja-JP"), supported = listOf("zh-CN", "en-US", "ja-JP"))
        assertEquals(SpeechPackPhase.READY, state("en-US"))
        assertEquals(SpeechPackPhase.SCHEDULED, state("ja-JP"))
        assertEquals(SpeechPackPhase.AVAILABLE, state("zh-CN"))
        assertEquals(SpeechPackPhase.UNSUPPORTED, state("zh-TW"))
        assertEquals(SpeechPackPhase.UNSUPPORTED, state("de-DE"))
    }

    @Test fun noInventoryIsNotAnInstalledOrUnsupportedPack() {
        assertEquals(SpeechPackPhase.UNKNOWN, offlineSpeechStatus("zh-CN", emptyList(), emptyList(), emptyList()))
    }

    @Test fun onlyMissingListenerSupportAllowsAnUntrackedDownloadRequest() {
        assertEquals(true, requestWithoutListener(SpeechRecognizer.ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS))
        assertEquals(false, requestWithoutListener(SpeechRecognizer.ERROR_NETWORK))
        assertEquals(false, requestWithoutListener(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS))
        assertEquals(false, requestWithoutListener(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED))
    }

    @Test fun earlyStopWaitsForAndroidAndIsDispatchedOnce() {
        val gate = OfflineSpeechStopGate()
        assertEquals(true, gate.startListening { })
        assertEquals(false, gate.requestStop())
        assertEquals(false, gate.requestStop())
        assertEquals(true, gate.ready())
        assertEquals(false, gate.ready())
        assertEquals(false, gate.requestStop())
    }

    @Test fun aReadyRecognizerStopsOnceButANaturallyFinishedTurnDoesNotStopAgain() {
        val ready = OfflineSpeechStopGate()
        assertEquals(true, ready.startListening { })
        assertEquals(false, ready.ready())
        assertEquals(true, ready.requestStop())
        assertEquals(false, ready.requestStop())

        val ended = OfflineSpeechStopGate()
        assertEquals(true, ended.startListening { })
        ended.ready()
        ended.ended()
        assertEquals(false, ended.requestStop())
        assertEquals(false, ended.ready())
    }

    @Test fun stopInPreparationPreventsAnyLateNativeStartOrReplacement() {
        val gate = OfflineSpeechStopGate()
        var starts = 0
        gate.recordStop()
        assertEquals(true, gate.stoppedBeforeListening())
        assertEquals(false, gate.startListening { starts++ })
        assertEquals(false, gate.prepareReplacement())
        assertEquals(false, gate.ready())
        assertEquals(0, starts)
    }

    @Test fun stopAfterAutoReplacementPreparedIsRetainedUntilNewDictation() {
        val gate = OfflineSpeechStopGate()
        var starts = 0
        assertEquals(true, gate.startListening { starts++ })
        assertEquals(true, gate.prepareReplacement())
        gate.recordStop()
        assertEquals(true, gate.stoppedBeforeListening())
        assertEquals(false, gate.startListening { starts++ })
        assertEquals(false, gate.prepareReplacement())
        assertEquals(true, OfflineSpeechStopGate().startListening { starts++ })
        assertEquals(2, starts)
    }

    @Test fun offlineDispatchDoesNotNeedSupportPreflightAndReplacesAtMostOnce() {
        val gate = OfflineSpeechStopGate()
        var calls = 0
        assertEquals(true, gate.startListening { calls++ })
        assertEquals(true, gate.awaitingReadiness())
        assertEquals(true, gate.canReplaceBeforeCapture())
        assertEquals(true, gate.prepareReplacement())
        assertEquals(false, gate.awaitingReadiness())
        assertEquals(true, gate.startListening { calls++ })
        assertEquals(false, gate.prepareReplacement())
        assertEquals(2, calls)
    }

    @Test fun readinessOrActualAudioForbidsFallbackBeforeOrAfterStop() {
        val ready = OfflineSpeechStopGate()
        ready.startListening { }
        ready.ready()
        assertEquals(false, ready.canReplaceBeforeCapture())
        assertEquals(false, ready.prepareReplacement())
        assertEquals(false, ready.awaitingReadiness())

        val captured = OfflineSpeechStopGate()
        captured.startListening { }
        captured.observedAudio()
        assertEquals(false, captured.canReplaceBeforeCapture())
        assertEquals(false, captured.prepareReplacement())
        captured.recordStop()
        assertEquals(false, captured.prepareReplacement())
        assertEquals(true, captured.ready())
        assertEquals(false, captured.ready())
    }

    @Test fun expiredStartupOrStoppedNativeAttemptDoesNotCreateReplacement() {
        val gate = OfflineSpeechStopGate()
        assertEquals(true, gate.startListening { })
        gate.recordStop()
        assertEquals(true, gate.awaitingReadiness())
        assertEquals(false, gate.prepareReplacement())
        gate.ended()
        assertEquals(false, gate.awaitingReadiness())
        assertEquals(false, gate.prepareReplacement())
    }

    @Test fun standardFallbackDependsOnRequestedAutoNotGenericFallbackFlag() {
        val manual = DictationRequestConfig(SttProviderKind.SYSTEM_OFFLINE, "", "",
            VoiceCredentialSlot.DICTATION_STT, "en-US", "", false)
        assertEquals(false, manual.permitsStandardSystemFallback)
        assertEquals(false, manual.copy(allowAutoFallback = true).permitsStandardSystemFallback)
        val resolvedAuto = manual.copy(requestedProvider = SttProviderKind.AUTO)
        assertEquals(true, resolvedAuto.permitsStandardSystemFallback)
        assertEquals(false, resolvedAuto.copy(provider = SttProviderKind.APP_LOCAL).permitsStandardSystemFallback)
    }
}
