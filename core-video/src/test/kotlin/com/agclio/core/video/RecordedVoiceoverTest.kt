package com.agclio.core.video

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RecordedVoiceoverTest {
    @Test fun zeroWaitsAndNegativeTerminatesWithoutFinishing() = runBlocking {
        var calls = 0
        var waits = 0
        var finalized = false
        val sink = object : VoiceoverWavSink {
            override fun reset(header: ByteArray) {}
            override fun append(bytes: ByteArray, count: Int) {}
            override fun finish(header: ByteArray, totalBytes: Long) { finalized = true }
        }
        val result = runCatching {
            captureVoiceoverWav(16000, ShortArray(4096), { true }, {
                when (++calls) { 1 -> 0; 2 -> 4096; else -> -6 } // AudioRecord.ERROR_DEAD_OBJECT
            }, { waits++ }, sink)
        }
        assertTrue(result.isFailure)
        assertEquals(3, calls)
        assertEquals(1, waits)
        assertFalse(finalized)
    }

    @Test fun overlappingStopDoesNotMaskPermanentErrors() = runBlocking {
        for ((code, confirmed, expectedSuccess) in listOf(
            Triple(-6, true, false), // DEAD_OBJECT despite an explicit stop
            Triple(-1, true, false), // generic native failure
            Triple(-2, true, false), // BAD_VALUE
            Triple(-3, false, false), // no successful stop receipt
            Triple(-3, true, true), // expected interruption of a confirmed stop
        )) {
            var active = true
            var calls = 0
            var finalized = false
            val sink = object : VoiceoverWavSink {
                override fun reset(header: ByteArray) {}
                override fun append(bytes: ByteArray, count: Int) {}
                override fun finish(header: ByteArray, totalBytes: Long) { finalized = true }
            }
            val result = runCatching {
                captureVoiceoverWav(16000, ShortArray(4096), { active }, {
                    if (++calls == 1) 4096 else { active = false; code }
                }, {}, sink, confirmedStop = { confirmed })
            }
            assertEquals(expectedSuccess, result.isSuccess)
            assertEquals(expectedSuccess, finalized)
            assertEquals(2, calls)
        }
    }

    @Test fun validStopWritesHeaderAndLength() = runBlocking {
        val file = File.createTempFile("voiceover", ".wav")
        try {
            var active = true
            val bytes = RandomAccessFile(file, "rw").use {
                captureVoiceoverWav(16000, ShortArray(4000), { active },
                    { active = false; 4000 }, {}, RandomAccessVoiceoverSink(it))
            }
            assertEquals(8000L, bytes)
            assertTrue(validateVoiceoverWav(file, 16000, bytes))
            RandomAccessFile(file, "rw").use { it.seek(40); it.writeInt(0) }
            assertFalse(validateVoiceoverWav(file, 16000, bytes))
        } finally { file.delete() }
    }

    @Test fun writeOrHeaderFailureCannotReturnClip() = runBlocking {
        for (failAppend in listOf(true, false)) {
            var active = true
            val sink = object : VoiceoverWavSink {
                override fun reset(header: ByteArray) {}
                override fun append(bytes: ByteArray, count: Int) {
                    if (failAppend) throw IOException("disk write failed")
                }
                override fun finish(header: ByteArray, totalBytes: Long) { throw IOException("header write failed") }
            }
            assertTrue(runCatching {
                captureVoiceoverWav(16000, ShortArray(4000), { active },
                    { active = false; 4000 }, {}, sink)
            }.isFailure)
        }
    }

    private val probe = MediaProbe(250L, 0, 0, contentUri = "file:///mic.wav")
    private fun plan() = EditPlan("project", 1, EditStyle.NATURAL, AspectRatio.ORIGINAL,
        CaptionPreset.CLEAN, SafeZone(0f, 0f, 0f, 0f), probe = probe)

    @Test fun unknownRegisterAndPatchReceiptsReconcileAndNeverDuplicate() = runBlocking {
        var current = plan()
        var registers = 0
        var patches = 0
        suspend fun mount() = mountRecordedVoiceover(
            "project", "mic_id", probe, 10L, { current }, { it }, register = {
                registers++
                current = current.copy(version = 2, assets = listOf(MediaAsset("mic_id", AssetKind.AUDIO, probe)))
                throw IOException("register response lost")
            }, patch = { version, clip ->
                assertEquals(2, version)
                patches++
                current = current.copy(version = 3, audioTracks = listOf(clip))
                throw IOException("patch response lost")
            })
        assertTrue(runCatching { mount() }.isFailure)
        assertTrue(runCatching { mount() }.isFailure)
        assertEquals(current, mount())
        assertEquals(1, registers)
        assertEquals(1, patches)
        assertEquals(1, current.audioTracks.size)
    }

    @Test fun wrongOwnerOrUnconfirmedTrackDoesNotReportMount() = runBlocking {
        val original = plan()
        val asset = MediaAsset("mic_id", AssetKind.AUDIO, probe)
        val result = runCatching {
            mountRecordedVoiceover("project", "mic_id", probe, 10L, { original.copy(planId = "other") },
                { it }, { error("wrong owner registration") }, { _, _ -> error("wrong owner patch") })
        }
        assertTrue(result.isFailure)
        assertTrue(runCatching {
            mountRecordedVoiceover("project", "mic_id", probe, 10L, { original.copy(assets = listOf(asset)) },
                { it }, { error("redundant registration") }, { _, _ -> original.copy(assets = listOf(asset)) })
        }.isFailure)
    }
}
