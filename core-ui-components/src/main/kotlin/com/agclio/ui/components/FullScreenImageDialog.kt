package com.agclio.ui.components

import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsTopBarActionCapsule
import com.agclio.ui.designsystem.DsTopBarCapsuleSurface
import com.agclio.ui.designsystem.DsTopBarCapsuleAction
import androidx.compose.foundation.BorderStroke

import com.agclio.core.resources.R
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.DsFocusOverlayLayer
import com.agclio.ui.designsystem.DsFullScreenDialog
import com.agclio.ui.designsystem.dsFocusOverlayLayer
import com.agclio.ui.designsystem.rememberDsFocusOverlayState
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsIconKind
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
    var scale by remember(imageUrl) { mutableFloatStateOf(1f) }
    var offset by remember(imageUrl) { mutableStateOf(Offset.Zero) }
    val isZoomed by remember { derivedStateOf { scale != 1f } }

    val dialogSnackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    val imageRequest = remember(context, imageUrl) {
        buildAgclioImageRequest(context, imageUrl, crossfade = false)
    }

    val focusMotion = rememberDsFocusOverlayState(imageUrl)
    val latestDismiss by rememberUpdatedState(onDismiss)
    DsFullScreenDialog(
        onDismissRequest = { latestDismiss() },
        systemBarSurfaceColor = AppColors.terminalBg,
        focusOverlayMotion = focusMotion,
    ) {
        Box(
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .dsFocusOverlayLayer(focusMotion, DsFocusOverlayLayer.BACKDROP)
                    .background(com.agclio.theme.AppColors.terminalBg.copy(alpha = 0.96f))
            )
            // Main Zoomable & Pannable Image Area
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .dsFocusOverlayLayer(focusMotion, DsFocusOverlayLayer.BODY)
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
                if (imageRequest != null) {
                    AsyncImage(
                        model = imageRequest,
                        contentDescription = title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp)
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            }
                    )
                }
            }

            // Top Overlay Bar (Title, Zoom Reset, Download, Close)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .dsFocusOverlayLayer(focusMotion, DsFocusOverlayLayer.TOP_BAR)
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
                    .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .align(Alignment.TopCenter),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Keep the dark media overlay independent of the app theme on both sides.
                val mediaFill = Color.White.copy(alpha = 0.15f)
                val mediaRim = BorderStroke(AgclioDesign.borders.hairline, Color.White.copy(alpha = 0.22f))
                val actionHeight = AgclioDesign.sizes.primaryPillHeight
                DsTopBarCapsuleSurface(
                    color = mediaFill,
                    border = mediaRim,
                    backdropBase = null,
                    modifier = Modifier.size(actionHeight)
                ) {
                    DsIconButton(
                        icon = DsIconKind.Close.vector,
                        label = stringResource(R.string.accounts_ui_close),
                        onClick = { focusMotion.dismiss { latestDismiss() } },
                        tint = Color.White
                    )
                }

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
                        if (isZoomed) {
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
                                        imageSource = imageUrl,
                                        title = title,
                                        coroutineScope = coroutineScope,
                                        snackbarHostState = dialogSnackbarHostState
                                    )
                                },
                            )
                        )
                    },
                    height = actionHeight,
                    containerColor = mediaFill,
                    backdropBase = null,
                    border = mediaRim,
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

