package ai.antigem.ui.components

import ai.antigem.core.resources.R
import ai.antigem.data.remote.HubMediaResolver
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import android.net.Uri
import android.util.Base64
import ai.antigem.ui.designsystem.DsPresetChip
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/** One audio clip at a time: starting one pauses any previously playing audio clip and video. */
internal object ActiveAudio {
    private var current: WeakReference<ExoPlayer>? = null

    fun claim(player: ExoPlayer) {
        ActiveVideo.pauseCurrent()
        val prev = current?.get()
        if (prev != null && prev !== player) {
            runCatching { prev.pause() }
        }
        current = WeakReference(player)
    }

    fun drop(player: ExoPlayer) {
        if (current?.get() === player) current = null
    }

    fun owns(player: ExoPlayer) = current?.get() === player

    fun pauseCurrent() {
        current?.get()?.let { p -> runCatching { p.pause() } }
        current = null
    }
}

fun formatAudioDuration(seconds: Int): String {
    val mins = seconds / 60
    val secs = seconds % 60
    return String.format("%d:%02d", mins, secs)
}

fun formatAudioMs(ms: Int): String {
    return formatAudioDuration((ms / 1000).coerceAtLeast(0))
}

@Composable
fun ChatAudioPlayer(
    attachment: ChatAttachment,
    modifier: Modifier = Modifier
) {
    // Snapshot nullable properties from core-domain. Never use a matching Android path
    // as proof that the active remote workspace owns an attachment.
    val localUri = attachment.localUri.orEmpty()
    val resolvedSource = when {
        localUri.startsWith("content://", true) -> localUri
        !attachment.url.isNullOrBlank() -> attachment.url.orEmpty()
        attachment.path.isNotBlank() -> attachment.path
        else -> localUri
    }
    val inlineBase64 = attachment.base64?.takeIf { it.isNotBlank() }
    val defaultTitle = stringResource(R.string.chat_audio_player_voice_note)
    val displayTitle = attachment.name.ifBlank {
        resolvedSource.takeIf { it.isNotBlank() && !it.startsWith("data:", true) }?.let { HubMediaResolver.displayNameOf(it) }.orEmpty()
    }.ifBlank { defaultTitle }

    ChatAudioPlayerCore(
        identity = attachment.id,
        source = resolvedSource,
        inlineBase64 = inlineBase64,
        fallbackMimeType = attachment.mimeType.orEmpty(),
        displayTitle = displayTitle,
        initialDurationMs = (attachment.durationSeconds * 1000).coerceAtLeast(0),
        modifier = modifier
    )
}

@Composable
fun ChatAudioPlayer(
    source: String,
    title: String = "",
    modifier: Modifier = Modifier,
) {
    val defaultTitle = stringResource(R.string.chat_audio_player_voice_note)
    val displayTitle = title.ifBlank {
        if (source.startsWith("data:", true)) defaultTitle else HubMediaResolver.displayNameOf(source)
    }.ifBlank { defaultTitle }

    ChatAudioPlayerCore(
        identity = source,
        source = source,
        inlineBase64 = null,
        fallbackMimeType = "",
        displayTitle = displayTitle,
        initialDurationMs = 0,
        modifier = modifier
    )
}

@OptIn(UnstableApi::class)
@Composable
private fun ChatAudioPlayerCore(
    identity: String,
    source: String,
    inlineBase64: String?,
    fallbackMimeType: String,
    displayTitle: String,
    initialDurationMs: Int,
    modifier: Modifier = Modifier,
) {
    val ownerKey = remember(source) { AgclioMedia3.cacheKeyFor(source) }
    val playerKey = remember(identity, ownerKey, inlineBase64) { Any() }
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()

    var isPlaying by remember(playerKey) { mutableStateOf(false) }
    var isBuffering by remember(playerKey) { mutableStateOf(false) }
    var currentPositionMs by remember(playerKey) { mutableIntStateOf(0) }
    var durationMs by remember(playerKey) { mutableIntStateOf(initialDurationMs) }
    var isPrepared by remember(playerKey) { mutableStateOf(false) }
    var hasError by remember(playerKey) { mutableStateOf(false) }
    var triedFallback by remember(playerKey) { mutableStateOf(false) }
    var playbackSpeed by remember(playerKey) { mutableFloatStateOf(1f) }
    var downloadState by remember(playerKey) { mutableStateOf(MediaDownloadState.IDLE) }
    var savedDownload by remember(playerKey) { mutableStateOf<SavedArtifactDownload?>(null) }

    val isDisposed = remember(playerKey) { AtomicBoolean(false) }
    val fallbackFileRef = remember(playerKey) { arrayOfNulls<File>(1) }
    val holder = remember(playerKey) { lazy { AgclioMedia3.buildExoPlayer(context, isAudioOnly = true) } }
    val exoPlayer by holder
    fun currentOwner() = !isDisposed.get() && ownerKey == AgclioMedia3.cacheKeyFor(source)
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    val downloadSource = remember(source, inlineBase64, fallbackMimeType) {
        when {
            !inlineBase64.isNullOrBlank() -> {
                val mime = fallbackMimeType.ifBlank { "audio/mp4" }
                "data:$mime;base64,$inlineBase64"
            }
            else -> source
        }
    }

    val listener = remember(holder) {
        object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        isBuffering = true
                    }
                    Player.STATE_READY -> {
                        isBuffering = false
                        isPrepared = true
                        hasError = false
                        val d = exoPlayer.duration
                        if (d > 0L) {
                            durationMs = d.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        }
                    }
                    Player.STATE_ENDED -> {
                        isBuffering = false
                        isPlaying = false
                        runCatching {
                            exoPlayer.pause()
                            exoPlayer.seekTo(0L)
                        }
                        currentPositionMs = 0
                    }
                    Player.STATE_IDLE -> {
                        isBuffering = false
                    }
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) {
                    isBuffering = false
                    hasError = false
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                isBuffering = false
                isPlaying = false
                isPrepared = false
                if (triedFallback || source.isBlank() || AgclioMedia3.isHlsSource(source) ||
                    !currentOwner() || !ActiveAudio.owns(exoPlayer)
                ) {
                    hasError = true
                    return
                }
                triedFallback = true
                isBuffering = true
                coroutineScope.launch {
                    var pending: File? = null
                    try {
                        val fallback = withContext(Dispatchers.IO) {
                            val file = File.createTempFile("agclio-audio-fb-", ".tmp", context.cacheDir)
                            pending = file
                            check(currentOwner() && HubMediaResolver.copySourceTo(context, source, file))
                            check(file.length() > 0L)
                            file
                        }
                        if (!currentOwner() || !ActiveAudio.owns(exoPlayer)) return@launch
                        exoPlayer.stop()
                        fallbackFileRef[0]?.delete()
                        fallbackFileRef[0] = fallback
                        pending = null
                        exoPlayer.setMediaSource(AgclioMedia3.buildLocalFileMediaSource(context, fallback))
                        exoPlayer.playbackParameters = PlaybackParameters(playbackSpeed)
                        exoPlayer.prepare()
                        exoPlayer.playWhenReady = true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        hasError = true
                    } finally {
                        pending?.delete()
                        isBuffering = false
                    }
                }
            }
        }
    }

    DisposableEffect(lifecycle, holder) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && holder.isInitialized() && ActiveAudio.owns(exoPlayer)) {
                ActiveAudio.pauseCurrent()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    DisposableEffect(holder) {
        onDispose {
            isDisposed.set(true)
            if (holder.isInitialized()) {
                ActiveAudio.drop(exoPlayer)
                exoPlayer.removeListener(listener)
                exoPlayer.release()
            }
            fallbackFileRef[0]?.delete()
            fallbackFileRef[0] = null
        }
    }

    fun playOrPauseAudio() {
        if (isBuffering) return
        if (!currentOwner()) {
            if (holder.isInitialized()) exoPlayer.pause()
            hasError = true
            return
        }
        if (isPlaying) {
            ActiveAudio.drop(exoPlayer)
            runCatching { exoPlayer.pause() }
            return
        }

        if (isPrepared && !hasError) {
            ActiveAudio.claim(exoPlayer)
            runCatching {
                exoPlayer.playbackParameters = PlaybackParameters(playbackSpeed)
                exoPlayer.play()
            }.onFailure {
                hasError = true
            }
            return
        }

        if (hasError) {
            hasError = false
            triedFallback = false
            isPrepared = false
        }

        if (!holder.isInitialized() && runCatching { exoPlayer.addListener(listener) }.isFailure) {
            hasError = true
            return
        }
        ActiveAudio.claim(exoPlayer)
        isBuffering = true
        coroutineScope.launch {
            hasError = false
            try {
                val mediaSource = withContext(Dispatchers.IO) {
                    when {
                        !inlineBase64.isNullOrBlank() -> {
                            val bytes = Base64.decode(inlineBase64, Base64.DEFAULT)
                            if (bytes.isEmpty()) {
                                throw IllegalStateException("Empty base64 audio data")
                            }
                            AgclioMedia3.buildByteArrayMediaSource(bytes)
                        }
                        source.isNotBlank() -> {
                            AgclioMedia3.buildMediaSource(context, source)
                        }
                        else -> {
                            throw IllegalStateException("No audio source available for $displayTitle")
                        }
                    }
                }

                if (!currentOwner() || !ActiveAudio.owns(exoPlayer)) {
                    isBuffering = false
                    return@launch
                }
                exoPlayer.stop()
                exoPlayer.setMediaSource(mediaSource)
                exoPlayer.playbackParameters = PlaybackParameters(playbackSpeed)
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                isBuffering = false
                isPlaying = false
                hasError = true
            }
        }
    }

    fun canSeekAudio() = durationMs > 0 && isPrepared && !isDisposed.get() && holder.isInitialized() &&
        exoPlayer.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) &&
        exoPlayer.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM) && exoPlayer.isCurrentMediaItemSeekable

    fun cyclePlaybackSpeed() {
        val next = when {
            playbackSpeed < 1.25f -> 1.5f
            playbackSpeed < 1.75f -> 2f
            else -> 1f
        }
        playbackSpeed = next
        if (holder.isInitialized()) runCatching { exoPlayer.playbackParameters = PlaybackParameters(next) }
    }

    // Playback position ticker
    LaunchedEffect(isPlaying, holder) {
        while (isPlaying && isActive) {
            val pos = runCatching { exoPlayer.currentPosition }.getOrDefault(-1L)
            if (pos >= 0L) {
                currentPositionMs = pos.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
            val dur = runCatching { exoPlayer.duration }.getOrDefault(-1L)
            if (dur > 0L) {
                durationMs = dur.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
            delay(80)
        }
    }

    val speedLabel = when {
        playbackSpeed >= 1.9f -> "2x"
        playbackSpeed >= 1.4f -> "1.5x"
        else -> "1x"
    }
    val speedContentDescription = stringResource(R.string.video_player_ui_playback_speed, speedLabel)
    val seekLabel = stringResource(R.string.video_player_ui_seek_position)

    val cardShape = RoundedCornerShape(20.dp)
    val borderColor = scheme.outlineVariant.copy(alpha = if (isDark) 0.28f else 0.36f)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = cardShape,
        color = dsGroupedCardColor(),
        contentColor = scheme.onSurface,
        border = BorderStroke(0.5.dp, borderColor),
        shadowElevation = if (isDark) 0.dp else 1.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Play / Pause / Retry Circle Button
            val playbackLabel = stringResource(
                when {
                    isBuffering -> R.string.chat_audio_player_loading
                    hasError -> R.string.chat_screen_retry
                    isPlaying -> R.string.chat_audio_player_pause
                    else -> R.string.chat_audio_player_play
                }
            )
            Surface(
                onClick = { playOrPauseAudio() },
                enabled = !isBuffering,
                shape = CircleShape,
                color = if (hasError) MaterialTheme.colorScheme.error else AppColors.primary,
                modifier = Modifier.size(36.dp).semantics {
                    contentDescription = playbackLabel
                    role = Role.Button
                }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (isBuffering) {
                        DsActivityIndicator(
                            modifier = Modifier.size(18.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 2.dp
                        )
                    } else {
                        val reducedMotion = AgclioDesign.reducedMotion
                        AnimatedContent(
                            targetState = if (hasError) -1 else if (isPlaying) 1 else 0,
                            transitionSpec = { AppMotion.Transitions.selectionSwap(reducedMotion) },
                            label = "playPauseIcon"
                        ) { state ->
                            val icon = when (state) {
                                -1 -> DsRoundedIcons.Refresh
                                1 -> DsRoundedIcons.Pause
                                else -> DsRoundedIcons.Play
                            }
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = if (state == -1) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.width(10.dp))

            // Progress & Track Meta
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Mic,
                            contentDescription = null,
                            tint = AppColors.primary,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = displayTitle,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Text(
                        text = "${formatAudioMs(currentPositionMs)} / ${formatAudioMs(durationMs)}",
                        fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        fontWeight = FontWeight.Medium
                    )
                }

                Spacer(modifier = Modifier.height(2.dp))

                val progress = if (durationMs > 0) {
                    (currentPositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                } else {
                    0f
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(20.dp)
                        .clearAndSetSemantics {
                            contentDescription = seekLabel
                            progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
                            if (canSeekAudio()) {
                                setProgress { fraction ->
                                    if (!fraction.isFinite() || !canSeekAudio()) return@setProgress false
                                    val targetMs = (fraction.coerceIn(0f, 1f) * durationMs).toInt()
                                    if (targetMs == currentPositionMs) return@setProgress false
                                    runCatching { exoPlayer.seekTo(targetMs.toLong()) }
                                        .onSuccess { currentPositionMs = targetMs }.isSuccess
                                }
                            }
                        }
                        .pointerInput(durationMs) {
                            if (durationMs <= 0) return@pointerInput
                            detectTapGestures { offset ->
                                val fraction = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                val targetMs = (fraction * durationMs).toLong()
                                currentPositionMs = targetMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                if (holder.isInitialized()) {
                                    runCatching { exoPlayer.seekTo(targetMs) }
                                }
                            }
                        }
                        .pointerInput(durationMs) {
                            if (durationMs <= 0) return@pointerInput
                            detectHorizontalDragGestures { change, _ ->
                                change.consume()
                                val fraction = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                val targetMs = (fraction * durationMs).toLong()
                                currentPositionMs = targetMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                if (holder.isInitialized()) {
                                    runCatching { exoPlayer.seekTo(targetMs) }
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    DsProgress(
                        progress = progress,
                        modifier = Modifier.fillMaxWidth(),
                        color = AppColors.primary
                    )
                }
            }

            Spacer(modifier = Modifier.width(6.dp))

            DsPresetChip(
                label = speedLabel,
                selected = playbackSpeed != 1f,
                onClick = { cyclePlaybackSpeed() },
                modifier = Modifier.semantics { contentDescription = speedContentDescription }
            )

            if (downloadSource.isNotBlank() && !AgclioMedia3.isHlsSource(downloadSource)) {
                Spacer(modifier = Modifier.width(6.dp))
                MediaDownloadCircleButton(
                    state = downloadState,
                    enabled = true,
                    onClick = {
                        if (!currentOwner()) return@MediaDownloadCircleButton
                        when (downloadState) {
                            MediaDownloadState.DONE -> {
                                savedDownload?.let { ArtifactDownloadHelper.openSavedArtifact(context, it) }
                            }
                            MediaDownloadState.DOWNLOADING -> Unit
                            MediaDownloadState.IDLE -> {
                                downloadState = MediaDownloadState.DOWNLOADING
                                coroutineScope.launch {
                                    val saved = ImageDownloadHelper.saveAudioToDownloads(
                                        context = context,
                                        audioSource = downloadSource,
                                        title = displayTitle
                                    )
                                    if (saved != null) {
                                        savedDownload = saved
                                        downloadState = MediaDownloadState.DONE
                                        AppToastHelper.showToast(
                                            context.getString(R.string.artifact_download_saved, saved.displayName),
                                            ChatToastType.SUCCESS
                                        )
                                    } else {
                                        downloadState = MediaDownloadState.IDLE
                                        AppToastHelper.showToast(
                                            context.getString(R.string.artifact_download_failed, displayTitle),
                                            ChatToastType.ERROR
                                        )
                                    }
                                }
                            }
                        }
                    }
                )
            }
        }
    }
}

/**
 * Renders a local, remote, or data-URI audio file (mp3/wav/m4a/ogg/oga/opus/flac/aac) inline via [ChatAudioPlayer].
 */
@Composable
fun MarkdownAudioView(
    audio: MarkdownBlock.Audio,
    modifier: Modifier = Modifier
) {
    val sourceResult by rememberMarkdownMediaSource(audio.url)
    val source = sourceResult?.getOrNull()?.takeIf { it.isNotBlank() }
    when {
        source != null -> ChatAudioPlayer(source = source, title = audio.alt, modifier = modifier)
        sourceResult != null -> Text(
            stringResource(R.string.message_bubble_cannot_open, audio.alt.ifBlank { stringResource(R.string.chat_audio_player_voice_note) }),
            modifier = modifier, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        else -> DsActivityIndicator(modifier = modifier.size(24.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.primary)
    }
}
