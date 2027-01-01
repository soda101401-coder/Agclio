package com.agclio.ui.video

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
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
import androidx.compose.ui.unit.dp
import com.agclio.core.video.CoverAccent
import com.agclio.core.video.CoverAspect
import com.agclio.core.video.CoverFrameCandidate
import com.agclio.core.video.CoverSpec
import com.agclio.core.video.CoverTemplate
import com.agclio.core.video.EditPlan
import com.agclio.core.video.TokenKind
import com.agclio.core.video.VideoCoverRenderer
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsActivityIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.dsGroupedCardColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import androidx.compose.ui.res.stringResource
import com.agclio.core.resources.R

@Composable
internal fun VideoCoverSheet(
    plan: EditPlan,
    sourceUri: Uri,
    initialPositionMs: Long,
    customFontPath: String?,
    customImageUri: Uri?,
    hasIntroCover: Boolean,
    isSavingCover: Boolean,
    coverStatusMessage: String?,
    onPickCustomImage: () -> Unit,
    onClearCustomImage: () -> Unit,
    onSaveCoverToGallery: (CoverSpec, Bitmap) -> Unit,
    onApplyIntroCover: (CoverSpec, Bitmap, Long) -> Unit,
    onRemoveIntroCover: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sourceDurationMs = remember(plan.planId, plan.probe.durationMs) {
        plan.probe.durationMs.coerceAtLeast(1000L)
    }

    val defaultTitle = remember(plan.planId) {
        val fromOverlay = plan.overlays
            .firstOrNull { it.text.isNotBlank() }
            ?.text
            ?.trim()
        val fromTranscript = plan.tokens
            .filter { !it.deleted && it.kind != TokenKind.SILENCE && it.text.isNotBlank() }
            .take(10)
            .joinToString("") { it.text }
            .trim()
            .take(18)
        fromOverlay ?: fromTranscript.ifBlank {
            plan.probe.fileName.substringBeforeLast('.').take(16)
        }
    }

    var aspect by remember(plan.planId) {
        mutableStateOf(
            CoverAspect.fromVideoAspect(
                aspectRatio = plan.aspectRatio,
                videoWidth = plan.probe.width,
                videoHeight = plan.probe.height,
            ),
        )
    }
    var template by remember { mutableStateOf(CoverTemplate.CLEAN_BOLD) }
    var accent by remember { mutableStateOf(CoverAccent.AMBER) }
    var title by remember(plan.planId) { mutableStateOf(defaultTitle) }
    var subtitle by remember { mutableStateOf("") }
    var badge by remember { mutableStateOf("") }
    var fontScale by remember { mutableFloatStateOf(1f) }
    var scrimStrength by remember { mutableFloatStateOf(0.65f) }
    var verticalBias by remember { mutableFloatStateOf(0f) }
    var introDurationMs by remember { mutableLongStateOf(300L) }

    var selectedTimeMs by remember(plan.planId) {
        mutableLongStateOf(initialPositionMs.coerceIn(0L, sourceDurationMs))
    }
    var candidates by remember(sourceUri) { mutableStateOf<List<CoverFrameCandidate>>(emptyList()) }
    var isLoadingCandidates by remember(sourceUri) { mutableStateOf(true) }
    var sourceBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }

    val spec = remember(
        aspect,
        template,
        accent,
        title,
        subtitle,
        badge,
        verticalBias,
        scrimStrength,
        fontScale,
        customFontPath,
    ) {
        CoverSpec(
            aspect = aspect,
            template = template,
            accent = accent,
            title = title,
            subtitle = subtitle,
            badge = badge,
            verticalBias = verticalBias,
            scrimStrength = scrimStrength,
            fontScale = fontScale,
            customFontPath = customFontPath,
        )
    }

    // Extract smart recommended frames once per video source.
    LaunchedEffect(sourceUri, sourceDurationMs) {
        isLoadingCandidates = true
        val extracted = VideoCoverRenderer.extractBestCandidates(
            context = context,
            sourceUri = sourceUri,
            durationMs = sourceDurationMs,
            count = 6,
        )
        candidates = extracted
        isLoadingCandidates = false
        if (customImageUri == null && selectedTimeMs == 0L && extracted.isNotEmpty()) {
            selectedTimeMs = extracted.first().timeMs
        }
    }

    // Load full-res source frame or gallery image whenever selection changes.
    LaunchedEffect(sourceUri, selectedTimeMs, customImageUri) {
        if (customImageUri != null) {
            sourceBitmap = VideoCoverRenderer.decodeImageUri(context, customImageUri, maxDimensionPx = 1920)
        } else {
            delay(80L)
            sourceBitmap = VideoCoverRenderer.extractFrameAt(
                context = context,
                sourceUri = sourceUri,
                timeMs = selectedTimeMs,
                maxDimensionPx = 1920,
            )
        }
    }

    // Render live WYSIWYG preview on background thread.
    LaunchedEffect(sourceBitmap, spec) {
        val base = sourceBitmap ?: return@LaunchedEffect
        val rendered = withContext(Dispatchers.Default) {
            VideoCoverRenderer.renderCoverBitmap(base, spec, previewScale = 0.42f)
        }
        previewBitmap = rendered
    }

    DisposableEffect(Unit) {
        onDispose {
            candidates.forEach { if (!it.preview.isRecycled) it.preview.recycle() }
        }
    }

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        dismissible = !isSavingCover,
    ) { dismiss ->
        SheetHeader(title = stringResource(R.string.video_cover_title), onDone = if (isSavingCover) null else dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            // Live WYSIWYG cover preview
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AgclioDesign.radii.lg))
                    .background(Color(0xFF0E1015))
                    .padding(AgclioDesign.spacing.sm),
                contentAlignment = Alignment.Center,
            ) {
                val rendered = previewBitmap
                Box(
                    modifier = Modifier
                        .heightIn(min = 160.dp, max = 250.dp)
                        .aspectRatio(aspect.ratio, matchHeightConstraintsFirst = true)
                        .clip(RoundedCornerShape(AgclioDesign.radii.md))
                        .background(Color(0xFF181B22)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (rendered != null) {
                        Image(
                            bitmap = rendered.asImageBitmap(),
                            contentDescription = stringResource(R.string.video_cover_preview_desc),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        DsActivityIndicator(
                            diameter = 28.dp,
                            strokeWidth = 2.5.dp,
                        )
                    }
                }
            }

            // Frame source selector (smart recommendations + timeline scrub + gallery picker)
            DsSectionHeader(stringResource(R.string.video_cover_base_image))
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(AgclioDesign.spacing.md),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (customImageUri != null) {
                                stringResource(R.string.video_cover_using_gallery)
                            } else if (isLoadingCandidates) {
                                stringResource(R.string.video_cover_picking_frames)
                            } else {
                                stringResource(R.string.video_cover_recommended_frames)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                            if (customImageUri != null) {
                                DsButton(
                                    text = stringResource(R.string.video_cover_use_video_frame),
                                    onClick = onClearCustomImage,
                                    kind = DsButtonKind.TEXT,
                                    size = DsButtonSize.COMPACT,
                                )
                            }
                            DsButton(
                                text = stringResource(R.string.video_cover_pick_gallery),
                                onClick = onPickCustomImage,
                                kind = DsButtonKind.SECONDARY,
                                size = DsButtonSize.COMPACT,
                            )
                        }
                    }

                    if (candidates.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                        ) {
                            candidates.forEach { candidate ->
                                val isSelected = customImageUri == null &&
                                    kotlin.math.abs(candidate.timeMs - selectedTimeMs) <= 250L
                                Box(
                                    modifier = Modifier
                                        .width(72.dp)
                                        .height(54.dp)
                                        .clip(RoundedCornerShape(AgclioDesign.radii.sm))
                                        .border(
                                            width = if (isSelected) 2.dp else 1.dp,
                                            color = if (isSelected) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.outlineVariant
                                            },
                                            shape = RoundedCornerShape(AgclioDesign.radii.sm),
                                        )
                                        .clickable {
                                            if (customImageUri != null) onClearCustomImage()
                                            selectedTimeMs = candidate.timeMs
                                        },
                                ) {
                                    Image(
                                        bitmap = candidate.preview.asImageBitmap(),
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    Text(
                                        text = formatCoverTime(candidate.timeMs),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White,
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .background(Color.Black.copy(alpha = 0.60f))
                                            .padding(horizontal = 4.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (customImageUri == null) {
                        LabeledSliderRow(
                            label = stringResource(R.string.video_cover_fine_frame_pos),
                            valueText = formatCoverTime(selectedTimeMs),
                            value = selectedTimeMs.toFloat(),
                            valueRange = 0f..sourceDurationMs.toFloat(),
                            onValueChange = { selectedTimeMs = it.toLong() },
                            onValueChangeFinished = {},
                        )
                    }
                }
            }

            // Aspect ratio
            DsSectionHeader(stringResource(R.string.video_cover_ratio_section))
            UniformOptionGrid(
                options = CoverAspect.entries.map { it to it.label },
                selected = aspect,
                onSelect = { aspect = it },
            )

            // Template
            DsSectionHeader(stringResource(R.string.video_cover_template_section))
            UniformOptionGrid(
                options = CoverTemplate.entries.map { it to it.label },
                selected = template,
                onSelect = { template = it },
            )

            if (template != CoverTemplate.RAW_FRAME) {
                // Accent color swatches
                DsSectionHeader(stringResource(R.string.video_cover_accent_section))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                ) {
                    CoverAccent.entries.forEach { option ->
                        val isSelected = option == accent
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(AgclioDesign.radii.md))
                                .background(
                                    if (isSelected) {
                                        MaterialTheme.colorScheme.secondaryContainer
                                    } else {
                                        dsGroupedCardColor()
                                    },
                                )
                                .border(
                                    width = if (isSelected) 1.5.dp else 1.dp,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant
                                    },
                                    shape = RoundedCornerShape(AgclioDesign.radii.md),
                                )
                                .clickable { accent = option }
                                .padding(horizontal = 8.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .background(Color(option.argb))
                                    .border(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant, CircleShape),
                            )
                            Text(
                                text = option.label,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(start = 5.dp),
                                maxLines = 1,
                            )
                        }
                    }
                }

                // Cover copy fields
                DsSectionHeader(stringResource(R.string.video_cover_copy_section))
                DsTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = stringResource(R.string.video_cover_main_title),
                    placeholder = stringResource(R.string.video_cover_main_title_placeholder),
                    singleLine = false,
                    minLines = 1,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                ) {
                    DsTextField(
                        value = badge,
                        onValueChange = { badge = it },
                        label = stringResource(R.string.video_cover_badge_label),
                        placeholder = stringResource(R.string.video_cover_badge_placeholder),
                        singleLine = true,
                        modifier = Modifier.weight(0.42f),
                    )
                    DsTextField(
                        value = subtitle,
                        onValueChange = { subtitle = it },
                        label = stringResource(R.string.video_cover_subtitle_label),
                        placeholder = stringResource(R.string.video_cover_subtitle_placeholder),
                        singleLine = true,
                        modifier = Modifier.weight(0.58f),
                    )
                }

                // Typography & scrim sliders
                DsCard(
                    containerColor = dsGroupedCardColor(),
                    contentPadding = PaddingValues(0.dp),
                ) {
                    LabeledSliderRow(
                        label = stringResource(R.string.video_cover_font_scale),
                        valueText = "${(fontScale * 100f).toInt()}%",
                        value = fontScale,
                        valueRange = 0.75f..1.35f,
                        onValueChange = { fontScale = it },
                        onValueChangeFinished = {},
                    )
                    SheetRowDivider()
                    LabeledSliderRow(
                        label = stringResource(R.string.video_cover_scrim_darken),
                        valueText = "${(scrimStrength * 100f).toInt()}%",
                        value = scrimStrength,
                        valueRange = 0f..1f,
                        onValueChange = { scrimStrength = it },
                        onValueChangeFinished = {},
                    )
                    SheetRowDivider()
                    LabeledSliderRow(
                        label = stringResource(R.string.video_cover_vertical_pos),
                        valueText = when {
                            verticalBias < -0.05f -> stringResource(R.string.video_cover_pos_high)
                            verticalBias > 0.05f -> stringResource(R.string.video_cover_pos_low)
                            else -> stringResource(R.string.video_cover_pos_standard)
                        },
                        value = verticalBias,
                        valueRange = -0.25f..0.25f,
                        onValueChange = { verticalBias = it },
                        onValueChangeFinished = {},
                    )
                }
            }

            // Intro freeze-frame duration selector
            DsSectionHeader(stringResource(R.string.video_cover_intro_duration_section))
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(150L, stringResource(R.string.video_cover_dur_150ms)),
                    DsSegmentOption(300L, stringResource(R.string.video_cover_dur_300ms)),
                    DsSegmentOption(500L, stringResource(R.string.video_cover_dur_500ms)),
                ),
                selected = introDurationMs,
                onSelect = { introDurationMs = it },
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Slim,
            )

            if (!coverStatusMessage.isNullOrBlank()) {
                Text(
                    text = coverStatusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            // Dual output actions
            val currentSource = sourceBitmap
            DsButton(
                text = if (isSavingCover) stringResource(R.string.video_cover_saving) else stringResource(R.string.video_cover_save_gallery),
                onClick = {
                    if (currentSource != null) {
                        onSaveCoverToGallery(spec, currentSource)
                    }
                },
                enabled = !isSavingCover && currentSource != null,
                kind = DsButtonKind.PRIMARY,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
            ) {
                DsButton(
                    text = if (hasIntroCover) stringResource(R.string.video_cover_update_intro) else stringResource(R.string.video_cover_write_intro),
                    onClick = {
                        if (currentSource != null) {
                            onApplyIntroCover(spec, currentSource, introDurationMs)
                        }
                    },
                    enabled = !isSavingCover && currentSource != null,
                    kind = DsButtonKind.SECONDARY,
                    modifier = Modifier.weight(1f),
                )
                if (hasIntroCover) {
                    DsButton(
                        text = stringResource(R.string.video_cover_remove_intro),
                        onClick = onRemoveIntroCover,
                        enabled = !isSavingCover,
                        kind = DsButtonKind.OUTLINE,
                        size = DsButtonSize.STANDARD,
                    )
                }
            }
        }
    }
}

private fun formatCoverTime(ms: Long): String {
    val totalSec = ms.coerceAtLeast(0L) / 1000.0
    val mins = (totalSec / 60.0).toInt()
    val secs = totalSec - mins * 60.0
    return if (mins > 0) {
        String.format(Locale.US, "%d:%04.1f", mins, secs)
    } else {
        String.format(Locale.US, "%.1fs", secs)
    }
}
