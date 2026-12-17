package ai.antigem.theme

import androidx.compose.ui.graphics.ImageBitmap
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ThemeFrameCaptureTest {
    @Test fun stalledCaptureExpiresBeforeItCanReplayAStaleFrame() = runBlocking {
        assertNull(withTimeout(2_000L) {
            captureThemeFrame { awaitCancellation() }
        })
    }

    @Test fun replacingAnInFlightThemeDoesNotLetTheCancelledFramePublish() = runBlocking {
        var olderPublished = false
        val older = launch(start = CoroutineStart.UNDISPATCHED) {
            captureThemeFrame { awaitCancellation() }
            olderPublished = true
        }
        older.cancelAndJoin()
        assertFalse(olderPublished)

        val nextFrame = Proxy.newProxyInstance(ImageBitmap::class.java.classLoader, arrayOf(ImageBitmap::class.java)) { _, _, _ -> null } as ImageBitmap
        assertSame(nextFrame, captureThemeFrame { nextFrame })
    }
}
