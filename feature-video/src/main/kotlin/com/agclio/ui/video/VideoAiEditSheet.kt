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
            append(" · 文件「")
            append(fileName)
            append("」")
        }
        append(" · v")
        append(planVersion)
        append(" · ")
        append(durationLabel)
        append(" · ")
        append(aspectRatioLabel)
    }
    val quoteBlock = if (quotedSpans.isNotEmpty()) {
        val rendered = quotedSpans.joinToString("；") { span ->
            val range = if (span.startId == span.endId) "#${span.startId}" else "#${span.startId}..#${span.endId}"
            "$range「${span.previewText}」"
        }
        "\n重点引用片段：$rendered"
    } else {
        ""
    }
    val modeDirective = when (mode) {
        AiEditExecutionMode.DIRECT -> "请通过 agclio-video 直接执行修改，完成后简洁汇报新版本号与前后时长/片段变化。"
        AiEditExecutionMode.PROPOSE -> "请先读取当前状态与文稿并给出剪辑方案和预期改动，等我确认后再调用 video_plan 修改。"
    }
    return "请使用 video-edit 工作流处理当前视频工程（$mediaSummary）。$quoteBlock\n需求：$userTask\n$modeDirective"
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
    var instruction by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(AiEditExecutionMode.DIRECT) }
    val quotedSpans = remember(quotedTokens) { groupQuotedTokens(quotedTokens) }
    val presets = remember(hasTranscript) {
        if (hasTranscript) {
            listOf(
                "紧凑口播 · 去口癖与长停顿" to "做紧凑口播精剪：先查看 video_inspect 和 video_transcript，再应用 style=tight，去除口癖、重录废句和长停顿并开启轻推镜。",
                "信息流广告 · 节奏包装与贴图" to "按信息流广告预设包装：应用 shortFormPreset=feed_ad、9:16 竖屏、重点词高亮字幕，并在核心卖点词锚定贴图与闪白转场。",
                "按口播文稿生成分镜表" to "先扫描素材池镜头卡，再按口播文稿逐句生成可审核分镜表（video_storyboard set_sheet），等我在分镜页确认后再编译版本。",
                "16:9 转 9:16 自动主体追踪" to "把当前横屏素材用 16:9→9:16 自动追踪裁切并平滑关键帧运镜，同时开启安全区与口播字幕。",
                "仅删重录废句 · 保留自然气口" to "先读取 video_transcript，只帮我删除重录废句和明显卡壳，保留自然停顿气口，不要强行压缩节奏。",
                "自动精剪并准备 1080p 导出" to "按标准流程完成精剪（去口癖、重录、长停顿，开启清晰字幕），生成新版本后告诉我节省了多少时长，确认无误再触发 1080p 导出。",
            )
        } else {
            listOf(
                "切掉静音停顿 · 紧凑节奏" to "当前工程无逐词文稿，请查看 video_inspect 后应用 style=tight 并开启去停顿与轻推镜，尽量压缩静音空档。",
                "9:16 竖屏 · 轻推镜" to "把画幅改为 9:16 竖屏，保持自然节奏并开启轻推镜，关闭字幕避免空占位。",
                "16:9 横屏 · 自然节奏" to "把画幅改为 16:9 横屏，应用 natural 自然节奏并保留平滑过渡。",
                "检查方案并准备 1080p 导出" to "检查当前剪辑方案与保留片段，汇报总时长与剪除静音占比，无问题再触发 1080p 导出。",
            )
        }
    }
    val subtitleText = "v$planVersion · $durationLabel · $aspectRatioLabel" +
        if (savedLabel.isNotBlank()) "（已省 $savedLabel）" else ""

    DsBottomSheet(
        onDismiss = onDismiss,
        title = "智能剪辑",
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
                    DsSegmentOption(AiEditExecutionMode.DIRECT, "直接剪辑"),
                    DsSegmentOption(AiEditExecutionMode.PROPOSE, "先给方案"),
                ),
                selected = mode,
                onSelect = { mode = it },
                size = DsSlidingSelectorSize.Slim,
                modifier = Modifier.fillMaxWidth(),
            )

            if (quotedSpans.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DsSectionHeader("已引用片段（${quotedTokens.size} 词）")
                        DsButton(
                            text = "清空",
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
                DsSectionHeader("快捷指令")
                presets.forEachIndexed { index, (title, task) ->
                    DsSheetActionRow(
                        title = title,
                        icon = DsRoundedIcons.AutoFix,
                        showChevron = true,
                        onClick = {
                            onSubmitInstruction(
                                buildVideoAgentPrompt(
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
                label = "自定义剪辑要求",
                placeholder = if (quotedSpans.isNotEmpty()) {
                    "例如：删掉上面引用的片段，或把这段里的口误替掉…"
                } else {
                    "例如：删掉开头卡壳、把「阿克里奥」改成 Agclio、输出 9:16 竖屏…"
                },
                singleLine = false,
                minLines = 3,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
            )

            DsButton(
                text = if (mode == AiEditExecutionMode.DIRECT) "交给智能体剪辑" else "让智能体先给方案",
                onClick = {
                    val trimmed = instruction.trim()
                    val task = trimmed.ifEmpty { presets.first().second }
                    onSubmitInstruction(
                        buildVideoAgentPrompt(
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
