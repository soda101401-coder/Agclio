package com.agclio.ui.video

import com.agclio.core.resources.R
import androidx.compose.ui.res.stringResource
import android.media.MediaPlayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.video.PersonalBgmEntry
import com.agclio.core.video.VideoBgmLibrary
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.dsGroupedCardColor
import kotlin.math.roundToInt

/**
 * Personal BGM library bottom sheet:
 * - Extract lossless audio from shared video links (Douyin/Xiaohongshu/etc.) or gallery videos/audio
 * - Audition saved tracks, mount directly as looping BGM (from start or detected climax peak), or delete
 */
@Composable
internal fun VideoBgmLibrarySheet(
    items: List<PersonalBgmEntry>,
    hasActiveSession: Boolean,
    isImporting: Boolean,
    onImportFromLink: () -> Unit,
    onImportFromMediaFile: () -> Unit,
    onMountBgm: (entry: PersonalBgmEntry, startFromPeak: Boolean) -> Unit,
    onDeleteBgm: (assetId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var playingId by remember { mutableStateOf<String?>(null) }
    var auditionPlayer by remember { mutableStateOf<MediaPlayer?>(null) }

    fun stopAudition() {
        runCatching { auditionPlayer?.stop() }
        runCatching { auditionPlayer?.release() }
        auditionPlayer = null
        playingId = null
    }

    fun toggleAudition(entry: PersonalBgmEntry) {
        if (playingId == entry.assetId) {
            stopAudition()
            return
        }
        stopAudition()
        val uri = VideoBgmLibrary.resolveUriIfPersonalBgm(context, entry.assetId) ?: return
        runCatching {
            val mp = MediaPlayer().apply {
                setDataSource(context, uri)
                setOnCompletionListener { stopAudition() }
                prepare()
                start()
            }
            auditionPlayer = mp
            playingId = entry.assetId
        }.onFailure {
            stopAudition()
        }
    }

    DisposableEffect(Unit) {
        onDispose { stopAudition() }
    }

    DsSnapBottomSheet(
        onDismiss = {
            stopAudition()
            onDismiss()
        },
    ) { _ ->
        DsSheetHeader(
            title = stringResource(R.string.video_bgm_title),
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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                DsButton(
                    text = stringResource(R.string.video_bgm_extract_from_link),
                    onClick = {
                        stopAudition()
                        onImportFromLink()
                    },
                    kind = DsButtonKind.PRIMARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isImporting,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                DsButton(
                    text = stringResource(R.string.video_bgm_pick_media),
                    onClick = {
                        stopAudition()
                        onImportFromMediaFile()
                    },
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    enabled = !isImporting,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }

            if (isImporting) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DsBlockScanIndicator(color = MaterialTheme.colorScheme.primary, blockCount = 4)
                    Text(
                        text = stringResource(R.string.video_bgm_analyzing),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (items.isEmpty()) {
                DsCard(
                    containerColor = dsGroupedCardColor(),
                    contentPadding = PaddingValues(AgclioDesign.spacing.md),
                ) {
                    Text(
                        text = stringResource(R.string.video_bgm_empty_title),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.video_bgm_empty_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            } else {
                DsSectionHeader(stringResource(R.string.video_bgm_saved_header, items.size))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height((items.size.coerceAtMost(4) * 116).dp),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    items(items, key = { it.assetId }) { entry ->
                        val isPlaying = playingId == entry.assetId
                        val firstPeakMs = entry.peakTimesMs.firstOrNull()
                        val metaParts = buildList {
                            if (entry.durationMs > 0L) add(VideoStudioUiLogic.formatShortDuration(entry.durationMs))
                            entry.bpm?.let { add("${it.roundToInt()} BPM") }
                            firstPeakMs?.let { add(stringResource(R.string.video_bgm_peak_time, VideoStudioUiLogic.formatTimecode(it))) }
                            entry.sourceLabel?.takeIf { it.isNotBlank() }?.let { add(it) }
                        }
                        DsCard(
                            containerColor = dsGroupedCardColor(),
                            contentPadding = PaddingValues(AgclioDesign.spacing.md),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                                Column {
                                    Text(
                                        text = entry.title,
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (metaParts.isNotEmpty()) {
                                        Text(
                                            text = metaParts.joinToString(" · "),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    DsButton(
                                        text = if (isPlaying) stringResource(R.string.video_sfx_stop) else stringResource(R.string.video_sfx_preview),
                                        onClick = { toggleAudition(entry) },
                                        kind = DsButtonKind.SECONDARY,
                                        size = DsButtonSize.COMPACT,
                                    )
                                    if (hasActiveSession) {
                                        DsButton(
                                            text = stringResource(R.string.video_bgm_set_bgm),
                                            onClick = {
                                                stopAudition()
                                                onMountBgm(entry, false)
                                            },
                                            kind = DsButtonKind.PRIMARY,
                                            size = DsButtonSize.COMPACT,
                                        )
                                        if (firstPeakMs != null && firstPeakMs > 1500L) {
                                            DsButton(
                                                text = stringResource(R.string.video_bgm_start_at_peak),
                                                onClick = {
                                                    stopAudition()
                                                    onMountBgm(entry, true)
                                                },
                                                kind = DsButtonKind.SECONDARY,
                                                size = DsButtonSize.COMPACT,
                                            )
                                        }
                                    }
                                    DsButton(
                                        text = stringResource(R.string.video_bgm_delete),
                                        onClick = {
                                            if (isPlaying) stopAudition()
                                            onDeleteBgm(entry.assetId)
                                        },
                                        kind = DsButtonKind.TEXT,
                                        size = DsButtonSize.COMPACT,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
