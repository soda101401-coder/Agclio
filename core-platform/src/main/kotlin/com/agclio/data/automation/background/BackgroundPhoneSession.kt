package com.agclio.data.automation.background

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * User-owned, app-private secondary display. Its Surface belongs to this APP and only
 * its own Presentation renders into it. It deliberately exposes no cross-app launch,
 * input, screen capture permission, external display, or Agent phone-control route.
 */
object BackgroundPhoneSession {
    data class Scope(val displayId: Int, val generation: Long, val width: Int, val height: Int, val owner: String)
    data class Frame(val scope: Scope, val bitmap: Bitmap, val sequence: Long)

    sealed interface State {
        data object Idle : State
        data object Starting : State
        data class Ready(val scope: Scope) : State
        data class Failed(val message: String) : State
    }

    private val mutableState = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = mutableState.asStateFlow()
    private val mutablePreview = MutableStateFlow<Frame?>(null)
    val preview: StateFlow<Frame?> = mutablePreview.asStateFlow()

    private val publication = Any()
    private var generation = 0L
    @Volatile private var active: Run? = null

    fun current(): Scope? = (state.value as? State.Ready)?.scope?.takeIf { scope ->
        val run = active
        run != null && run.scope == scope && run.display.display.isValid && !run.frames.isClosed()
    }

    suspend fun start(context: Context): Result<Scope> = withContext(Dispatchers.Main.immediate) {
        current()?.let { return@withContext Result.success(it) }
        active?.takeIf { !it.display.display.isValid }?.let { stale ->
            close(stale, State.Idle, IllegalStateException("Android removed the private display."))
        }
        val run = active ?: try {
            create(context.applicationContext)
        } catch (failure: Exception) {
            val message = errorMessage(failure)
            mutableState.value = State.Failed(message)
            return@withContext Result.failure(failure)
        }
        try {
            val scope = withTimeout(FIRST_FRAME_TIMEOUT_MS) { run.firstFrame.await() }
            if (current() == scope) Result.success(scope)
            else Result.failure(IllegalStateException("The private display is no longer running."))
        } catch (timeout: TimeoutCancellationException) {
            val failure = IllegalStateException("The private display did not render its first frame.")
            close(run, State.Failed(errorMessage(failure)), failure)
            Result.failure(failure)
        } catch (cancelled: CancellationException) {
            if (!run.firstFrame.isCompleted) close(run, State.Idle, cancelled)
            throw cancelled
        } catch (failure: Exception) {
            close(run, State.Failed(errorMessage(failure)), failure)
            Result.failure(failure)
        }
    }

    suspend fun stop() = withContext(Dispatchers.Main.immediate) {
        val run = active
        if (run != null) close(run, State.Idle, CancellationException("Private display stopped"))
        else synchronized(publication) {
            mutablePreview.value = null
            mutableState.value = State.Idle
        }
    }

    private class Run(
        val scope: Scope,
        val display: VirtualDisplay,
        val reader: ImageReader,
        val presentation: BackgroundPhonePresentation,
        val worker: HandlerThread,
    ) {
        val firstFrame = CompletableDeferred<Scope>()
        val frames = BackgroundDisplayFrames()
        val frameReader = BackgroundPhoneFrameReader()
    }

    // Creation and window operations are confined to the app's main thread.
    private fun create(context: Context): Run {
        val displayManager = requireNotNull(context.getSystemService(DisplayManager::class.java)) {
            "Android display service unavailable."
        }
        val id = ++generation
        mutableState.value = State.Starting
        val worker = HandlerThread("Agclio-private-display").apply { start() }
        var reader: ImageReader? = null
        var display: VirtualDisplay? = null
        var presentation: BackgroundPhonePresentation? = null
        try {
            val capture = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 2)
            reader = capture
            val virtual = requireNotNull(displayManager.createVirtualDisplay(
                "Agclio-private-$id", WIDTH, HEIGHT, DENSITY_DPI, capture.surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                object : VirtualDisplay.Callback() {
                    override fun onStopped() {
                        active?.takeIf { it.scope.generation == id }?.let { run ->
                            val failure = IllegalStateException("Android released the private display.")
                            close(run, State.Failed(errorMessage(failure)), failure)
                        }
                    }
                },
                Handler(Looper.getMainLooper()),
            )) { "Android refused to create a private display." }
            display = virtual
            val systemDisplay = virtual.display
            check(systemDisplay.displayId != Display.DEFAULT_DISPLAY && systemDisplay.isValid &&
                systemDisplay.flags and Display.FLAG_PRIVATE != 0) {
                "Android did not return a valid private secondary display."
            }
            val scope = Scope(systemDisplay.displayId, id, WIDTH, HEIGHT, context.packageName)
            val content = BackgroundPhonePresentation(context, systemDisplay, scope.displayId)
            presentation = content
            val run = Run(scope, virtual, capture, content, worker)
            synchronized(publication) { active = run }
            content.setOnDismissListener {
                if (active === run) {
                    val failure = IllegalStateException("The private display window closed.")
                    close(run, State.Failed(errorMessage(failure)), failure)
                }
            }
            capture.setOnImageAvailableListener({ readFrame(run, it) }, Handler(worker.looper))
            content.show()
            return run
        } catch (failure: Exception) {
            val run = active?.takeIf { it.scope.generation == id }
            if (run != null) close(run, State.Failed(errorMessage(failure)), failure)
            else {
                runCatching { presentation?.dismiss() }
                runCatching { reader?.setOnImageAvailableListener(null, null) }
                runCatching { display?.release() }
                runCatching { reader?.close() }
                worker.quitSafely()
            }
            throw failure
        }
    }

    private fun readFrame(run: Run, reader: ImageReader) {
        try {
            reader.acquireLatestImage()?.use { image ->
                val now = SystemClock.elapsedRealtime()
                if (!run.frames.wantsFrame(now)) return
                val bitmap = run.frameReader.copy(image, run.scope.width, run.scope.height) ?: return
                if (!run.firstFrame.isCompleted && !BackgroundPhoneFrameReader.hasPresentationContent(bitmap)) {
                    bitmap.recycle()
                    return
                }
                synchronized(publication) {
                    if (active !== run || run.frames.isClosed()) {
                        bitmap.recycle()
                        return
                    }
                    val sequence = run.frames.publish(now)
                    if (sequence == null) {
                        bitmap.recycle()
                        return
                    }
                    // Once published, Bitmap is immutable and may be drawn asynchronously by Compose.
                    // Do not recycle it; let consumers release references normally.
                    mutablePreview.value = Frame(run.scope, bitmap, sequence)
                    if (!run.firstFrame.isCompleted) {
                        mutableState.value = State.Ready(run.scope)
                        run.firstFrame.complete(run.scope)
                    }
                }
            }
        } catch (failure: Exception) {
            if (!run.frames.isClosed()) Handler(Looper.getMainLooper()).post {
                if (active === run) close(run, State.Failed(errorMessage(failure)), failure)
            }
        }
    }

    private fun close(run: Run, next: State, reason: Throwable) {
        synchronized(publication) {
            if (!run.frames.close()) return
            if (active === run) {
                active = null
                mutablePreview.value = null
                mutableState.value = next
            }
            run.firstFrame.completeExceptionally(reason)
        }
        // Detach callbacks before releasing their backing resources, including an onStop race.
        runCatching { run.presentation.setOnDismissListener(null) }
        runCatching { run.presentation.dismiss() }
        runCatching { run.reader.setOnImageAvailableListener(null, null) }
        runCatching { run.display.release() }
        run.frameReader.closeOnWorker(run.reader, run.worker)
    }

    private fun errorMessage(failure: Throwable): String =
        failure.message?.takeIf { it.isNotBlank() }?.take(180) ?: failure.javaClass.simpleName

    private const val WIDTH = 480
    private const val HEIGHT = 800
    private const val DENSITY_DPI = 160
    private const val FIRST_FRAME_TIMEOUT_MS = 5_000L
}
