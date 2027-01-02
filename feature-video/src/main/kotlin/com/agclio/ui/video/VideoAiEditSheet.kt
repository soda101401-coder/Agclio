package com.agclio.ui.video

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.agclio.core.video.Token
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSheetActionRow
import com.agclio.ui.designsystem.DsSheetDivider
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsTextField
import android.content.Context
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.agclio.core.resources.R

private enum class AiEditExecutionMode {
    DIRECT,
    PROPOSE,
}

private data class QuotedTokenSpan(
    val startId: Int,
    val endId: Int,
    val tokenIds: List<Int>,
    val previewText: String,
)

private fun groupQuotedTokens(tokens: List<Token>): List<QuotedTokenSpan> {
    if (tokens.isEmpty()) return emptyList()
    val sorted = tokens.sortedBy { it.id }
    val spans = ArrayList<QuotedTokenSpan>()
    var group = mutableListOf(sorted.first())
    fun flush() {
        val text = group.joinToString("") { it.text }.trim().take(28)
        spans.add(
            QuotedTokenSpan(
                startId = group.first().id,
                endId = group.last().id,
                tokenIds = group.map { it.id },
                previewText = text,
            )
        )
    }
    for (i in 1 until sorted.size) {
        val tok = sorted[i]
        if (tok.id == group.last().id + 1) {
            group.add(tok)
        } else {
            flush()
            group = mutableListOf(tok)
        }
    }
    flush()
    return spans
}

private fun buildVideoAgentPrompt(
    context: Context,
    planId: String,
    fileName: String,
    planVersion: Int,
    aspectRatioLabel: String,
    durationLabel: String,
    quotedSpans: List<QuotedTokenSpan>,
    mode: AiEditExecutionMode,
    userTask: String,
): String {
    val mediaSummary = buildString {
        append("planId=")
        append(planId)
        if (fileName.isNotBlank()) {
            append(context.getString(R.string.video_ai_prompt_file_fmt, fileName))
        }
        append(" · v")
        append(planVersion)
        append(" · ")
        append(durationLabel)
        append(" · ")
        append(aspectRatioLabel)
    }
    val quoteBlock = if (quotedSpans.isNotEmpty()) {
        val sep = context.getString(R.string.video_ai_prompt_quote_sep)
        val rendered = quotedSpans.joinToString(sep) { span ->
            val range = if (span.startId == span.endId) "#${span.startId}" else "#${span.startId}..#${span.endId}"
            context.getString(R.string.video_ai_prompt_quote_item_fmt, range, span.previewText)
        }
        context.getString(R.string.video_ai_prompt_quote_block_fmt, rendered)
    } else {
        ""
    }
    val modeDirective = when (mode) {
        AiEditExecutionMode.DIRECT -> context.getString(R.string.video_ai_prompt_mode_direct)
        AiEditExecutionMode.PROPOSE -> context.getString(R.string.video_ai_prompt_mode_propose)
    }
    return context.getString(R.string.video_ai_prompt_template, mediaSummary, quoteBlock, userTask, modeDirective)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VideoAiEditSheet(
    planId: String,
    fileName: String,
    planVersion: Int,
    aspectRatioLabel: String,
    durationLabel: String,
    savedLabel: String,
    hasTranscript: Boolean,
    quotedTokens: List<Token>,
    onRemoveQuotedToken: (Int) -> Unit,
    onClearQuotedTokens: () -> Unit,
    onSubmitInstruction: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var instruction by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(AiEditExecutionMode.DIRECT) }
    val quotedSpans = remember(quotedTokens) { groupQuotedTokens(quotedTokens) }
    val presets = if (hasTranscript) {
        listOf(
            stringResource(R.string.video_ai_preset_tight_title) to stringResource(R.string.video_ai_preset_tight_prompt),
            stringResource(R.string.video_ai_preset_feed_ad_title) to stringResource(R.string.video_ai_preset_feed_ad_prompt),
            stringResource(R.string.video_ai_preset_storyboard_title) to stringResource(R.string.video_ai_preset_storyboard_prompt),
            stringResource(R.string.video_ai_preset_reframe_title) to stringResource(R.string.video_ai_preset_reframe_prompt),
            stringResource(R.string.video_ai_preset_retakes_title) to stringResource(R.string.video_ai_preset_retakes_prompt),
            stringResource(R.string.video_ai_preset_export_title) to stringResource(R.string.video_ai_preset_export_prompt),
        )
    } else {
        listOf(
            stringResource(R.string.video_ai_preset_notrans_tight_title) to stringResource(R.string.video_ai_preset_notrans_tight_prompt),
            stringResource(R.string.video_ai_preset_notrans_916_title) to stringResource(R.string.video_ai_preset_notrans_916_prompt),
            stringResource(R.string.video_ai_preset_notrans_169_title) to stringResource(R.string.video_ai_preset_notrans_169_prompt),
            stringResource(R.string.video_ai_preset_notrans_export_title) to stringResource(R.string.video_ai_preset_notrans_export_prompt),
        )
    }
    val subtitleText = "v$planVersion · $durationLabel · $aspectRatioLabel" +
        if (savedLabel.isNotBlank()) stringResource(R.string.video_ai_saved_suffix, savedLabel) else ""

    DsBottomSheet(
        onDismiss = onDismiss,
        title = stringResource(R.string.video_dock_ai_edit),
        subtitle = subtitleText,
        skipPartiallyExpanded = true,
    ) {
        DsSheetScrollColumn(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                bottom = AgclioDesign.spacing.xl,
            ),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(AiEditExecutionMode.DIRECT, stringResource(R.string.video_ai_mode_direct)),
                    DsSegmentOption(AiEditExecutionMode.PROPOSE, stringResource(R.string.video_ai_mode_propose)),
                ),
                selected = mode,
                onSelect = { mode = it },
                size = DsSlidingSelectorSize.Slim,
                modifier = Modifier.fillMaxWidth(),
            )

            DsSectionFooter(text = stringResource(R.string.video_ai_vision_model_hint))

            if (quotedSpans.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DsSectionHeader(stringResource(R.string.video_ai_quoted_header, quotedTokens.size))
                        DsButton(
                            text = stringResource(R.string.video_caption_clear),
                            onClick = onClearQuotedTokens,
                            kind = DsButtonKind.TEXT,
                            size = DsButtonSize.COMPACT,
                        )
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        quotedSpans.forEach { span ->
                            val rangeLabel = if (span.startId == span.endId) {
                                "#${span.startId}"
                            } else {
                                "#${span.startId}..#${span.endId}"
                            }
                            Box(
                                modifier = Modifier
                                    .clip(DsSquircleShape(AgclioDesign.radii.sm))
                                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f))
                                    .clickable {
                                        span.tokenIds.forEach(onRemoveQuotedToken)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = "$rangeLabel 「${span.previewText}」 ×",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                DsSectionHeader(stringResource(R.string.video_ai_quick_commands))
                presets.forEachIndexed { index, (title, task) ->
                    DsSheetActionRow(
                        title = title,
                        icon = DsRoundedIcons.AutoFix,
                        showChevron = true,
                        onClick = {
                            onSubmitInstruction(
                                buildVideoAgentPrompt(
                                    context = context,
                                    planId = planId,
                                    fileName = fileName,
                                    planVersion = planVersion,
                                    aspectRatioLabel = aspectRatioLabel,
                                    durationLabel = durationLabel,
                                    quotedSpans = quotedSpans,
                                    mode = mode,
                                    userTask = task,
                                )
                            )
                        },
                    )
                    if (index < presets.lastIndex) {
                        DsSheetDivider(hasLeadingIcon = true)
                    }
                }
            }

            DsTextField(
                value = instruction,
                onValueChange = { instruction = it },
                label = stringResource(R.string.video_ai_custom_label),
                placeholder = if (quotedSpans.isNotEmpty()) {
                    stringResource(R.string.video_ai_custom_placeholder_quoted)
                } else {
                    stringResource(R.string.video_ai_custom_placeholder_default)
                },
                singleLine = false,
                minLines = 3,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
            )

            DsButton(
                text = if (mode == AiEditExecutionMode.DIRECT) stringResource(R.string.video_ai_submit_direct) else stringResource(R.string.video_ai_submit_propose),
                onClick = {
                    val trimmed = instruction.trim()
                    val task = trimmed.ifEmpty { presets.first().second }
                    onSubmitInstruction(
                        buildVideoAgentPrompt(
                            context = context,
                            planId = planId,
                            fileName = fileName,
                            planVersion = planVersion,
                            aspectRatioLabel = aspectRatioLabel,
                            durationLabel = durationLabel,
                            quotedSpans = quotedSpans,
                            mode = mode,
                            userTask = task,
                        )
                    )
                },
                kind = DsButtonKind.PRIMARY,
                size = DsButtonSize.STANDARD,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
