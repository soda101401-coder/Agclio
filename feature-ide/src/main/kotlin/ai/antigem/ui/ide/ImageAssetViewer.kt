package ai.antigem.ui.ide

import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsActivityIndicator
import ai.antigem.ui.designsystem.DsCard

import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import ai.antigem.data.files.FileOpener
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.dsReadableForeground
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun ImageAssetViewer(
    filePath: String,
    fileName: String,
    modifier: Modifier = Modifier,
    onToggleXmlSource: (() -> Unit)? = null,
    localFile: Boolean = false,
    homeMarker: String? = null,
    editorScope: String? = null
) {
    val context = LocalContext.current
    var scale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }

    // Background mode: 0 = Checkerboard, 1 = White, 2 = Dark
    var bgMode by remember { mutableIntStateOf(0) }

    var imageSource by remember(filePath, localFile, homeMarker, editorScope) { mutableStateOf<File?>(null) }
    var preparing by remember(filePath, localFile, homeMarker, editorScope) { mutableStateOf(true) }

    val ext = remember(fileName) { fileName.substringAfterLast('.', "").lowercase() }
    val isSvg = ext == "svg"

    var imageDimensions by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var fileSizeText by remember { mutableStateOf<String?>(null) }

    // Read dimensions & file size in background
    LaunchedEffect(filePath, localFile, homeMarker, editorScope) {
        imageDimensions = null
        fileSizeText = null
        preparing = true
        try {
            val file = withContext(Dispatchers.IO) {
                FileOpener.materializeScoped(context, filePath, homeMarker, local = localFile, editorScope = editorScope).getOrNull()
            }
            imageSource = file
            withContext(Dispatchers.IO) {
                if (file != null) {
                    val bytes = file.length()
                    fileSizeText = when {
                        bytes < 1024 -> "$bytes B"
                        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
                        else -> String.format("%.2f MB", bytes.toDouble() / (1024 * 1024))
                    }
                    if (!isSvg) {
                        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(file.absolutePath, options)
                        if (options.outWidth > 0 && options.outHeight > 0) {
                            imageDimensions = Pair(options.outWidth, options.outHeight)
                        }
                    }
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            imageSource = null
        } finally {
            preparing = false
        }
    }

    val imageRequest = remember(imageSource, isSvg) {
        ImageRequest.Builder(context)
            .data(imageSource)
            .apply {
                if (isSvg) {
                    decoderFactory(SvgDecoder.Factory())
                }
            }
            .crossfade(true)
            .build()
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                when (bgMode) {
                    1 -> Color.White
                    2 -> ai.antigem.theme.AppColors.current.editorBg
                    else -> ai.antigem.theme.AppColors.current.editorBg
                }
            )
    ) {
        // 1. Checkerboard Canvas for transparency
        if (bgMode == 0) {
            CheckerboardCanvas(modifier = Modifier.fillMaxSize())
        }

        // 2. Zoomable & Pannable Image Area
        var imageState by remember { mutableStateOf<AsyncImagePainter.State>(AsyncImagePainter.State.Empty) }
        var viewportSize by remember { mutableStateOf(IntSize.Zero) }

        fun clampOffsets(targetScale: Float, x: Float, y: Float): Pair<Float, Float> {
            val maxX = ((viewportSize.width * (targetScale - 1f)) / 2f).coerceAtLeast(0f)
            val maxY = ((viewportSize.height * (targetScale - 1f)) / 2f).coerceAtLeast(0f)
            return x.coerceIn(-maxX, maxX) to y.coerceIn(-maxY, maxY)
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { viewportSize = it }
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val newScale = (scale * zoom).coerceIn(0.2f, 10f)
                        scale = newScale
                        val (clampedX, clampedY) = clampOffsets(newScale, offsetX + pan.x, offsetY + pan.y)
                        offsetX = clampedX
                        offsetY = clampedY
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            AsyncImage(
                model = imageRequest,
                contentDescription = fileName,
                onState = { imageState = it },
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offsetX,
                        translationY = offsetY
                    )
            )

            // Loading / Error Overlay
            when {
                preparing || imageState is AsyncImagePainter.State.Loading -> {
                    DsActivityIndicator(
                        color = AppColors.current.editorInfoText,
                        modifier = Modifier.size(40.dp)
                    )
                }
                imageSource == null || imageState is AsyncImagePainter.State.Error -> {
                    Surface(
                        shape = RoundedCornerShape(AgclioDesign.radii.lg),
                        color = AppColors.current.editorPanel.copy(alpha = 0.92f),
                        contentColor = AppColors.current.editorText,
                        modifier = Modifier.padding(24.dp)
                    ) {
                        DsEmptyState(
                            icon = DsRoundedIcons.ImageOff,
                            title = stringResource(R.string.image_asset_viewer_could_not_preview_image_asset)
                        )
                    }
                }
                else -> {}
            }
        }

        // 3. Floating Control & Info Overlay Bar
        val panelBg = AppColors.current.editorPanel
        val panelText = dsReadableForeground(panelBg, AppColors.current.editorText)
        val panelMuted = dsReadableForeground(panelBg, AppColors.current.editorMuted, 3f)
        val panelAccent = dsReadableForeground(panelBg, AppColors.current.editorInfoText, 3f)
        DsCard(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(12.dp)
                .fillMaxWidth(0.92f),
            cornerRadius = 10.dp,
            containerColor = panelBg.copy(alpha = 0.93f),
            borderColor = Color.Transparent,
            contentPadding = PaddingValues(0.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Info Section
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Image,
                        contentDescription = null,
                        tint = panelAccent,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = fileName,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = panelText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val dimText = imageDimensions?.let { "${it.first} × ${it.second} px" }
                            ?: if (isSvg) stringResource(R.string.image_asset_viewer_vector_svg) else ""
                        val sizeText = fileSizeText?.let { " • $it" } ?: ""
                        val zoomText = " • ${(scale * 100).toInt()}%"
                        Text(
                            text = "$dimText$sizeText$zoomText",
                            style = MaterialTheme.typography.labelSmall,
                            color = panelMuted,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Controls Section
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Background Canvas Switcher
                    DsIconButton(
                        icon = DsRoundedIcons.Contrast,
                        label = stringResource(R.string.image_asset_viewer_toggle_background),
                        onClick = { bgMode = (bgMode + 1) % 3 },
                        tint = when (bgMode) {
                            1 -> panelText
                            2 -> panelMuted
                            else -> panelAccent
                        },
                        iconSize = 18.dp,
                        modifier = Modifier.size(32.dp)
                    )
                    DsIconButton(
                        icon = DsRoundedIcons.ZoomOut,
                        label = stringResource(R.string.markdown_content_zoom_out),
                        onClick = {
                            val newScale = (scale - 0.25f).coerceAtLeast(0.25f)
                            scale = newScale
                            val (cx, cy) = clampOffsets(newScale, offsetX, offsetY)
                            offsetX = cx
                            offsetY = cy
                        },
                        tint = panelMuted,
                        iconSize = 18.dp,
                        modifier = Modifier.size(32.dp)
                    )
                    DsIconButton(
                        icon = DsRoundedIcons.Refresh,
                        label = stringResource(R.string.full_screen_image_dialog_reset_zoom),
                        onClick = {
                            scale = 1f
                            offsetX = 0f
                            offsetY = 0f
                        },
                        modifier = Modifier.size(32.dp),
                        tint = panelAccent,
                        iconSize = 18.dp
                    )
                    DsIconButton(
                        icon = DsRoundedIcons.ZoomIn,
                        label = stringResource(R.string.markdown_content_zoom_in),
                        onClick = {
                            val newScale = (scale + 0.25f).coerceAtMost(10f)
                            scale = newScale
                            val (cx, cy) = clampOffsets(newScale, offsetX, offsetY)
                            offsetX = cx
                            offsetY = cy
                        },
                        tint = panelMuted,
                        iconSize = 18.dp,
                        modifier = Modifier.size(32.dp)
                    )
                    if (isSvg && onToggleXmlSource != null) {
                        Spacer(modifier = Modifier.width(4.dp))
                        DsIconButton(
                            icon = DsRoundedIcons.Code,
                            label = stringResource(R.string.image_asset_viewer_view_svg_xml_source),
                            onClick = onToggleXmlSource,
                            tint = panelAccent,
                            iconSize = 18.dp,
                            modifier = Modifier.size(32.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckerboardCanvas(modifier: Modifier = Modifier) {
    val dark = ai.antigem.theme.AppColors.current.editorPanel
    val light = ai.antigem.theme.AppColors.current.editorLine
    Canvas(modifier = modifier) {
        val squareSize = 16.dp.toPx()
        val cols = (size.width / squareSize).toInt() + 1
        val rows = (size.height / squareSize).toInt() + 1

        for (c in 0 until cols) {
            for (r in 0 until rows) {
                val color = if ((c + r) % 2 == 0) dark else light
                drawRect(
                    color = color,
                    topLeft = Offset(c * squareSize, r * squareSize),
                    size = Size(squareSize, squareSize)
                )
            }
        }
    }
}
