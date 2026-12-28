package com.agclio.ui.video

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.video.AzureSpeechTtsClient
import com.agclio.core.video.AzureSpeechTtsConfig
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.DsBlockScanIndicator
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsCard
import com.agclio.ui.designsystem.DsSectionHeader
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSheetHeightPolicy
import com.agclio.ui.designsystem.DsSlidingSelector
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRowPressHighlight

@Composable
internal fun VideoVoiceoverSheet(
    initialConfig: AzureSpeechTtsConfig,
    isSynthesizing: Boolean,
    onSaveConfig: (region: String, apiKey: String, voice: String) -> Unit,
    onSynthesize: (script: String, region: String, apiKey: String, voice: String, speed: Float) -> Unit,
    onDismiss: () -> Unit,
) {
    var region by remember(initialConfig.region) {
        mutableStateOf(initialConfig.region.ifBlank { AzureSpeechTtsConfig.DEFAULT_REGION })
    }
    var apiKey by remember(initialConfig.apiKey) { mutableStateOf(initialConfig.apiKey) }
    var selectedVoice by remember(initialConfig.voice) {
        mutableStateOf(initialConfig.voice.ifBlank { AzureSpeechTtsConfig.DEFAULT_VOICE })
    }
    var speed by remember { mutableFloatStateOf(1.05f) }
    var script by remember { mutableStateOf("") }
    var showConfigEditor by remember(initialConfig.isConfigured) {
        mutableStateOf(!initialConfig.isConfigured)
    }

    val isReady = apiKey.trim().isNotEmpty() && region.trim().isNotEmpty()
    val charCount = script.trim().length

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        dismissible = !isSynthesizing,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "微软在线配音", onDone = if (isSynthesizing) null else dismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                .padding(bottom = AgclioDesign.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
        ) {
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(0.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .dsRowPressHighlight()
                        .clickable(
                            enabled = !isSynthesizing,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { showConfigEditor = !showConfigEditor }
                        .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.md),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = if (isReady) {
                                "微软语音已就绪 · ${region.trim()}"
                            } else {
                                "先配置微软语音服务"
                            },
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "免费层每月 50 万字，写好文案即可生成配音并同步字幕",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = if (showConfigEditor) "收起" else "配置",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                if (showConfigEditor) {
                    SheetRowDivider()
                    BorderlessFormFieldRow(
                        label = "服务区域",
                        value = region,
                        placeholder = "eastasia / southeastasia / eastus",
                        onValueChange = { region = it },
                    )
                    SheetRowDivider()
                    BorderlessFormFieldRow(
                        label = "API 密钥",
                        value = apiKey,
                        placeholder = "输入微软语音服务密钥",
                        secret = true,
                        onValueChange = { apiKey = it },
                    )
                    SheetRowDivider()
                    BorderlessFormFieldRow(
                        label = "音色名称",
                        value = selectedVoice,
                        placeholder = AzureSpeechTtsConfig.DEFAULT_VOICE,
                        onValueChange = { selectedVoice = it },
                    )
                    SheetRowDivider()
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                    ) {
                        DsButton(
                            text = "仅保存 API 配置",
                            onClick = {
                                onSaveConfig(region, apiKey, selectedVoice)
                                if (apiKey.trim().isNotEmpty() && region.trim().isNotEmpty()) {
                                    showConfigEditor = false
                                }
                            },
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                            enabled = !isSynthesizing && isReady,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }

            DsSectionHeader("选择音色")
            AzureVoiceGrid(
                selectedVoiceId = selectedVoice,
                enabled = !isSynthesizing,
                onSelect = { selectedVoice = it },
            )

            DsSectionHeader("语速")
            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(0.9f, "0.9x"),
                    DsSegmentOption(1.05f, "1.05x 推荐"),
                    DsSegmentOption(1.15f, "1.15x"),
                    DsSegmentOption(1.25f, "1.25x"),
                ),
                selected = speed,
                onSelect = { speed = it },
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Slim,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DsSectionHeader("配音文案")
                Text(
                    text = "$charCount 字",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val inputShape = DsSquircleShape(AgclioDesign.radii.md)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 112.dp, max = 220.dp)
                    .clip(inputShape)
                    .background(dsGroupedCardColor())
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        shape = inputShape,
                    )
                    .padding(AgclioDesign.spacing.md),
            ) {
                if (script.isEmpty()) {
                    Text(
                        text = "输入或粘贴配音文案，按标点自动断句并同步字幕…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                }
                BasicTextField(
                    value = script,
                    onValueChange = { script = it },
                    enabled = !isSynthesizing,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (isSynthesizing) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DsBlockScanIndicator(color = MaterialTheme.colorScheme.primary, blockCount = 4)
                    Text(
                        text = "正在调用微软语音合成并自动上轨…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            DsButton(
                text = if (isSynthesizing) "正在合成配音…" else "一键生成配音并上轨",
                onClick = {
                    onSynthesize(script.trim(), region, apiKey, selectedVoice, speed)
                },
                kind = DsButtonKind.PRIMARY,
                enabled = !isSynthesizing && isReady && charCount > 0,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AzureVoiceGrid(
    selectedVoiceId: String,
    enabled: Boolean,
    onSelect: (String) -> Unit,
) {
    val rows = remember { AzureSpeechTtsClient.CURATED_VOICES.chunked(2) }
    val chipShape = DsSquircleShape(AgclioDesign.radii.md)
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)) {
        rows.forEach { pair ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
            ) {
                pair.forEach { voice ->
                    val selected = voice.id.equals(selectedVoiceId.trim(), ignoreCase = true)
                    val container = if (selected) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                    } else {
                        dsGroupedCardColor()
                    }
                    val borderColor = if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(chipShape)
                            .background(container)
                            .border(1.dp, borderColor, chipShape)
                            .clickable(
                                enabled = enabled,
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onSelect(voice.id) }
                            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = voice.displayName,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = voice.styleHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (pair.size == 1) {
                    Box(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
