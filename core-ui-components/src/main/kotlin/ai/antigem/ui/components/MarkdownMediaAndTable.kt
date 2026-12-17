package ai.antigem.ui.components

import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.designsystem.dsGroupedCardColor
import kotlinx.coroutines.launch
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.designsystem.DsIconKind
import androidx.compose.foundation.shape.CircleShape
import kotlinx.coroutines.delay
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.core.resources.R
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import ai.antigem.theme.isAppInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Close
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
import coil.request.ImageRequest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import ai.antigem.ui.designsystem.DsCard
import androidx.compose.foundation.layout.PaddingValues

@Composable
internal fun rememberMarkdownMediaSource(source: String): State<Result<String>?> {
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
    val coroutineScope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val isDark = isAppInDarkTheme()
    var showFullDialog by remember { mutableStateOf(false) }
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
    var downloadState by remember(source) { mutableStateOf(MediaDownloadState.IDLE) }
    var savedDownload by remember(source) { mutableStateOf<SavedArtifactDownload?>(null) }

    val hasError = sourceResult != null && (imageRequest == null || isImageError)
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
                DsHairlineDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            val saved = savedDownload
                            if (downloadState == MediaDownloadState.DONE && saved != null) {
                                ArtifactDownloadHelper.openSavedArtifact(context, saved)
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
                                    savedDownload?.let { ArtifactDownloadHelper.openSavedArtifact(context, it) }
                                }
                                MediaDownloadState.DOWNLOADING -> Unit
                                MediaDownloadState.IDLE -> {
                                    downloadState = MediaDownloadState.DOWNLOADING
                                    coroutineScope.launch {
                                        val saved = ImageDownloadHelper.saveImageToDownloads(
                                            context = context,
                                            imageSource = source,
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
        ImageRequest.Builder(context)
            .data(thumbnailUrl)
            .memoryCachePolicy(coil.request.CachePolicy.ENABLED)
            .diskCachePolicy(coil.request.CachePolicy.DISABLED)
            .crossfade(false)
            .build()
    }
    val activeVideoId by remember {
        ai.antigem.data.media.YouTubeMediaSessionManager.playbackState
            .map { it?.videoId }
            .distinctUntilChanged()
    }.collectAsState(initial = null)
    val isPlaying = activeVideoId == video.videoId
    val onStartPlay: () -> Unit = {
        ai.antigem.data.media.YouTubeMediaSessionManager.getOrCreatePlayer(
            context = context,
            video = video
        )
    }
    var customFullscreenView by remember { mutableStateOf<android.view.View?>(null) }
    var customViewCallback by remember { mutableStateOf<android.webkit.WebChromeClient.CustomViewCallback?>(null) }

    if (customFullscreenView != null) {
        ai.antigem.ui.designsystem.DsModalDialog(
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
                                ai.antigem.data.media.YouTubeMediaSessionManager.release()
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
                    Surface(
                        onClick = onStartPlay,
                        shape = RoundedCornerShape(18.dp),
                        color = Color(0xFFFF0000).copy(alpha = 0.92f),
                        shadowElevation = 6.dp,
                        modifier = Modifier.size(width = 62.dp, height = 42.dp)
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
                    DisposableEffect(video.videoId) {
                        onDispose {
                            ai.antigem.data.media.YouTubeMediaSessionManager.parkActivePlayer(context)
                        }
                    }

                    AndroidView(
                        factory = { ctx ->
                            ai.antigem.data.media.YouTubeMediaSessionManager.getOrCreatePlayer(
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
                            )
                        },
                        update = { _ ->
                            ai.antigem.data.media.YouTubeMediaSessionManager.updateCallbacks(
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
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

/**
 * Native Jetpack Compose Table renderer with horizontal scrolling and styled borders.
 */
@Composable
fun MarkdownTableView(
    table: MarkdownBlock.Table,
    modifier: Modifier = Modifier,
    literalCells: Boolean = false
) {
    val isDark = isAppInDarkTheme()
    val density = LocalDensity.current
    val style = LocalChatVisualStyle.current.tokens()
    val grid = style?.technicalGrid ?: true
    val cellPadding = style?.tableCellPadding ?: 7.dp
    val gridWidth = if (grid) 1.dp else 0.dp

    val numCols = maxOf(
        table.headers.size,
        table.rows.maxOfOrNull { it.size } ?: 0,
        table.alignments.size
    )
    if (numCols == 0) return

    val normalizedHeaders = remember(table.headers, numCols) {
        if (table.headers.size < numCols) {
            table.headers + List(numCols - table.headers.size) { "" }
        } else {
            table.headers.take(numCols)
        }
    }
    val normalizedRows = remember(table.rows, numCols) {
        table.rows.map { row ->
            if (row.size < numCols) {
                row + List(numCols - row.size) { "" }
            } else {
                row.take(numCols)
            }
        }
    }

    // Keep table cells in sync with the same chat-only inline style and active semantic palette.
    val muted = LocalChatContentMuted.current
    val palette = chatContentColors()
    val cachedHeaders = remember(normalizedHeaders, isDark, palette, density, muted, literalCells) {
        normalizedHeaders.map { header ->
            if (literalCells) FormattedInlineResult(AnnotatedString(header), emptyMap())
            else buildRichAnnotatedString(header, false, isDark, density, muted = muted, palette = palette)
        }
    }
    val cachedRows = remember(normalizedRows, isDark, palette, density, muted, literalCells) {
        normalizedRows.map { row ->
            row.map { cell ->
                if (literalCells) FormattedInlineResult(AnnotatedString(cell), emptyMap())
                else buildRichAnnotatedString(cell, false, isDark, density, muted = muted, palette = palette)
            }
        }
    }

    // Compute consistent natural column widths (distinguishing CJK vs ASCII) and fit <=3 cols into viewport
    val colSpecs = remember(normalizedHeaders, normalizedRows, numCols) {
        (0 until numCols).map { colIdx ->
            val headerW = estimateTableTextWidthDp(normalizedHeaders.getOrNull(colIdx).orEmpty())
            val maxRowW = normalizedRows.maxOfOrNull { estimateTableTextWidthDp(it.getOrNull(colIdx).orEmpty()) } ?: 0f
            val natural = (maxOf(headerW, maxRowW) + 26f).coerceIn(64f, 260f)
            val minW = (headerW + 24f).coerceIn(58f, 116f)
            natural to minW
        }
    }

    val tableBorderAlpha = style?.tableBorderAlpha ?: if (grid) 0.18f else 0.08f
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .clip(RoundedCornerShape(AgclioDesign.radii.sm))
            .then(
                if (tableBorderAlpha > 0f) Modifier.border(
                    BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.onSurface.copy(alpha = tableBorderAlpha)),
                    RoundedCornerShape(AgclioDesign.radii.sm)
                ) else Modifier
            )
    ) {
        val availableWidthDp = maxWidth.value
        val hasBoundedWidth = maxWidth != androidx.compose.ui.unit.Dp.Infinity &&
                maxWidth != androidx.compose.ui.unit.Dp.Unspecified &&
                availableWidthDp > 0f
        val dividerTotalWidth = ((numCols - 1).coerceAtLeast(0) * gridWidth.value)
        val netAvailableWidth = (availableWidthDp - dividerTotalWidth).coerceAtLeast(0f)

        val finalWidths = remember(colSpecs, netAvailableWidth, hasBoundedWidth, numCols) {
            computeResponsiveColumnWidths(
                naturalWidths = colSpecs.map { it.first },
                minWidths = colSpecs.map { it.second },
                availableWidthDp = if (hasBoundedWidth) netAvailableWidth else 0f,
                fitToViewport = hasBoundedWidth && numCols <= 3
            ).map { it.dp }
        }

        val tableTotalWidth = remember(finalWidths, numCols, gridWidth) {
            finalWidths.fold(0.dp) { acc, dp -> acc + dp } + gridWidth * (numCols - 1).coerceAtLeast(0).toFloat()
        }

        val tableContext = LocalContext.current
        var tableCopied by remember(table) { mutableStateOf(false) }
        LaunchedEffect(tableCopied) {
            if (tableCopied) {
                delay(1800)
                tableCopied = false
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (style == ChatStyle.MINIMAL) 0f else 0.14f)
        ) {
            val dividerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)

            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (isDark) 0.35f else 0.42f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${normalizedRows.size} × $numCols",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                    )
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable {
                                copyTableToClipboard(tableContext, table, label = "Table")
                                tableCopied = true
                                AppToastHelper.showToast(
                                    tableContext.getString(R.string.code_block_copied),
                                    ChatToastType.SUCCESS
                                )
                            }
                            .padding(horizontal = 7.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = if (tableCopied) DsRoundedIcons.Check else DsIconKind.Copy.vector,
                            contentDescription = stringResource(R.string.copy_text),
                            tint = if (tableCopied) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = stringResource(if (tableCopied) R.string.code_block_copied else R.string.copy_text),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = if (tableCopied) QuotaGreen else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                DsHairlineDivider(color = dividerColor)
            Column(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .width(tableTotalWidth)
            ) {
                if (table.headers.isNotEmpty()) {
                    // Table Header Row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = style?.tableHeaderFill ?: 0.75f))
                    ) {
                        cachedHeaders.forEachIndexed { colIdx, headerResult ->
                            if (grid && colIdx > 0) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .width(1.dp)
                                        .background(dividerColor)
                                )
                            }

                            val colWidth = finalWidths.getOrElse(colIdx) { 100.dp }
                            val alignment = table.alignments.getOrElse(colIdx) { TableAlignment.LEFT }
                            val textAlign = when (alignment) {
                                TableAlignment.CENTER -> TextAlign.Center
                                TableAlignment.RIGHT -> TextAlign.End
                                TableAlignment.LEFT -> TextAlign.Start
                            }

                            Box(
                                modifier = Modifier
                                    .width(colWidth)
                                    .fillMaxHeight()
                                    .padding(horizontal = 12.dp, vertical = cellPadding),
                                contentAlignment = Alignment.TopStart
                            ) {
                                Text(
                                    text = headerResult.annotatedString,
                                    inlineContent = headerResult.inlineContent,
                                    modifier = Modifier.fillMaxWidth(),
                                    style = TextStyle(
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        textAlign = textAlign
                                    )
                                )
                            }
                        }
                    }

                    DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f))
                }

                // Table Data Rows
                cachedRows.forEachIndexed { rowIdx, rowCells ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .background(
                                if (rowIdx % 2 == 0) Color.Transparent
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = style?.tableStripe ?: 0.15f)
                            )
                    ) {
                        rowCells.forEachIndexed { colIdx, cellResult ->
                            if (grid && colIdx > 0) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .width(1.dp)
                                        .background(dividerColor)
                                )
                            }

                            val colWidth = finalWidths.getOrElse(colIdx) { 100.dp }
                            val alignment = table.alignments.getOrElse(colIdx) { TableAlignment.LEFT }
                            val textAlign = when (alignment) {
                                TableAlignment.CENTER -> TextAlign.Center
                                TableAlignment.RIGHT -> TextAlign.End
                                TableAlignment.LEFT -> TextAlign.Start
                            }

                            Box(
                                modifier = Modifier
                                    .width(colWidth)
                                    .fillMaxHeight()
                                    .padding(horizontal = 12.dp, vertical = cellPadding),
                                contentAlignment = Alignment.TopStart
                            ) {
                                Text(
                                    text = cellResult.annotatedString,
                                    inlineContent = cellResult.inlineContent,
                                    modifier = Modifier.fillMaxWidth(),
                                    style = TextStyle(
                                        fontSize = 13.sp,
                                        lineHeight = 19.sp,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        textAlign = textAlign
                                    )
                                )
                            }
                        }
                    }

                    if (rowIdx < cachedRows.size - 1) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                    }
                }
            }
            }
        }
    }
}
