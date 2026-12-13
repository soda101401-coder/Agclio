package ai.antigem.ui.components

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsTopBarActionCapsule
import ai.antigem.ui.designsystem.DsTopBarCapsuleAction
import androidx.compose.foundation.BorderStroke

import ai.antigem.core.resources.R
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsFullScreenDialog
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest

/**
 * Fullscreen modal image viewer with smooth pinch-to-zoom, panning, double-tap zoom reset,
 * and native image sharing.
 */
@Composable
fun FullScreenImageDialog(
    imageUrl: String,
    title: String = "",
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }

    val dialogSnackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    val memKey = remember(imageUrl) { ai.antigem.data.remote.HubMediaResolver.normalizeKey(imageUrl) }
    var resolvedUri by remember(imageUrl) {
        mutableStateOf(if (imageUrl.isNotBlank()) ai.antigem.data.remote.HubMediaResolver.getResolvedUriSync(context, imageUrl) else "")
    }

    LaunchedEffect(imageUrl) {
        if (imageUrl.isNotBlank() && !ai.antigem.data.remote.HubMediaResolver.isLocalOrCached(context, imageUrl)) {
            val res = ai.antigem.data.remote.HubMediaResolver.resolveMediaUri(context, imageUrl)
            if (res.isNotBlank()) {
                resolvedUri = res
            }
        }
    }

    val finalUri = resolvedUri.ifBlank { imageUrl }
    val coilData: Any? = remember(finalUri, memKey) {
        val cachedBytes = ai.antigem.data.remote.HubMediaResolver.getImageBytes(memKey)
        when {
            cachedBytes != null -> cachedBytes
            finalUri.startsWith("data:image/") -> {
                try {
                    val b64 = finalUri.substringAfter("base64,")
                    android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                } catch (_: Exception) {
                    finalUri
                }
            }
            finalUri.isNotBlank() -> finalUri
            else -> null
        }
    }

    DsFullScreenDialog(
        onDismissRequest = onDismiss,
        systemBarSurfaceColor = AppColors.terminalBg
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(ai.antigem.theme.AppColors.terminalBg.copy(alpha = 0.96f))
        ) {
            // Main Zoomable & Pannable Image Area
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.2f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                }
                            }
                        )
                    }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(0.8f, 5f)
                            if (scale <= 1f) {
                                offset = Offset.Zero
                            } else {
                                offset = Offset(
                                    x = offset.x + pan.x,
                                    y = offset.y + pan.y
                                )
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                if (coilData != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(coilData)
                            .memoryCacheKey(memKey.ifBlank { null })
                            .setHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36 Agclio/1.0")
                            .decoderFactory(SvgDecoder.Factory())
                            .crossfade(false)
                            .build(),
                        contentDescription = title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp)
                            .graphicsLayer(
                                scaleX = scale,
                                scaleY = scale,
                                translationX = offset.x,
                                translationY = offset.y
                            )
                    )
                }
            }

            // Top Overlay Bar (Title, Zoom Reset, Download, Close)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.65f),
                                Color.Black.copy(alpha = 0.35f),
                                Color.Transparent
                            )
                        )
                    )
                    .statusBarsPadding()
                    .displayCutoutPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .align(Alignment.TopCenter),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DsIconButton(
                    icon = DsIconKind.Close.vector,
                    label = stringResource(R.string.accounts_ui_close),
                    onClick = onDismiss,
                    tint = Color.White,
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.15f))
                )

                Spacer(modifier = Modifier.width(12.dp))

                Text(
                    text = title.ifBlank { stringResource(R.string.full_screen_image_dialog_title) },
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                val resetDesc = stringResource(R.string.full_screen_image_dialog_reset_zoom)
                val downloadDesc = stringResource(R.string.full_screen_image_dialog_download)
                DsTopBarActionCapsule(
                    actions = buildList {
                        if (scale != 1f) {
                            add(
                                DsTopBarCapsuleAction(
                                    icon = DsRoundedIcons.Refresh,
                                    contentDescription = resetDesc,
                                    tint = Color.White,
                                    onClick = {
                                        scale = 1f
                                        offset = Offset.Zero
                                    },
                                )
                            )
                        }
                        add(
                            DsTopBarCapsuleAction(
                                icon = DsIconKind.Download.vector,
                                contentDescription = downloadDesc,
                                tint = Color.White,
                                onClick = {
                                    ImageDownloadHelper.downloadImage(
                                        context = context,
                                        imageSource = finalUri,
                                        title = title,
                                        coroutineScope = coroutineScope,
                                        snackbarHostState = dialogSnackbarHostState
                                    )
                                },
                            )
                        )
                    },
                    height = 38.dp,
                    containerColor = Color.White.copy(alpha = 0.15f),
                    backdropBase = null,
                    border = BorderStroke(AgclioDesign.borders.hairline, Color.White.copy(alpha = 0.22f)),
                )
            }

            // A separate dialog window retains its actionable queue and the shared top notice style.
            AppNotificationSnackbarHost(
                state = dialogSnackbarHostState,
                modifier = Modifier.align(Alignment.TopCenter)
                    .statusBarsPadding().padding(top = 64.dp)
            )
        }
    }
}

