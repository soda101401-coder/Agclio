package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import com.agclio.theme.AppColors
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.video.StickerCatalogEntry
import com.agclio.core.video.StickerCategory
import com.agclio.core.video.VideoStickerLibrary
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsActivityIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRadialGridEnter
import com.agclio.ui.designsystem.rememberDsRadialWaveTracker
import com.agclio.ui.designsystem.rememberDsRadialWaveEnabled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun VideoStickerSheet(
    isApplying: Boolean,
    onAddCatalogSticker: (StickerCatalogEntry) -> Unit,
    onPickCustomImageSticker: () -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedCategory by remember { mutableStateOf<StickerCategory?>(null) }
    val waveTracker = rememberDsRadialWaveTracker()
    val filtered = remember(selectedCategory) {
        if (selectedCategory == null) {
            VideoStickerLibrary.CATALOG
        } else {
            VideoStickerLibrary.CATALOG.filter { it.category == selectedCategory }
        }
    }

    DsSnapBottomSheet(
        onDismiss = onDismiss,
    ) { dismiss ->
        SheetHeader(title = stringResource(R.string.video_sticker_title), onDone = dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.video_sticker_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                DsButton(
                    text = stringResource(R.string.video_sticker_pick_gallery),
                    onClick = onPickCustomImageSticker,
                    enabled = !isApplying,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                )
            }

            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption<StickerCategory?>(null, stringResource(R.string.video_sticker_cat_all)),
                    DsSegmentOption<StickerCategory?>(StickerCategory.FACE_COVER, stringResource(R.string.video_sticker_cat_face_cover)),
                    DsSegmentOption<StickerCategory?>(StickerCategory.NATURE, stringResource(R.string.video_sticker_cat_nature)),
                    DsSegmentOption<StickerCategory?>(StickerCategory.PEOPLE, stringResource(R.string.video_sticker_cat_people)),
                    DsSegmentOption<StickerCategory?>(StickerCategory.ACCENT, stringResource(R.string.video_sticker_cat_accent)),
                ),
                selected = selectedCategory,
                onSelect = { selectedCategory = it },
                modifier = Modifier.fillMaxWidth(),
                equalWidth = false,
                size = DsSlidingSelectorSize.Slim,
            )

            // 4-column visual sticker grid with lazy on-demand PNG preview & cache badge
            val totalCount = filtered.size
            val waveEnabled = rememberDsRadialWaveEnabled(waveTracker, selectedCategory, totalCount > 0)
            filtered.chunked(4).forEachIndexed { rowIdx, rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    rowItems.forEachIndexed { colIdx, entry ->
                        val flatIndex = rowIdx * 4 + colIdx
                        StickerGridCell(
                            entry = entry,
                            enabled = !isApplying,
                            onClick = { onAddCatalogSticker(entry) },
                            modifier = Modifier
                                .weight(1f)
                                .dsRadialGridEnter(
                                    index = flatIndex,
                                    columns = 4,
                                    totalCount = totalCount,
                                    waveKey = selectedCategory,
                                    enabled = waveEnabled,
                                    tracker = waveTracker,
                                ),
                        )
                    }
                    repeat(4 - rowItems.size) {
                        Box(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun StickerGridCell(
    entry: StickerCatalogEntry,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var bitmap by remember(entry.assetId) { mutableStateOf<Bitmap?>(null) }
    var isCached by remember(entry.assetId) {
        mutableStateOf(VideoStickerLibrary.isDownloaded(context, entry.assetId))
    }
    var loadFailed by remember(entry.assetId) { mutableStateOf(false) }

    LaunchedEffect(entry.assetId) {
        loadFailed = false
        val file = VideoStickerLibrary.ensureDownloaded(context, entry.assetId)
        if (file != null) {
            isCached = true
            val decoded = withContext(Dispatchers.IO) {
                runCatching {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                    BitmapFactory.decodeFile(file.absolutePath, opts)
                }.getOrNull()
            }
            if (decoded != null) {
                bitmap = decoded
            } else {
                loadFailed = true
            }
        } else {
            loadFailed = true
        }
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(dsGroupedCardColor())
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant,
                shape = RoundedCornerShape(AgclioDesign.radii.md),
            )
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = bitmap
            when {
                bmp != null -> {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = entry.title,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(4.dp),
                    )
                }
                loadFailed -> {
                    Text(
                        text = stringResource(R.string.video_sticker_retry),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                else -> {
                    DsActivityIndicator(
                        diameter = 18.dp,
                        strokeWidth = 2.dp,
                    )
                }
            }
            if (isCached) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(AppColors.current.success),
                )
            }
        }
        Text(
            text = entry.title,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
