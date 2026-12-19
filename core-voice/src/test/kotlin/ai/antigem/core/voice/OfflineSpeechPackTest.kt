package ai.antigem.core.voice

import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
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
        assertEquals(false, gate.requestStop())
        assertEquals(false, gate.requestStop())
        assertEquals(true, gate.ready())
        assertEquals(false, gate.ready())
        assertEquals(false, gate.requestStop())
    }

    @Test fun aReadyRecognizerStopsOnceButANaturallyFinishedTurnDoesNotStopAgain() {
        val ready = OfflineSpeechStopGate()
        assertEquals(false, ready.ready())
        assertEquals(true, ready.requestStop())
        assertEquals(false, ready.requestStop())

        val ended = OfflineSpeechStopGate()
        ended.ready()
        ended.ended()
        assertEquals(false, ended.requestStop())
        assertEquals(false, ended.ready())
    }

    @Test fun legacyArtifactsAreNeverActiveAndOnlyExplicitlySelectedFilesCanBeRemoved() {
        val root = java.nio.file.Files.createTempDirectory("voice-legacy").toFile()
        try {
            val model = File(root, "sensevoice-small-int8.tar.bz2").apply { writeText("not a model") }
            val unrelated = File(root, "other.bin").apply { writeText("keep") }
            val manager = LegacySpeechFiles(root)
            assertEquals("SenseVoice Small", manager.files().single().name)
            assertEquals(model.length(), manager.files().single().bytes)
            assertEquals(false, manager.delete("other.bin"))
            assertEquals(true, manager.delete(manager.files().single().id))
            assertEquals(emptyList<LegacySpeechFile>(), manager.files())
            assertEquals("keep", unrelated.readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
