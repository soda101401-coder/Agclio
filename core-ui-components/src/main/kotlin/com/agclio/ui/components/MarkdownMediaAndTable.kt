package com.agclio.ui.components

import androidx.compose.ui.semantics.Role
import com.agclio.theme.AppColors
import com.agclio.theme.QuotaGreen
import com.agclio.ui.designsystem.DsSurfaceRimTier
import com.agclio.ui.designsystem.dsFloatingControlElevation
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsSurfaceInnerRim
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agclio.theme.chatContentColors
import com.agclio.ui.designsystem.DsIconKind
import androidx.compose.foundation.shape.CircleShape
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.agclio.ui.designsystem.DsActivityIndicator
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.core.resources.R
import com.agclio.ui.designsystem.DsHairlineDivider
import com.agclio.ui.designsystem.DsIconButton
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import com.agclio.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import android.util.Log
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.agclio.ui.designsystem.DsCard
import androidx.compose.foundation.layout.PaddingValues

@Composable
fun rememberMarkdownMediaSource(source: String): State<Result<String>?> {
    val resolver = LocalFileLinkHandler.current.resolveMediaPath
    val external = source.startsWith("http://", true) || source.startsWith("https://", true) ||
        source.startsWith("content://", true) || source.startsWith("data:", true)
    val state = remember(source, resolver) {
        mutableStateOf<Result<String>?>(if (resolver == null || external) Result.success(source) else null)
    }
    LaunchedEffect(source, resolver) {
        if (resolver != null && !external) {
            state.value = try {
                Result.success(resolver(source))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }
    return state
}

/**
 * Renders an Image in Markdown using Coil with rounded corners and full-screen viewer.
 */
@Composable
fun MarkdownImageView(
    image: MarkdownBlock.Image,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    var showFullDialog by remember { mutableStateOf(false) }
    val downloadScope = rememberCoroutineScope()
    val sourceResult by rememberMarkdownMediaSource(image.url)
    val source = sourceResult?.getOrNull()?.takeIf { it.isNotBlank() }

    var retryNonce by remember(source) { mutableIntStateOf(0) }
    val imageRequest = remember(context, source, retryNonce) {
        source?.let {
            buildAgclioImageRequest(
                context = context,
                source = it,
                crossfade = false,
                retryNonce = retryNonce
            )
        }
    }
    var isImageLoading by remember(source, retryNonce, imageRequest) {
        mutableStateOf(imageRequest != null)
    }
    var isImageError by remember(source, retryNonce, imageRequest) {
        mutableStateOf(false)
    }

    val hasError = sourceResult != null && (imageRequest == null || isImageError)
    val cardShape = RoundedCornerShape(AgclioDesign.radii.lg)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .clip(cardShape)
            .background(dsGroupedCardColor(), cardShape)
            .dsSurfaceInnerRim(shape = cardShape, tier = DsSurfaceRimTier.TACTILE),
    ) {
        CompositionLocalProvider(LocalContentColor provides scheme.onSurface) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 340.dp)
                    .background(scheme.surfaceVariant.copy(alpha = 0.28f))
                    .clickable(enabled = source != null) {
                        if (isImageError) {
                            retryNonce++
                        } else {
                            showFullDialog = true
                        }
                    }
            ) {
                if (imageRequest != null) {
                    AsyncImage(
                        model = imageRequest,
                        contentDescription = image.alt,
                        contentScale = ContentScale.Fit,
                        onLoading = {
                            isImageLoading = true
                            isImageError = false
                        },
                        onSuccess = {
                            isImageLoading = false
                            isImageError = false
                        },
                        onError = { state ->
                            isImageLoading = false
                            isImageError = true
                            Log.e("MarkdownImageView", "Image load failed: " + state.result.throwable.javaClass.simpleName)
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (sourceResult == null || isImageLoading) {
                    DsActivityIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.dp,
                        color = chatContentColors().activity
                    )
                }

                if (hasError) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(16.dp)
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.ImageOff,
                            contentDescription = stringResource(R.string.markdown_content_failed_to_load_image),
                            tint = chatContentColors().error,
                            modifier = Modifier.size(32.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = image.alt.ifBlank { stringResource(R.string.markdown_content_failed_to_load_image) },
                            fontSize = 11.sp,
                            color = scheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        if (source != null) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.chat_screen_retry),
                                fontSize = 11.sp,
                                color = chatContentColors().link
                            )
                        }
                    }
                }
            }

            if (source != null && !hasError) {
                val displayTitle = image.alt.ifBlank {
                    source.substringAfterLast('/').substringBefore('?').ifBlank { "Image" }
                }
                val downloadKey = remember(source, displayTitle) { ArtifactDownloadHelper.downloadKey("image", source, displayTitle) }
                val receiptFlow = remember(downloadKey) {
                    ArtifactDownloadHelper.receipts.map { it[downloadKey] }.distinctUntilChanged()
                }
                val receipt by receiptFlow.collectAsStateWithLifecycle(initialValue = ArtifactDownloadHelper.receipts.value[downloadKey])
                val downloadState = receipt?.state ?: MediaDownloadState.IDLE
                val savedDownload = receipt?.saved
                DsHairlineDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            val saved = savedDownload
                            if (downloadState == MediaDownloadState.DONE && saved != null) {
                                downloadScope.launch { ArtifactDownloadHelper.openSavedImageOrRedownload(context, source, displayTitle, downloadKey, saved) }
                            } else {
                                showFullDialog = true
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = displayTitle,
                            fontSize = 13.5.sp,
                            lineHeight = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(
                                if (downloadState == MediaDownloadState.DONE) R.string.agclio_delivery_saved_open
                                else R.string.agclio_media_image_tap_preview
                            ),
                            fontSize = 11.5.sp,
                            lineHeight = 15.sp,
                            color = if (downloadState == MediaDownloadState.DONE) AppColors.success else scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    MediaDownloadCircleButton(
                        state = downloadState,
                        enabled = true,
                        onClick = {
                            when (downloadState) {
                                MediaDownloadState.DONE -> {
                                    savedDownload?.let { saved ->
                                        downloadScope.launch { ArtifactDownloadHelper.openSavedImageOrRedownload(context, source, displayTitle, downloadKey, saved) }
                                    }
                                }
                                MediaDownloadState.DOWNLOADING -> Unit
                                MediaDownloadState.IDLE -> {
                                    ArtifactDownloadHelper.request(context, "image", source, displayTitle, downloadKey) { app, sourceKey ->
                                        ImageDownloadHelper.saveImageToDownloads(app, source, displayTitle, sourceKey)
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

    if (showFullDialog && source != null) {
        FullScreenImageDialog(
            imageUrl = source,
            title = image.alt,
            onDismiss = { showFullDialog = false }
        )
    }
}

/**
 * Renders a local or remote video file (mp4/webm/mov) or HLS stream (m3u8) inline: thumbnail and length first, then a player with seek,
 * double-tap skip, full screen, speed, download and share (see [ChatVideoPlayer]).
 */
@Composable
fun MarkdownVideoView(
    video: MarkdownBlock.Video,
    modifier: Modifier = Modifier
) {
    val sourceResult by rememberMarkdownMediaSource(video.url)
    val source = sourceResult?.getOrNull()
    when {
        source != null -> ChatVideoPlayer(source = source, caption = video.alt, modifier = modifier)
        sourceResult?.isFailure == true -> Text(
            sourceResult?.exceptionOrNull()?.message ?: stringResource(R.string.agclio_media_video_cannot_open),
            modifier = modifier, color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        else -> DsActivityIndicator(modifier = modifier.size(24.dp), strokeWidth = 2.dp, color = chatContentColors().activity)
    }
}

private val YOUTUBE_EXTRACT_REGEX = Regex(
    """(?:https?://)?(?:www\.|m\.)?(?:youtube\.com/(?:watch\?(?:.*&)?v=|embed/|v/|shorts/)|youtu\.be/|img\.youtube\.com/vi/)([a-zA-Z0-9_-]{11})""",
    RegexOption.IGNORE_CASE
)

fun extractYouTubeVideoId(url: String): String? {
    val match = YOUTUBE_EXTRACT_REGEX.find(url)
    return match?.groupValues?.getOrNull(1)
}

/**
 * Embedded playable YouTube Video player card with 16:9 placeholder thumbnail,
 * direct in-chat WebView iframe playback, and an open in YouTube app / browser button.
 */
@Composable
fun YouTubeVideoView(
    video: MarkdownBlock.YouTubeVideo,
    modifier: Modifier = Modifier
) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val videoUrl = remember(video.videoId, video.originalUrl) {
        if (video.originalUrl.isNotBlank() && (video.originalUrl.contains("youtube.com") || video.originalUrl.contains("youtu.be"))) {
            video.originalUrl
        } else {
            "https://www.youtube.com/watch?v=${video.videoId}"
        }
    }
    val thumbnailUrl = remember(video.videoId, video.customThumbnailUrl) {
        video.customThumbnailUrl?.takeIf { it.isNotBlank() }
            ?: "https://img.youtube.com/vi/${video.videoId}/hqdefault.jpg"
    }
    val thumbnailRequest = remember(context, thumbnailUrl) {
        buildAgclioImageRequest(context, thumbnailUrl, crossfade = false)
    }
    val activeVideoId by remember {
        com.agclio.data.media.YouTubeMediaSessionManager.playbackState
            .map { it?.videoId }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)
    val isPlaying = activeVideoId == video.videoId
    val onStartPlay: () -> Unit = {
        com.agclio.data.media.YouTubeMediaSessionManager.getOrCreatePlayer(
            context = context,
            video = video
        )
    }
    var customFullscreenView by remember { mutableStateOf<android.view.View?>(null) }
    var customViewCallback by remember { mutableStateOf<android.webkit.WebChromeClient.CustomViewCallback?>(null) }

    if (customFullscreenView != null) {
        // ui-native: WebView CustomViewCallback fullscreen window requires edge-to-edge dialog host
        com.agclio.ui.designsystem.DsModalDialog(
            onDismissRequest = {
                try {
                    customViewCallback?.onCustomViewHidden()
                } catch (_: Exception) {}
                customFullscreenView = null
                customViewCallback = null
            },
            properties = androidx.compose.ui.window.DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false
            )
        ) {
            val dialogView = androidx.compose.ui.platform.LocalView.current
            DisposableEffect(dialogView) {
                val window = (dialogView.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
                    ?: (dialogView.context as? android.app.Activity)?.window
                if (window != null) {
                    val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, dialogView)
                    insetsController.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    insetsController.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
                onDispose {
                    if (window != null) {
                        val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, dialogView)
                        insetsController.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .safeDrawingPadding()
                    .displayCutoutPadding(),
                contentAlignment = Alignment.Center
            ) {
                AndroidView(
                    factory = { _ ->
                        val v = customFullscreenView!!
                        (v.parent as? android.view.ViewGroup)?.removeView(v)
                        v
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    DsCard(
        modifier = modifier.padding(vertical = 6.dp),
        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
        contentPadding = PaddingValues(0.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Header Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f, fill = false)
                ) {
                    // YouTube Red Icon
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFFFF0000)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = DsRoundedIcons.Play,
                            contentDescription = "YouTube",
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = video.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.markdown_content_youtube_video),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isPlaying) {
                        DsIconButton(
                            icon = DsRoundedIcons.Close,
                            label = stringResource(R.string.markdown_content_close_player),
                            onClick = {
                                com.agclio.data.media.YouTubeMediaSessionManager.release()
                            },
                            modifier = Modifier.size(28.dp),
                            tint = chatContentColors().error.copy(alpha = 0.85f),
                            iconSize = 16.dp
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                    }

                    // Open in External App / Browser
                    DsIconButton(
                        icon = DsRoundedIcons.External,
                        label = stringResource(R.string.markdown_content_open_in_youtube),
                        onClick = {
                            try {
                                uriHandler.openUri(videoUrl)
                            } catch (_: Exception) {}
                        },
                        modifier = Modifier.size(28.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                        iconSize = 16.dp
                    )
                }
            }

            // 16:9 Video Player / Thumbnail Area
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center
            ) {
                if (!isPlaying) {
                    // Thumbnail Preview
                    AsyncImage(
                        model = thumbnailRequest,
                        contentDescription = video.title ?: stringResource(R.string.markdown_content_youtube_thumbnail),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .clickable { onStartPlay() }
                    )

                    // Soft dark gradient overlay
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        Color.Black.copy(alpha = 0.45f)
                                    )
                                )
                            )
                            .clickable { onStartPlay() }
                    )

                    // Big Centered Play Button
                    val playShape = RoundedCornerShape(18.dp)
                    Box(
                        modifier = Modifier
                            .size(width = 62.dp, height = 42.dp)
                            .dsFloatingControlElevation(shape = playShape, isDark = true)
                            .clip(playShape)
                            .background(Color(0xFFFF0000).copy(alpha = 0.92f), playShape)
                            .clickable(role = Role.Button, onClick = onStartPlay)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = DsRoundedIcons.Play,
                                contentDescription = stringResource(R.string.markdown_content_play_video),
                                tint = Color.White,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    }
                } else {
                    AndroidView(
                        factory = { ctx ->
                            PreviewWebViewHost(ctx, com.agclio.data.media.YouTubeMediaSessionManager.getOrCreatePlayer(
                                context = ctx,
                                video = video,
                                onCustomView = { view, callback ->
                                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                                    customFullscreenView = view
                                    customViewCallback = callback
                                },
                                onHideCustomView = {
                                    try {
                                        customViewCallback?.onCustomViewHidden()
                                    } catch (_: Exception) {}
                                    customFullscreenView = null
                                    customViewCallback = null
                                }
                            ))
                        },
                        update = updatePlayer@{ host ->
                            if (host.mountedWebView() == null) return@updatePlayer
                            com.agclio.data.media.YouTubeMediaSessionManager.updateCallbacks(
                                onCustomView = { view, callback ->
                                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                                    customFullscreenView = view
                                    customViewCallback = callback
                                },
                                onHideCustomView = {
                                    try {
                                        customViewCallback?.onCustomViewHidden()
                                    } catch (_: Exception) {}
                                    customFullscreenView = null
                                    customViewCallback = null
                                }
                            )
                        },
                        onRelease = { host ->
                            host.releaseWebView()?.let { player ->
                                com.agclio.data.media.YouTubeMediaSessionManager.parkActivePlayer(context, player)
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}
