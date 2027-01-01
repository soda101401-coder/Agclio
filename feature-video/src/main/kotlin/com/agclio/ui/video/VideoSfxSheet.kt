package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import android.media.MediaPlayer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.video.BuiltinSfx
import com.agclio.core.video.SfxCategory
import com.agclio.core.video.VideoSfxLibrary
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun VideoSfxSheet(
    isApplying: Boolean,
    onAddSfx: (BuiltinSfx) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedCategory by remember { mutableStateOf<SfxCategory?>(null) }
    var playingId by remember { mutableStateOf<String?>(null) }
    var activePlayer by remember { mutableStateOf<MediaPlayer?>(null) }

    fun stopPreview() {
        runCatching {
            activePlayer?.stop()
            activePlayer?.release()
        }
        activePlayer = null
        playingId = null
    }

    DisposableEffect(Unit) {
        onDispose { stopPreview() }
    }

    fun audition(sfx: BuiltinSfx) {
        if (playingId == sfx.assetId) {
            stopPreview()
            return
        }
        stopPreview()
        playingId = sfx.assetId
        scope.launch {
            val file = runCatching {
                withContext(Dispatchers.IO) { VideoSfxLibrary.materializeToFile(context, sfx) }
            }.getOrNull() ?: run {
                playingId = null
                return@launch
            }
            val player = runCatching {
                MediaPlayer().apply {
                    setDataSource(file.absolutePath)
                    setOnCompletionListener {
                        if (playingId == sfx.assetId) playingId = null
                        runCatching { release() }
                        if (activePlayer === this) activePlayer = null
                    }
                    setOnErrorListener { mp, _, _ ->
                        if (playingId == sfx.assetId) playingId = null
                        runCatching { mp.release() }
                        if (activePlayer === mp) activePlayer = null
                        true
                    }
                    prepare()
                    start()
                }
            }.getOrNull()
            if (player != null) {
                activePlayer = player
            } else {
                playingId = null
            }
        }
    }

    val filtered = remember(selectedCategory) {
        if (selectedCategory == null) {
            VideoSfxLibrary.BUILTIN_SFX
        } else {
            VideoSfxLibrary.BUILTIN_SFX.filter { it.category == selectedCategory }
        }
    }

    DsSnapBottomSheet(
        onDismiss = {
            stopPreview()
            onDismiss()
        },
        heightPolicy = DsSheetHeightPolicy.STANDARD,
    ) { _ ->
        DsSheetHeader(
            title = stringResource(R.string.video_sfx_title),
            modifier = Modifier.padding(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                bottom = AgclioDesign.spacing.sm,
            ),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            val allLabel = stringResource(R.string.video_sticker_cat_all)
            val options = remember(allLabel) {
                listOf(DsSegmentOption<SfxCategory?>(null, allLabel)) +
                    SfxCategory.entries.map { DsSegmentOption<SfxCategory?>(it, it.labelZh) }
            }
            DsSlidingSelector(
                options = options,
                selected = selectedCategory,
                onSelect = { selectedCategory = it },
                size = DsSlidingSelectorSize.Compact,
                modifier = Modifier.fillMaxWidth(),
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                for (sfx in filtered) {
                    val isPlaying = playingId == sfx.assetId
                    val interaction = remember(sfx.assetId) { MutableInteractionSource() }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(DsSquircleShape(AgclioDesign.radii.md))
                            .background(dsGroupedCardColor())
                            .clickable(
                                interactionSource = interaction,
                                indication = null,
                                onClick = { audition(sfx) },
                            )
                            .dsRowPressHighlight()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = sfx.titleZh,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = String.format(Locale.US, "%.1fs", sfx.durationMs / 1000.0),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = sfx.useCase,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        DsButton(
                            text = if (isPlaying) stringResource(R.string.video_sfx_stop) else stringResource(R.string.video_sfx_preview),
                            onClick = { audition(sfx) },
                            kind = DsButtonKind.TEXT,
                            size = DsButtonSize.COMPACT,
                        )
                        DsButton(
                            text = stringResource(R.string.video_sfx_add),
                            onClick = {
                                stopPreview()
                                onAddSfx(sfx)
                            },
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            enabled = !isApplying,
                        )
                    }
                }
            }
        }
    }
}
