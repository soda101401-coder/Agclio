package com.agclio.ui.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.video.AssetKind
import com.agclio.core.video.BrollCatalogItem
import com.agclio.core.video.BrollCategory
import com.agclio.core.video.BrollConfig
import com.agclio.core.video.VideoBrollLibrary
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppColors
import com.agclio.ui.designsystem.DsActionSearchField
import com.agclio.ui.designsystem.DsActivityIndicator
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsPasswordField
import com.agclio.ui.designsystem.DsPresetChip
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSheetFooterNote
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSlidingSelectorSize
import com.agclio.ui.designsystem.DsSnapBottomSheet
import com.agclio.ui.designsystem.DsSquircleShape
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.dsGroupedCardColor
import com.agclio.ui.designsystem.dsRadialGridEnter
import com.agclio.ui.designsystem.rememberDsRadialWaveTracker
import com.agclio.ui.designsystem.rememberDsRadialWaveEnabled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

private enum class BrollPlacementMode {
    CUTAWAY_KEEP_AUDIO,
    PIP_OVERLAY,
}

@Composable
internal fun VideoBrollSheet(
    brollConfig: BrollConfig,
    isInserting: Boolean,
    onSaveConfig: (pexelsKey: String, pixabayKey: String) -> Unit,
    onInsertBroll: (item: BrollCatalogItem, asPip: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val waveTracker = rememberDsRadialWaveTracker()
    var query by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<BrollCategory?>(null) }
    var placementMode by remember { mutableStateOf(BrollPlacementMode.CUTAWAY_KEEP_AUDIO) }
    var items by remember { mutableStateOf(VideoBrollLibrary.CURATED) }
    var resultCategory by remember { mutableStateOf<BrollCategory?>(null) }
    var isSearching by remember { mutableStateOf(false) }
    var showKeyConfig by remember { mutableStateOf(false) }
    var draftPexels by remember(brollConfig.pexelsApiKey) { mutableStateOf(brollConfig.pexelsApiKey) }
    var draftPixabay by remember(brollConfig.pixabayApiKey) { mutableStateOf(brollConfig.pixabayApiKey) }

    fun runSearch() {
        scope.launch {
            isSearching = true
            val category = selectedCategory
            items = VideoBrollLibrary.search(context, query, category)
            resultCategory = category
            isSearching = false
        }
    }

    LaunchedEffect(selectedCategory) {
        val category = selectedCategory
        items = VideoBrollLibrary.search(context, query, category)
        resultCategory = category
    }

    DsSnapBottomSheet(
        onDismiss = onDismiss,
    ) { _ ->
        DsSheetHeader(
            title = if (showKeyConfig) "在线图库配置" else "空镜库",
            leading = if (showKeyConfig) {
                {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Back,
                        contentDescription = "返回空镜库",
                        onClick = { showKeyConfig = false },
                    )
                }
            } else {
                null
            },
            actions = if (!showKeyConfig) {
                {
                    Box {
                        DsTopBarIconButton(
                            icon = DsRoundedIcons.Key,
                            contentDescription = "配置在线图库 Key",
                            onClick = { showKeyConfig = true },
                        )
                        if (brollConfig.hasLiveProvider) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 8.dp, end = 8.dp)
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(AppColors.success),
                            )
                        }
                    }
                }
            } else {
                null
            },
            modifier = Modifier.padding(
                start = AgclioDesign.spacing.screenHorizontal,
                end = AgclioDesign.spacing.screenHorizontal,
                bottom = AgclioDesign.spacing.sm,
            ),
        )

        DsMorphingContent(
            targetState = showKeyConfig,
            direction = { from, to -> if (!from && to) 1 else -1 },
            modifier = Modifier.fillMaxWidth(),
        ) { inConfig ->
            if (!inConfig) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                        .padding(bottom = AgclioDesign.spacing.xl),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                ) {
                    DsActionSearchField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = "搜空镜：咖啡 / 城市 / 办公 / 大海…",
                        submitDescription = "搜索空镜",
                        onSubmit = ::runSearch,
                        loading = isSearching,
                        submitEnabled = !isSearching && query.isNotBlank(),
                        keyboardType = KeyboardType.Text,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    DsAdaptiveSlidingSelector(
                        options = listOf(
                            DsSegmentOption(BrollPlacementMode.CUTAWAY_KEEP_AUDIO, "主轨切镜（保留原声）"),
                            DsSegmentOption(BrollPlacementMode.PIP_OVERLAY, "叠画中画（PiP）"),
                        ),
                        selected = placementMode,
                        onSelect = { placementMode = it },
                        size = DsSlidingSelectorSize.Compact,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                    ) {
                        DsPresetChip(
                            label = "全部",
                            selected = selectedCategory == null,
                            onClick = { selectedCategory = null },
                        )
                        BrollCategory.entries.forEach { cat ->
                            DsPresetChip(
                                label = cat.label,
                                selected = selectedCategory == cat,
                                onClick = { selectedCategory = cat },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (brollConfig.hasLiveProvider) {
                                "已接入在线空镜源 · 点击即插入播放头"
                            } else {
                                "内置精选空镜 · 点击即插入播放头"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        if (!brollConfig.hasLiveProvider) {
                            Text(
                                text = "配置在线源",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clickable { showKeyConfig = true }
                                    .padding(start = AgclioDesign.spacing.sm),
                            )
                        }
                    }

                    if (items.isEmpty()) {
                        Text(
                            text = "没有找到匹配的空镜，试试换个关键词（如 咖啡 / city / tech）。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = AgclioDesign.spacing.md),
                        )
                    } else {
                        val rows = items.chunked(2)
                        val brollWaveKey = selectedCategory
                        val waveEnabled = rememberDsRadialWaveEnabled(waveTracker, brollWaveKey, resultCategory == brollWaveKey && items.isNotEmpty())
                        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                            rows.forEachIndexed { rowIdx, rowItems ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                                ) {
                                    rowItems.forEachIndexed { colIdx, item ->
                                        val flatIndex = rowIdx * 2 + colIdx
                                        BrollGridCard(
                                            item = item,
                                            enabled = !isInserting,
                                            onClick = {
                                                onInsertBroll(item, placementMode == BrollPlacementMode.PIP_OVERLAY)
                                            },
                                            modifier = Modifier
                                                .weight(1f)
                                                .dsRadialGridEnter(
                                                    index = flatIndex,
                                                    columns = 2,
                                                    totalCount = items.size,
                                                    waveKey = brollWaveKey,
                                                    enabled = waveEnabled,
                                                    tracker = waveTracker,
                                                ),
                                        )
                                    }
                                    if (rowItems.size == 1) {
                                        Box(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
                        .padding(bottom = AgclioDesign.spacing.xl),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                ) {
                    DsPasswordField(
                        value = draftPexels,
                        onValueChange = { draftPexels = it },
                        label = "Pexels API Key（免费申请）",
                        showDescription = "显示 Pexels Key",
                        hideDescription = "隐藏 Pexels Key",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DsPasswordField(
                        value = draftPixabay,
                        onValueChange = { draftPixabay = it },
                        label = "Pixabay API Key（可选）",
                        showDescription = "显示 Pixabay Key",
                        hideDescription = "隐藏 Pixabay Key",
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DsButton(
                        text = "保存并同步给智能体",
                        onClick = {
                            onSaveConfig(draftPexels, draftPixabay)
                            showKeyConfig = false
                        },
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DsSheetFooterNote(
                        text = "Key 仅保存在本机凭据存储中，配置后前台空镜库与 Dot 视频剪辑组均可实时检索在线免费空镜素材。",
                    )
                }
            }
        }
    }
}

@Composable
private fun BrollGridCard(
    item: BrollCatalogItem,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val uriHandler = LocalUriHandler.current
    var thumbBitmap by remember(item.assetId) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(item.assetId, item.thumbnailUrl) {
        if (item.thumbnailUrl.isNotBlank()) {
            thumbBitmap = withContext(Dispatchers.IO) {
                runCatching {
                    val conn = (URL(item.thumbnailUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 8_000
                        readTimeout = 10_000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "AgclioVideoStudio/1.0")
                    }
                    try {
                        if (conn.responseCode in 200..299) {
                            conn.inputStream.use { BitmapFactory.decodeStream(it) }
                        } else {
                            null
                        }
                    } finally {
                        conn.disconnect()
                    }
                }.getOrNull()
            }
        }
    }

    val cardShape = DsSquircleShape(AgclioDesign.radii.md)
    Column(
        modifier = modifier
            .clip(cardShape)
            .background(dsGroupedCardColor())
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 10f)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = thumbBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                DsActivityIndicator(
                    diameter = 18.dp,
                    strokeWidth = 2.dp,
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .clip(DsSquircleShape(AgclioDesign.radii.xs))
                    .background(Color.Black.copy(alpha = 0.64f))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = if (item.kind == AssetKind.VIDEO) "${item.durationMs / 1000}s 视频" else item.license,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (item.kind == AssetKind.VIDEO) "${item.source} · ${item.license}" else item.source,
                modifier = item.sourcePageUrl?.let { source ->
                    Modifier.clickable { uriHandler.openUri(source) }
                } ?: Modifier,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
