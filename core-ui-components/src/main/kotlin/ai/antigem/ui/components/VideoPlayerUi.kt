package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsActivityIndicator

import ai.antigem.theme.AgclioDesign

import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.theme.dsCollapseRebound

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsNestedPopupContent
import ai.antigem.ui.designsystem.DsPopupBackHeader
import androidx.compose.ui.res.stringResource
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.graphics.drawable.ColorDrawable
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsProgressRing

private val PLAYBACK_SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
private const val SKIP_MS = 10_000

private enum class VideoMenuPage {
    MAIN,
    SPEED,
}

// ---------------- full screen ----------------

/** The full-screen player, drawn once by [FullscreenVideoHost] above everything else. */
object FullscreenVideo {
    internal class Entry(val controller: VideoPlayerController, val title: String)

    internal var current by mutableStateOf<Entry?>(null)
        private set

    /** Continues a chat card's video full screen, without restarting it. */
    fun open(controller: VideoPlayerController, title: String) {
        close()
        controller.retain()
        current = Entry(controller, title)
    }

    /** Plays a file or link full screen in the built-in player ("Play in Agclio"). */
    fun play(context: Context, source: String, title: String? = null) {
        val c = VideoPlayerController(context, source)
        open(c, title?.takeIf { it.isNotBlank() } ?: c.name)
        c.play()
    }

    fun close() {
        val e = current ?: return
        current = null
        e.controller.releaseRef()
    }
}

/** Put once at the root of the app: shows the full-screen player and pauses video when the app goes to the background. */
@Composable
fun FullscreenVideoHost() {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) ActiveVideo.pauseCurrent() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    FullscreenVideo.current?.let { entry ->
        FullscreenVideoDialog(entry.controller, entry.title, onClose = { FullscreenVideo.close() })
    }
}

private fun VideoPlayerController.thumbnailCacheKey(): String =
    ownerKey

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

@Composable
private fun FullscreenVideoDialog(c: VideoPlayerController, title: String, onClose: () -> Unit) {
    val activity = LocalContext.current.findActivity()
    val originalOrientation = remember { activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    // null: follow the video's shape; true / false: the user turned the phone with the rotate button
    var forceLandscape by remember { mutableStateOf<Boolean?>(null) }
    val videoLandscape = if (c.videoWidth > 0 && c.videoHeight > 0) c.videoWidth > c.videoHeight else null
    LaunchedEffect(forceLandscape, videoLandscape) {
        val landscape = forceLandscape ?: videoLandscape ?: return@LaunchedEffect
        activity?.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else if (forceLandscape == false) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        else originalOrientation
    }
    DisposableEffect(Unit) {
        onDispose { activity?.requestedOrientation = originalOrientation }
    }
    val isLandscapeNow = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    DsFullScreenDialog(
        onDismissRequest = onClose,
        systemBarSurfaceColor = Color.Black
    ) {
        val view = LocalView.current
        val window = (view.parent as? DialogWindowProvider)?.window
        DisposableEffect(window) {
            window?.let { w ->
                w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                w.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
                w.setDimAmount(0f)
                w.attributes = w.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
                WindowCompat.setDecorFitsSystemWindows(w, false)
                WindowCompat.getInsetsController(w, w.decorView).apply {
                    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    hide(WindowInsetsCompat.Type.systemBars())
                }
            }
            onDispose {
                window?.let { w ->
                    WindowCompat.getInsetsController(w, w.decorView).show(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
        val previewKey = c.thumbnailCacheKey()
        BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            val ratio = (c.aspect ?: VideoThumbnailCache.peek(previewKey)?.aspect ?: (16f / 9f)).coerceIn(0.4f, 3f)
            // fit the whole picture on screen
            val boxRatio = maxWidth.value / maxHeight.value.coerceAtLeast(1f)
            val (w, h) = if (boxRatio > ratio) (maxHeight * ratio) to maxHeight else maxWidth to (maxWidth / ratio)
            Box(Modifier.size(w, h)) {
                VideoSurface(c, VideoSlot.FULLSCREEN, Modifier.fillMaxSize())
                if (!c.hasFrame) PreviewImage(VideoThumbnailCache.peek(previewKey)?.bitmap, Modifier.fillMaxSize())
            }
            VideoOverlay(
                c = c,
                title = title,
                fullscreen = true,
                previewDurationMs = null,
                onToggleFullscreen = onClose,
                onRotate = { forceLandscape = !isLandscapeNow },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

// ---------------- chat card ----------------

/** A video in a chat message: thumbnail with its length, then an in-place player with full-screen, seek and share. */
@Composable
fun ChatVideoPlayer(source: String, caption: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    val c = remember(source) { VideoPlayerController(context, source) }
    DisposableEffect(c) {
        c.retain()
        onDispose { c.releaseRef() }
    }
    val previewKey = c.thumbnailCacheKey()
    val preview by produceState(VideoThumbnailCache.peek(previewKey), previewKey) {
        value = VideoThumbnailCache.load(context.applicationContext, previewKey, c.previewStream)
    }
    val ratio = (c.aspect ?: preview?.aspect ?: (16f / 9f)).coerceIn(0.4f, 3f)
    val title = caption.ifBlank { c.name }
    val inFullscreen = FullscreenVideo.current?.controller === c
    val durationMs = if (c.durationMs > 0) c.durationMs else (preview?.durationMs ?: 0)
    var downloadState by remember(source) { mutableStateOf(MediaDownloadState.IDLE) }
    var savedDownload by remember(source) { mutableStateOf<SavedArtifactDownload?>(null) }

    val cardShape = RoundedCornerShape(20.dp)
    val borderColor = scheme.outlineVariant.copy(alpha = if (isDark) 0.28f else 0.36f)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        shape = cardShape,
        color = dsGroupedCardColor(),
        contentColor = scheme.onSurface,
        border = BorderStroke(0.5.dp, borderColor),
        shadowElevation = if (isDark) 0.dp else 1.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .aspectRatio(ratio)
                    .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                    .background(Color.Black)
            ) {
                // stays in place while full screen is open: the player switches views without a gap (no pause)
                if (c.phase != VideoPlayerController.Phase.IDLE) VideoSurface(c, VideoSlot.INLINE, Modifier.fillMaxSize())
                if (!c.hasFrame || inFullscreen || c.phase == VideoPlayerController.Phase.IDLE) PreviewImage(preview?.bitmap, Modifier.fillMaxSize())
                if (inFullscreen) {
                    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(DsRoundedIcons.Fullscreen, null, tint = Color.White, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.video_player_ui_playing_full_screen), color = Color.White, fontSize = 13.sp)
                        }
                    }
                } else {
                    VideoOverlay(
                        c = c,
                        title = title,
                        fullscreen = false,
                        previewDurationMs = preview?.durationMs,
                        onToggleFullscreen = { FullscreenVideo.open(c, title) },
                        onRotate = null,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            DsHairlineDivider()

            val videoLabel = stringResource(R.string.agclio_media_video_label)
            val subtitleText = if (downloadState == MediaDownloadState.DONE) {
                stringResource(R.string.agclio_delivery_saved_open)
            } else {
                videoLabel + if (durationMs > 0) " · ${formatTime(durationMs)}" else ""
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (downloadState == MediaDownloadState.DONE && savedDownload != null) {
                            Modifier.clickable {
                                savedDownload?.let { ArtifactDownloadHelper.openSavedArtifact(context, it) }
                            }
                        } else {
                            Modifier
                        }
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = title,
                        fontSize = 13.5.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitleText,
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
                        color = if (downloadState == MediaDownloadState.DONE) AppColors.success else scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (!c.isStream) {
                    MediaDownloadCircleButton(
                        state = downloadState,
                        enabled = true,
                        onClick = {
                            when (downloadState) {
                                MediaDownloadState.DONE -> {
                                    savedDownload?.let { ArtifactDownloadHelper.openSavedArtifact(context, it) }
                                }
                                MediaDownloadState.DOWNLOADING -> Unit
                                MediaDownloadState.IDLE -> {
                                    downloadState = MediaDownloadState.DOWNLOADING
                                    scope.launch {
                                        val saved = ImageDownloadHelper.saveVideoToDownloads(
                                            context = context,
                                            videoSource = c.source,
                                            title = title,
                                            ownerKey = c.ownerKey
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
                                                context.getString(R.string.artifact_download_failed, title),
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
}

@Composable
private fun PreviewImage(bitmap: android.graphics.Bitmap?, modifier: Modifier) {
    if (bitmap == null) return
    Image(bitmap = bitmap.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = modifier)
}

@Composable
private fun VideoSurface(c: VideoPlayerController, slot: VideoSlot, modifier: Modifier) {
    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var surface: Surface? = null

                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                        surface = Surface(texture).also { c.attachSurface(slot, it) }
                    }

                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}

                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        c.attachSurface(slot, null)
                        surface?.release()
                        surface = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
                }
            }
        },
        update = { it.keepScreenOn = c.isPlaying },
        modifier = modifier
    )
}

// ---------------- controls ----------------

@Composable
private fun VideoOverlay(
    c: VideoPlayerController,
    title: String,
    fullscreen: Boolean,
    previewDurationMs: Int?,
    onToggleFullscreen: () -> Unit,
    onRotate: (() -> Unit)?,
    modifier: Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val idle = c.phase == VideoPlayerController.Phase.IDLE && c.task == null
    val ready = c.phase == VideoPlayerController.Phase.READY
    var controlsVisible by remember { mutableStateOf(true) }
    var interaction by remember { mutableIntStateOf(0) }
    var scrubFraction by remember { mutableStateOf<Float?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var menuPage by remember { mutableStateOf(VideoMenuPage.MAIN) }
    // double-tap skip: which side, and how far so far (taps in a row add up)
    var skipForward by remember { mutableStateOf(true) }
    var skipSeconds by remember { mutableIntStateOf(0) }
    var skipTick by remember { mutableIntStateOf(0) }

    fun poke() {
        controlsVisible = true
        interaction++
    }

    LaunchedEffect(controlsVisible, c.isPlaying, interaction, scrubFraction, menuOpen) {
        if (controlsVisible && c.isPlaying && scrubFraction == null && !menuOpen) {
            delay(3000)
            controlsVisible = false
        }
    }
    LaunchedEffect(skipTick) {
        if (skipTick > 0) {
            delay(750)
            skipSeconds = 0
        }
    }
    // controls come back when playback stops
    LaunchedEffect(c.isPlaying) { if (!c.isPlaying) controlsVisible = true }

    val big: Dp = if (fullscreen) 64.dp else 52.dp
    val pad: Dp = if (fullscreen) 16.dp else 8.dp

    val reopenControlsSemantics = if (ready && !controlsVisible) {
        val showControls = stringResource(R.string.video_player_ui_show_controls)
        Modifier.semantics {
            contentDescription = showControls
            role = Role.Button
            onClick(label = showControls) {
                if (c.phase == VideoPlayerController.Phase.READY && !controlsVisible) {
                    poke()
                    true
                } else false
            }
        }
    } else Modifier

    Box(
        modifier
            .then(reopenControlsSemantics)
            .pointerInput(c) {
                detectTapGestures(
                    onTap = {
                        when (c.phase) {
                            VideoPlayerController.Phase.IDLE -> c.play()
                            VideoPlayerController.Phase.READY -> if (controlsVisible) controlsVisible = false else poke()
                            else -> poke()
                        }
                    },
                    onDoubleTap = { offset ->
                        if (c.phase == VideoPlayerController.Phase.READY) {
                            val forward = offset.x > size.width / 2f
                            if (skipSeconds == 0 || skipForward != forward) skipSeconds = 0
                            skipForward = forward
                            skipSeconds += SKIP_MS / 1000
                            skipTick++
                            c.seekBy(if (forward) SKIP_MS else -SKIP_MS)
                        } else if (c.phase == VideoPlayerController.Phase.IDLE) {
                            c.play()
                        }
                    }
                )
            }
    ) {
        // ----- before playing: big play button and the length -----
        if (idle) {
            PlayDisc(DsRoundedIcons.Play, big, Modifier.align(Alignment.Center)) { c.play() }
            val d = previewDurationMs ?: 0
            if (d > 0) {
                Text(
                    formatTime(d),
                    color = Color.White,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.Black.copy(alpha = 0.65f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            if (fullscreen) TopBar(title, onBack = onToggleFullscreen, pad = pad, menu = {})
        }

        // ----- error -----
        if (c.phase == VideoPlayerController.Phase.ERROR) {
            Column(
                Modifier.align(Alignment.Center).fillMaxWidth().background(Color.Black.copy(alpha = 0.55f)).padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(DsRoundedIcons.Error, null, tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(30.dp))
                Spacer(Modifier.height(6.dp))
                Text(c.error ?: stringResource(R.string.video_player_ui_video_could_not_be_loaded), color = Color.White, fontSize = 12.5.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                DsActionPair(
                    secondaryLabel = stringResource(R.string.chat_screen_retry),
                    primaryLabel = stringResource(R.string.video_player_ui_open_in_another_app),
                    onSecondary = { c.retry() },
                    onPrimary = { c.openElsewhere() },
                    modifier = Modifier.widthIn(max = 320.dp)
                )
            }
            if (fullscreen) TopBar(title, onBack = onToggleFullscreen, pad = pad, menu = {})
        }

        // ----- loading / buffering / downloading / preparing a share -----
        val loading = c.task != null || c.phase == VideoPlayerController.Phase.PREPARING || (ready && c.isBuffering)
        if (loading) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(big).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                    val p = c.taskProgress
                    if (p != null) DsProgressRing(progress = p, diameter = big * 0.5f, strokeWidth = 2.5.dp, color = Color.White)
                    else DsActivityIndicator(color = Color.White, strokeWidth = 2.5.dp, modifier = Modifier.size(big * 0.5f))
                }
                c.task?.let { label ->
                    Spacer(Modifier.height(6.dp))
                    Text(
                        label + (c.taskProgress?.let { "  ${(it * 100).toInt()}%" } ?: ""),
                        color = Color.White, fontSize = 12.sp,
                        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                    DsButton(
                        text = stringResource(R.string.accounts_ui_cancel),
                        onClick = { c.cancelTask() },
                        kind = DsButtonKind.TEXT,
                        contentColor = Color.White,
                        minHeight = 36.dp
                    )
                }
            }
        }

        // ----- double-tap skip bubble -----
        if (skipSeconds > 0) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(0.4f)
                    .align(if (skipForward) Alignment.CenterEnd else Alignment.CenterStart)
                    .clip(if (skipForward) RoundedCornerShape(topStartPercent = 50, bottomStartPercent = 50) else RoundedCornerShape(topEndPercent = 50, bottomEndPercent = 50))
                    .background(Color.White.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(if (skipForward) DsRoundedIcons.FastForward else DsRoundedIcons.FastRewind, null, tint = Color.White, modifier = Modifier.size(if (fullscreen) 34.dp else 26.dp))
                    Text(stringResource(R.string.video_player_ui_seconds, skipSeconds.toString()), color = Color.White, fontSize = if (fullscreen) 13.sp else 11.sp, fontWeight = FontWeight.Medium)
                }
            }
        }

        // ----- player controls -----
        AnimatedVisibility(visible = ready && controlsVisible, enter = AppMotion.Transitions.selectionEnter(AgclioDesign.reducedMotion), exit = AppMotion.Transitions.selectionExit(AgclioDesign.reducedMotion), modifier = Modifier.fillMaxSize()) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.45f), 0.3f to Color.Transparent, 0.65f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.6f)))
            ) {
                val menu: @Composable () -> Unit = {
                    Box {
                        ControlIcon(
                            DsIconKind.More.vector,
                            "More",
                            modifier = Modifier.dsCollapseRebound(expanded = menuOpen)
                        ) {
                            menuOpen = true
                            poke()
                        }
                        DsAnchoredPopup(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                            onClosed = { menuPage = VideoMenuPage.MAIN }
                        ) {
                            DsNestedPopupContent(
                                targetState = menuPage,
                                isForward = { from, to -> from == VideoMenuPage.MAIN && to == VideoMenuPage.SPEED }
                            ) { page ->
                                when (page) {
                                    VideoMenuPage.MAIN -> {
                                        DsActionItem(
                                            text = { Text(stringResource(R.string.video_player_ui_playback_speed, (speedLabel(c.speed)))) },
                                            leadingIcon = { Icon(DsRoundedIcons.PlaybackSpeed, null) },
                                            trailingIcon = { Icon(DsRoundedIcons.Right, null, modifier = Modifier.size(16.dp)) },
                                            onClick = { menuPage = VideoMenuPage.SPEED; poke() }
                                        )
                                        DsActionItem(
                                            text = { Text(if (c.muted) stringResource(R.string.video_player_ui_unmute) else stringResource(R.string.video_player_ui_mute)) },
                                            leadingIcon = { Icon(if (c.muted) DsRoundedIcons.VolumeUp else DsRoundedIcons.VolumeOff, null) },
                                            onClick = { menuOpen = false; c.toggleMute() }
                                        )
                                        DsHairlineDivider()
                                        // A stream (.m3u8) is a playlist of pieces, not one file: saving or sharing it would only
                                        // give the playlist text. Other players can still open it.
                                        if (!c.isStream) {
                                            DsActionItem(
                                                text = { Text(stringResource(R.string.full_screen_image_dialog_download)) },
                                                leadingIcon = { Icon(DsIconKind.Download.vector, null) },
                                                onClick = { menuOpen = false; ImageDownloadHelper.downloadVideo(context, c.source, title, scope, c.ownerKey) }
                                            )
                                            DsActionItem(
                                                text = { Text(stringResource(R.string.share_text)) },
                                                leadingIcon = { Icon(DsIconKind.Share.vector, null) },
                                                onClick = { menuOpen = false; c.share() }
                                            )
                                        }
                                        DsActionItem(
                                            text = { Text(stringResource(R.string.video_player_ui_open_in_another_app)) },
                                            leadingIcon = { Icon(DsRoundedIcons.External, null) },
                                            onClick = { menuOpen = false; c.openElsewhere() }
                                        )
                                    }
                                    VideoMenuPage.SPEED -> {
                                        DsPopupBackHeader(
                                            title = stringResource(R.string.video_player_ui_playback_speed, speedLabel(c.speed)),
                                            onBack = { menuPage = VideoMenuPage.MAIN; poke() }
                                        )
                                        PLAYBACK_SPEEDS.forEach { s ->
                                            DsActionItem(
                                                text = { Text(speedLabel(s), fontWeight = if (s == c.speed) FontWeight.Bold else FontWeight.Normal) },
                                                selected = s == c.speed,
                                                onClick = { menuOpen = false; c.setPlaybackSpeed(s) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (fullscreen) {
                    TopBar(title, onBack = onToggleFullscreen, pad = pad, menu = menu)
                } else {
                    Box(Modifier.align(Alignment.TopEnd).padding(4.dp)) { menu() }
                }

                // center: back 10 s, play / pause, forward 10 s
                if (!c.isBuffering) {
                    Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (fullscreen) 40.dp else 24.dp)) {
                        ControlIcon(DsRoundedIcons.Replay10, "后退 10 秒", size = big * 0.62f) { c.seekBy(-SKIP_MS); poke() }
                        PlayDisc(
                            when {
                                c.completed -> DsRoundedIcons.Replay
                                c.isPlaying -> DsRoundedIcons.Pause
                                else -> DsRoundedIcons.Play
                            },
                            big
                        ) { c.toggle(); poke() }
                        ControlIcon(DsRoundedIcons.Forward10, "Forward 10 seconds", size = big * 0.62f) { c.seekBy(SKIP_MS); poke() }
                    }
                }

                // bottom: time, seek bar, speed / rotate / full screen
                Column(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .then(if (fullscreen) Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)) else Modifier)
                        .padding(horizontal = pad)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val shown = scrubFraction?.let { (it * c.durationMs).toInt() } ?: c.positionMs
                        Text(
                            "${formatTime(shown)} / ${formatTime(c.durationMs)}",
                            color = Color.White,
                            fontSize = if (fullscreen) 13.sp else 11.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                        if (c.speed != 1f) {
                            Spacer(Modifier.width(8.dp))
                            Text(speedLabel(c.speed), color = Color.White, fontSize = 10.5.sp, modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(Color.White.copy(alpha = 0.2f)).padding(horizontal = 4.dp, vertical = 1.dp))
                        }
                        Spacer(Modifier.weight(1f))
                        if (onRotate != null) ControlIcon(DsRoundedIcons.ScreenRotation, "Rotate", size = 22.dp) { onRotate(); poke() }
                        ControlIcon(if (fullscreen) DsRoundedIcons.FullscreenExit else DsRoundedIcons.Fullscreen, if (fullscreen) "退出全屏" else "全屏", size = if (fullscreen) 28.dp else 24.dp) { onToggleFullscreen() }
                    }
                    SeekBar(
                        c = c,
                        onScrub = { f -> scrubFraction = f; poke() },
                        modifier = Modifier.fillMaxWidth().padding(bottom = if (fullscreen) 8.dp else 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun BoxScope.TopBar(title: String, onBack: () -> Unit, pad: Dp, menu: @Composable () -> Unit) {
    Row(
        Modifier
            .align(Alignment.TopCenter)
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(horizontal = pad, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ControlIcon(DsRoundedIcons.Back, "关闭") { onBack() }
        Spacer(Modifier.width(8.dp))
        Text(title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        menu()
    }
}

@Composable
private fun PlayDisc(icon: ImageVector, size: Dp, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = CircleShape, color = Color.Black.copy(alpha = 0.5f), modifier = modifier.size(size)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = stringResource(R.string.video_player_ui_play_or_pause), tint = Color.White, modifier = Modifier.size(size * 0.6f))
        }
    }
}

@Composable
private fun ControlIcon(
    icon: ImageVector,
    description: String,
    size: Dp = 24.dp,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    DsIconButton(
        icon = icon,
        label = description,
        onClick = onClick,
        tint = Color.White,
        iconSize = size,
        modifier = modifier.size(size + 16.dp)
    )
}

/**
 * Drag anywhere on it (or tap) to jump. The time follows the finger, and the jump happens on release, to the exact
 * frame. The bar takes the touch from the start, so the chat list does not scroll instead.
 */
@Composable
private fun SeekBar(c: VideoPlayerController, onScrub: (Float?) -> Unit, modifier: Modifier) {
    var drag by remember { mutableStateOf<Float?>(null) }
    val duration = c.durationMs
    val position = if (duration > 0) (c.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val played = drag ?: position
    val accent = MaterialTheme.colorScheme.primary
    val seekLabel = stringResource(R.string.video_player_ui_seek_position)
    Box(
        modifier
            .height(28.dp)
            .semantics {
                if (duration > 0 && c.phase == VideoPlayerController.Phase.READY) {
                    contentDescription = seekLabel
                    progressBarRangeInfo = ProgressBarRangeInfo(position, 0f..1f)
                    if (c.currentItemSeekable) {
                        setProgress { fraction ->
                            val currentDuration = c.durationMs
                            if (currentDuration <= 0 || !fraction.isFinite() ||
                                c.phase != VideoPlayerController.Phase.READY || !c.canSeekCurrentItem()
                            ) return@setProgress false
                            val target = (fraction.coerceIn(0f, 1f) * currentDuration).toInt()
                            if (target == c.positionMs) return@setProgress false
                            c.seekTo(target)
                            onScrub(null)
                            true
                        }
                    }
                }
            }
            .pointerInput(duration) {
                if (duration <= 0) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    fun fraction(x: Float) = (x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                    try {
                        drag = fraction(down.position.x)
                        onScrub(drag)
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: return@awaitEachGesture
                            if (!change.pressed) {
                                // Compose delivers system cancellation as a consumed release.
                                if (change.isConsumed) return@awaitEachGesture
                                change.consume()
                                break
                            }
                            drag = fraction(change.position.x)
                            onScrub(drag)
                            change.consume()
                        }
                        drag?.let { c.seekTo((it * duration).toInt()) }
                    } finally {
                        drag = null
                        onScrub(null)
                    }
                }
            }
    ) {
        val active = drag != null
        Canvas(Modifier.fillMaxSize()) {
            val trackH = (if (active) 5.dp else 3.dp).toPx()
            val y = size.height / 2f
            val r = CornerRadius(trackH / 2f)
            drawRoundRect(Color.White.copy(alpha = 0.28f), Offset(0f, y - trackH / 2f), Size(size.width, trackH), r)
            drawRoundRect(Color.White.copy(alpha = 0.45f), Offset(0f, y - trackH / 2f), Size(size.width * c.bufferedFraction, trackH), r)
            drawRoundRect(accent, Offset(0f, y - trackH / 2f), Size(size.width * played, trackH), r)
            drawCircle(accent, radius = (if (active) 8.dp else 6.dp).toPx(), center = Offset(size.width * played, y))
        }
    }
}

private fun speedLabel(s: Float): String = if (s == s.toInt().toFloat()) "${s.toInt()}×" else "${s}×"

private fun formatTime(ms: Int): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
