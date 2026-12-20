package ai.antigem.ui.components

import ai.antigem.data.files.FileKinds
import ai.antigem.data.remote.HubMediaResolver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Surface
import androidx.annotation.OptIn
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.lang.ref.WeakReference
import kotlinx.coroutines.withContext

/** Which view shows the picture: the chat card or the full-screen player (full screen wins while it is open). */
enum class VideoSlot { INLINE, FULLSCREEN }

/** One video at a time: starting one pauses whichever was playing. */
internal object ActiveVideo {
    private var current: WeakReference<VideoPlayerController>? = null

    fun claim(c: VideoPlayerController) {
        ActiveAudio.pauseCurrent()
        val prev = current?.get()
        if (prev != null && prev !== c) prev.pause()
        current = WeakReference(c)
    }

    fun drop(c: VideoPlayerController) {
        if (current?.get() === c) current = null
    }

    fun pauseCurrent() {
        current?.get()?.pause()
    }
}

/**
 * Plays one video with Jetpack Media3 [ExoPlayer] via [AgclioMedia3]. Files on the phone play from disk; files only
 * the bridge sees are streamed via OkHttp with range seeking and backed by Media3's LRU disk cache, so a large video
 * starts immediately without being held in memory or copied first. Only if a stream cannot be played is the file
 * downloaded once, with progress. Shared by the chat card and the full-screen player: the full-screen view takes over
 * the picture without restarting playback.
 *
 * Owners call [retain] / [releaseRef]; the player is freed when the last owner lets go.
 */
@Stable
class VideoPlayerController(context: Context, val source: String) {

    enum class Phase { IDLE, PREPARING, READY, ERROR }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val name: String = HubMediaResolver.displayNameOf(source)

    /** An HLS stream (.m3u8) rather than a single file. */
    val isStream: Boolean = AgclioMedia3.isHlsSource(source)

    /** Where the thumbnail is read from (the original source, even after a fallback download). */
    internal val ownerKey = AgclioMedia3.cacheKeyFor(source)
    val previewStream: HubMediaResolver.MediaStream = HubMediaResolver.mediaStreamFor(source)
    private var stream = previewStream

    var phase by mutableStateOf(Phase.IDLE); private set
    var isPlaying by mutableStateOf(false); private set
    var isBuffering by mutableStateOf(false); private set
    /** False until the first picture is on screen (the thumbnail stays up until then). */
    var hasFrame by mutableStateOf(false); private set
    var completed by mutableStateOf(false); private set
    var durationMs by mutableIntStateOf(0); private set
    internal var currentItemSeekable by mutableStateOf(false); private set
    var positionMs by mutableIntStateOf(0); private set
    var bufferedFraction by mutableFloatStateOf(0f); private set
    var videoWidth by mutableIntStateOf(0); private set
    var videoHeight by mutableIntStateOf(0); private set
    var speed by mutableFloatStateOf(1f); private set
    var muted by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set

    /** A longer job for this video (fallback download, preparing a share) and its progress. */
    var task by mutableStateOf<String?>(null); private set
    var taskProgress by mutableStateOf<Float?>(null); private set

    val aspect: Float? get() = if (videoWidth > 0 && videoHeight > 0) videoWidth.toFloat() / videoHeight else null

    private var player: ExoPlayer? = null
    private var fallbackFile: File? = null
    private var inlineSurface: Surface? = null
    private var fullSurface: Surface? = null
    private var playWhenReady = false
    private var seekTarget: Int? = null
    private var triedDownload = false
    private var pollJob: Job? = null
    private var taskJob: Job? = null
    private var refs = 0
    private var released = false

    fun retain() {
        refs++
    }

    fun releaseRef() {
        refs--
        if (refs <= 0) release()
    }

    // ---------------- playback ----------------

    fun play() {
        if (released) return
        if (!mediaConnectionCurrent(previewStream)) {
            pause()
            phase = Phase.ERROR
            error = "媒体所属连接已切换，请重新打开文件。"
            return
        }
        ActiveVideo.claim(this)
        error = null
        val p = player
        when {
            phase == Phase.PREPARING && taskJob?.isActive == true -> playWhenReady = true
            p == null || phase == Phase.ERROR -> {
                playWhenReady = true
                open()
            }
            phase == Phase.READY -> start(p)
            else -> {
                playWhenReady = true
                p.playWhenReady = true
            }
        }
    }

    fun pause() {
        playWhenReady = false
        val p = player ?: return
        try {
            p.pause()
        } catch (_: Exception) {
        }
        isPlaying = false
        syncPosition()
    }

    fun toggle() = if (isPlaying || (playWhenReady && phase == Phase.PREPARING)) pause() else play()

    fun retry() {
        taskJob?.cancel()
        triedDownload = false
        fallbackFile = null
        stream = previewStream
        player?.let { releasePlayer() }
        phase = Phase.IDLE
        play()
    }

    private fun start(p: ExoPlayer) {
        try {
            if (completed || p.playbackState == Player.STATE_ENDED) {
                p.seekTo(0L)
                positionMs = 0
                completed = false
            }
            if (speed != 1f) {
                p.setPlaybackParameters(PlaybackParameters(speed))
            }
            p.playWhenReady = true
            p.play()
            playWhenReady = true
            startPolling()
        } catch (_: Exception) {
        }
    }

    internal fun canSeekCurrentItem(): Boolean {
        val current = player ?: return false
        return current.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM) &&
            current.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) &&
            current.isCurrentMediaItemSeekable
    }

    /** Seeks to the target position in milliseconds. */
    fun seekTo(ms: Int) {
        val d = durationMs
        if (d <= 0) return
        val t = ms.coerceIn(0, d)
        positionMs = t
        if (t < d) completed = false
        val p = player ?: return
        if (phase != Phase.READY) {
            seekTarget = t
            return
        }
        seekTarget = null
        try {
            p.seekTo(t.toLong())
        } catch (_: Exception) {
        }
    }

    fun seekBy(deltaMs: Int) = seekTo((seekTarget ?: positionMs) + deltaMs)

    fun setPlaybackSpeed(value: Float) {
        speed = value
        val p = player ?: return
        try {
            p.setPlaybackParameters(PlaybackParameters(value))
        } catch (_: Exception) {
        }
    }

    fun toggleMute() {
        muted = !muted
        val v = if (muted) 0f else 1f
        try {
            player?.volume = v
        } catch (_: Exception) {
        }
    }

    private fun syncPosition() {
        val p = player ?: return
        if (seekTarget == null && phase == Phase.READY) {
            val pos = runCatching { p.currentPosition }.getOrDefault(positionMs.toLong())
            if (pos >= 0L) {
                positionMs = pos.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
            val dur = runCatching { p.duration }.getOrDefault(C.TIME_UNSET)
            if (dur != C.TIME_UNSET && dur > 0L) {
                durationMs = dur.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
            bufferedFraction = runCatching { (p.bufferedPercentage / 100f).coerceIn(0f, 1f) }
                .getOrDefault(bufferedFraction)
        }
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive && isPlaying) {
                syncPosition()
                delay(200)
            }
        }
    }

    // ---------------- surfaces ----------------

    fun attachSurface(slot: VideoSlot, surface: Surface?) {
        if (slot == VideoSlot.FULLSCREEN) fullSurface = surface else inlineSurface = surface
        val target = fullSurface ?: inlineSurface
        val p = player ?: return
        try {
            p.setVideoSurface(target)
        } catch (_: Exception) {
        }
        if (target == null) {
            // the card scrolled away and nothing else shows the picture
            if (isPlaying) pause()
        }
    }

    // ---------------- player lifecycle ----------------

    @OptIn(UnstableApi::class)
    private fun open() {
        if (released) return
        releasePlayer()
        phase = Phase.PREPARING
        hasFrame = false
        isBuffering = false
        val localFallback = fallbackFile
        bufferedFraction = if (localFallback == null &&
            (stream.viaBridge || stream.uri.scheme.equals("http", ignoreCase = true) || stream.uri.scheme.equals("https", ignoreCase = true))
        ) {
            0f
        } else {
            1f
        }

        if (!mediaConnectionCurrent(previewStream)) {
            phase = Phase.ERROR
            error = "媒体所属连接已切换，请重新打开文件。"
            return
        }

        try {
            val exo = AgclioMedia3.buildExoPlayer(appContext, isAudioOnly = false)
            player = exo
            val mediaSource = if (localFallback != null) {
                AgclioMedia3.buildLocalFileMediaSource(appContext, localFallback)
            } else {
                AgclioMedia3.buildMediaSource(appContext, source)
            }
            exo.addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    if (player === this@VideoPlayerController.player &&
                        events.containsAny(
                            Player.EVENT_TIMELINE_CHANGED,
                            Player.EVENT_MEDIA_ITEM_TRANSITION,
                            Player.EVENT_AVAILABLE_COMMANDS_CHANGED,
                            Player.EVENT_PLAYBACK_STATE_CHANGED
                        )
                    ) {
                        currentItemSeekable = canSeekCurrentItem()
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (player !== exo) return
                    when (playbackState) {
                        Player.STATE_BUFFERING -> {
                            isBuffering = true
                        }
                        Player.STATE_READY -> {
                            isBuffering = false
                            val dur = exo.duration
                            if (dur != C.TIME_UNSET && dur > 0L) {
                                durationMs = dur.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            }
                            val size = exo.videoSize
                            if (size.width > 0 && size.height > 0) {
                                videoWidth = size.width
                                videoHeight = size.height
                            }
                            bufferedFraction = (exo.bufferedPercentage / 100f).coerceIn(0f, 1f)
                            phase = Phase.READY
                            val pendingSeek = seekTarget
                            if (pendingSeek != null) {
                                seekTarget = null
                                exo.seekTo(pendingSeek.toLong())
                            }
                        }
                        Player.STATE_ENDED -> {
                            isPlaying = false
                            isBuffering = false
                            playWhenReady = false
                            completed = true
                            if (durationMs > 0) positionMs = durationMs
                            pollJob?.cancel()
                        }
                        Player.STATE_IDLE -> {
                            isBuffering = false
                        }
                    }
                }

                override fun onIsPlayingChanged(playing: Boolean) {
                    if (player !== exo) return
                    isPlaying = playing
                    if (playing) {
                        completed = false
                        startPolling()
                    } else {
                        syncPosition()
                    }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (player !== exo) return
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        videoWidth = videoSize.width
                        videoHeight = videoSize.height
                    }
                }

                override fun onRenderedFirstFrame() {
                    if (player !== exo) return
                    isBuffering = false
                    hasFrame = true
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (player !== exo) return
                    // releasing inside the callback is unsafe: dispatch right after
                    scope.launch(Dispatchers.Main) { if (player === exo) this@VideoPlayerController.onPlayerError() }
                }
            })

            (fullSurface ?: inlineSurface)?.let { exo.setVideoSurface(it) }
            exo.volume = if (muted) 0f else 1f
            if (speed != 1f) {
                exo.setPlaybackParameters(PlaybackParameters(speed))
            }
            exo.setMediaSource(mediaSource)
            val resumePos = seekTarget ?: positionMs.takeIf { it > 0 }
            if (resumePos != null && resumePos > 0) {
                seekTarget = null
                exo.seekTo(resumePos.toLong())
            }
            exo.playWhenReady = playWhenReady
            exo.prepare()
        } catch (_: Exception) {
            onPlayerError()
        }
    }

    private fun onPlayerError() {
        pollJob?.cancel()
        isPlaying = false
        isBuffering = false
        releasePlayer()
        // a stream the player cannot handle (older bridge, non-HTTP AGY Hub video, or flush race): fetch once instead
        val canFallbackDownload = !triedDownload && !isStream && fallbackFile == null &&
            (stream.viaBridge ||
                stream.uri.scheme.equals("http", ignoreCase = true) ||
                stream.uri.scheme.equals("https", ignoreCase = true) ||
                !source.trim().startsWith("content://", ignoreCase = true))
        if (canFallbackDownload) {
            triedDownload = true
            downloadThenPlay()
            return
        }
        phase = Phase.ERROR
        error = "此视频无法在此播放"
    }

    private fun downloadThenPlay() {
        val primary = stream.uri.toString()
        if (!mediaConnectionCurrent(previewStream)) {
            phase = Phase.ERROR
            error = "媒体所属连接已切换，请重新打开文件。"
            return
        }
        val legacy = listOfNotNull(HubMediaResolver.bridgeUrlFor(source))
        phase = Phase.PREPARING
        runTask("正在加载视频…") { progress ->
            val downloaded = if (stream.viaBridge) {
                HubMediaResolver.downloadBridgeMedia(appContext, primary, legacy, progress)
            } else {
                null
            }
            val file = downloaded ?: withContext(Dispatchers.IO) {
                if (!mediaConnectionCurrent(previewStream)) return@withContext null
                val dir = File(appContext.cacheDir, "bridge-media").apply { mkdirs() }
                val ext = name.substringAfterLast('.', "").takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) } ?: "mp4"
                val target = try { File.createTempFile("fallback-", ".$ext", dir) } catch (_: Exception) { return@withContext null }
                var saved = false
                try {
                    saved = HubMediaResolver.copySourceTo(appContext, source, target) &&
                        target.length() > 0L && mediaConnectionCurrent(previewStream)
                    target.takeIf { saved }
                } finally {
                    if (!saved) target.delete()
                }
            }
            if (file == null || !mediaConnectionCurrent(previewStream)) {
                phase = Phase.ERROR
                error = "无法从文件服务读取此视频"
            } else {
                fallbackFile = file
                stream = HubMediaResolver.MediaStream(Uri.fromFile(file), emptyMap(), false)
                open()
            }
        }
    }

    private fun releasePlayer() {
        val p = player ?: return
        player = null
        currentItemSeekable = false
        pollJob?.cancel()
        try {
            p.setVideoSurface(null)
        } catch (_: Exception) {
        }
        try {
            p.release()
        } catch (_: Exception) {
        }
        isPlaying = false
        isBuffering = false
    }

    private fun release() {
        if (released) return
        released = true
        ActiveVideo.drop(this)
        taskJob?.cancel()
        releasePlayer()
        scope.cancel()
        phase = Phase.IDLE
    }

    // ---------------- tasks: share / open elsewhere ----------------

    private fun runTask(label: String, block: suspend (onProgress: (Float?) -> Unit) -> Unit) {
        if (taskJob?.isActive == true) return
        task = label
        taskProgress = null
        taskJob = scope.launch {
            try {
                // progress comes from the download thread; ignore any that lands after the task ended
                block { p -> scope.launch { if (task != null) taskProgress = p } }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                if (phase == Phase.PREPARING) phase = Phase.ERROR
                error = "无法从文件服务读取此视频"
            } finally {
                task = null
                taskProgress = null
            }
        }
    }

    fun cancelTask() {
        taskJob?.cancel()
        if (phase == Phase.PREPARING && player == null) phase = Phase.IDLE
    }

    /** A `content://` uri other apps can read: files on the phone go through FileProvider, bridge videos are fetched once. */
    private fun mediaConnectionCurrent(s: HubMediaResolver.MediaStream): Boolean =
        ownerKey == AgclioMedia3.cacheKeyFor(source) &&
            (s.connectionScope == null || s.connectionScope == ai.antigem.data.local.RustPublicServices.editorConnectionScope())

    private suspend fun shareableUri(onProgress: (Float?) -> Unit): Uri? {
        if (!mediaConnectionCurrent(previewStream)) return null
        fallbackFile?.takeIf { it.isFile && it.length() > 0L }?.let { local ->
            return runCatching { FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", local) }.getOrNull()
        }
        val s = previewStream
        if (!mediaConnectionCurrent(s)) return null
        return when {
            s.viaBridge -> HubMediaResolver.downloadBridgeMedia(appContext, s.uri.toString(), listOfNotNull(HubMediaResolver.bridgeUrlFor(source)), onProgress)
                ?.let { runCatching { FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", it) }.getOrNull() }
            s.uri.scheme == "file" -> s.uri.path?.let { p ->
                runCatching { FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", File(p)) }.getOrNull()
            }
            else -> s.uri
        }
    }

    /** Opens the video in another app (the user's own player). */
    fun openElsewhere() {
        pause()
        runTask("Preparing…") { progress ->
            val uri = shareableUri(progress)
            if (uri == null || !mediaConnectionCurrent(previewStream)) {
                AppToastHelper.showToast("无法准备 $name", ChatToastType.ERROR)
            } else {
                val mime = FileKinds.mimeOf(name).let { if (it == "*/*") "video/*" else it }
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    clipData = ClipData.newRawUri(name, uri)
                }
                runCatching {
                    appContext.startActivity(
                        Intent.createChooser(intent, name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure {
                    AppToastHelper.showToast("无法打开 $name", ChatToastType.ERROR)
                }
            }
        }
    }

    fun share() {
        runTask("正在准备分享…") { progress ->
            val uri = shareableUri(progress)
            when {
                uri == null -> AppToastHelper.showToast("无法准备 $name", ChatToastType.ERROR)
                uri.scheme == "http" || uri.scheme == "https" -> {
                    // a web video: share its link
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, uri.toString())
                    }
                    runCatching {
                        appContext.startActivity(Intent.createChooser(send, "分享视频链接").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
                else -> {
                    val mime = FileKinds.mimeOf(name).let { if (it == "*/*") "video/*" else it }
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        clipData = ClipData.newRawUri(name, uri)
                    }
                    runCatching {
                        appContext.startActivity(
                            Intent.createChooser(send, name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }.onFailure {
                        AppToastHelper.showToast("无法分享 $name", ChatToastType.ERROR)
                    }
                }
            }
        }
    }
}
