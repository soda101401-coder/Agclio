package com.agclio.core.voice

import java.io.Closeable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceReadAloudAudioLeaseTest {
    private class FakeAudioFocusPlatform(
        var grantFocus: Boolean = true,
    ) : VoiceAudioFocusPlatform {
        var noisyCallback: (() -> Unit)? = null
        var focusLossCallback: (() -> Unit)? = null
        var noisyUnregisteredCount = 0
        var focusAbandonedCount = 0

        override fun registerBecomingNoisy(onBecomingNoisy: () -> Unit): Closeable {
            noisyCallback = onBecomingNoisy
            return Closeable {
                noisyUnregisteredCount++
                noisyCallback = null
            }
        }

        override fun requestTransientSpeechFocus(onFocusLoss: () -> Unit): Closeable? {
            if (!grantFocus) return null
            focusLossCallback = onFocusLoss
            return Closeable {
                focusAbandonedCount++
                focusLossCallback = null
            }
        }
    }

    @Test fun deniedFocusUnregistersBecomingNoisyReceiver() {
        val platform = FakeAudioFocusPlatform(grantFocus = false)
        var interrupted = 0
        val lease = VoiceReadAloudAudioLease(platform) { interrupted++ }

        assertFalse(lease.acquire())
        assertEquals(1, platform.noisyUnregisteredCount)
        assertEquals(0, platform.focusAbandonedCount)
        assertEquals(0, interrupted)
    }

    @Test fun becomingNoisyAndFocusLossInterruptAtMostOnceAndCloseIsIdempotent() {
        val platform = FakeAudioFocusPlatform(grantFocus = true)
        var interrupted = 0
        val lease = VoiceReadAloudAudioLease(platform) { interrupted++ }

        assertTrue(lease.acquire())
        platform.noisyCallback?.invoke()
        platform.focusLossCallback?.invoke()
        assertEquals(1, interrupted)

        lease.close()
        lease.close()
        assertEquals(1, platform.noisyUnregisteredCount)
        assertEquals(1, platform.focusAbandonedCount)
    }

    @Test fun callbacksAfterCloseDoNotInterrupt() {
        val platform = FakeAudioFocusPlatform(grantFocus = true)
        var interrupted = 0
        val lease = VoiceReadAloudAudioLease(platform) { interrupted++ }

        assertTrue(lease.acquire())
        val savedNoisy = platform.noisyCallback
        val savedFocus = platform.focusLossCallback
        lease.close()

        savedNoisy?.invoke()
        savedFocus?.invoke()
        assertEquals(0, interrupted)
    }
}
