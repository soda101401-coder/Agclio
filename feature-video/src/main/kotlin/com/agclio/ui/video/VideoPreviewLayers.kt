package com.agclio.ui.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import com.agclio.core.video.AssetKind
import com.agclio.core.video.AudioTrackRole
import com.agclio.core.video.EditPlan
import com.agclio.core.video.KeyframeInterpolator
import com.agclio.core.video.MaskKind
import com.agclio.core.video.MediaAsset
import com.agclio.core.video.PipTrackItem
import com.agclio.core.video.OverlayItem
import com.agclio.core.video.overlayAnchorForPosition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

@Composable
internal fun PreviewImage(uri: Uri, scale: ContentScale = ContentScale.Crop) {
    val context = LocalContext.current
    key(uri) {
        val image by produceState<Bitmap?>(null, uri) {
            value = withContext(Dispatchers.IO) {
                runCatching {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
                    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                    while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > 2048) opts.inSampleSize *= 2
                    opts.inJustDecodeBounds = false
                    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                }.getOrNull()
            }
        }
        image?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = scale) }
    }
}

@Composable
private fun PreviewMedia(uri: Uri, position: Long, playing: Boolean, volume: Float, video: Boolean) {
    val context = LocalContext.current
    key(uri) {
        val player = remember(context) {
            ExoPlayer.Builder(context).build().apply {
                setMediaItem(MediaItem.fromUri(uri), position)
                prepare()
            }
        }
        DisposableEffect(player) { onDispose { player.release() } }
        LaunchedEffect(player, playing, position, volume) {
            player.volume = volume.coerceIn(0f, 1f)
            if (abs(player.currentPosition - position) > (if (playing) 120 else 1)) player.seekTo(position)
            player.playWhenReady = playing
        }
        if (video) AndroidView(
            factory = { TextureView(it).also(player::setVideoTextureView) },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
internal fun PreviewSticker(item: OverlayItem, uri: Uri, timeMs: Long, width: Dp, height: Dp) {
    val elapsed = timeMs - item.outStartMs
    val pose = KeyframeInterpolator.evaluate(item.keyframes, elapsed, KeyframeInterpolator.TransformState(
        scale = item.scale, rotationDegrees = item.rotationDegrees, opacity = item.opacity,
    ))
    val entrance = KeyframeInterpolator.evaluateEntrance(item.entranceAnim, elapsed)
    val (x, y) = overlayAnchorForPosition(item.position, item.x, item.y)
    val side = width * (pose.scale * entrance.scale).coerceIn(0.05f, 3f)
    val left = width * (x + (pose.translateX + entrance.translateX) / 2) - side / 2
    val top = height * (y - (pose.translateY + entrance.translateY) / 2) - side / 2
    Box(Modifier.offset(left, top).size(side).graphicsLayer {
        alpha = (pose.opacity * entrance.opacity).coerceIn(0f, 1f)
        rotationZ = pose.rotationDegrees + entrance.rotationDegrees
    }.then(if (item.mask?.kind == MaskKind.CIRCLE) Modifier.clip(CircleShape) else Modifier)) {
        PreviewImage(uri, ContentScale.Fit)
    }
}

@Composable
internal fun PreviewPip(
    pip: PipTrackItem, asset: MediaAsset, uri: Uri, timeMs: Long,
    playing: Boolean, width: Dp, height: Dp,
) {
    val elapsed = (timeMs - pip.outStartMs).coerceAtLeast(0L)
    val pose = KeyframeInterpolator.evaluate(
        pip.keyframes, elapsed, KeyframeInterpolator.TransformState(
            scale = pip.scale, rotationDegrees = pip.rotationDegrees, opacity = pip.opacity,
        ),
    )
    val ratio = asset.probe.width.coerceAtLeast(1).toFloat() / asset.probe.height.coerceAtLeast(1)
    val w = width * pose.scale.coerceIn(0.05f, 1.5f)
    val h = w / ratio
    val x = width * (pip.x + pose.translateX / 2) - w / 2
    val y = height * (pip.y - pose.translateY / 2) - h / 2
    Box(Modifier.offset(x, y).size(w, h).graphicsLayer {
        alpha = pose.opacity.coerceIn(0f, 1f)
        rotationZ = pose.rotationDegrees
    }.then(if (pip.mask?.kind == MaskKind.CIRCLE) Modifier.clip(CircleShape) else Modifier)) {
        if (asset.kind == AssetKind.IMAGE) PreviewImage(uri)
        else PreviewMedia(uri, pip.srcStartMs + elapsed, playing, if (pip.muted) 0f else pip.volume, true)
    }
}

@Composable
internal fun PreviewSfx(plan: EditPlan, uris: Map<String, Uri>, timeMs: Long, playing: Boolean) {
    for (clip in plan.audioTracks) {
        if (clip.role != AudioTrackRole.SFX || clip.volume <= 0f) continue
        val end = clip.outEndMs ?: (clip.outStartMs + ((clip.srcEndMs
            ?: plan.assets.firstOrNull { it.assetId == clip.assetId }?.probe?.durationMs ?: 0L) - clip.srcStartMs))
        if (timeMs !in clip.outStartMs until end) continue
        val uri = uris[clip.assetId] ?: continue
        key(clip.clipId) {
            PreviewMedia(uri, clip.srcStartMs + timeMs - clip.outStartMs, playing, clip.volume, false)
        }
    }
}
