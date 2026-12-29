package com.agclio.ui.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.video.AssetKind
import com.agclio.core.video.BrollCatalogItem
import com.agclio.core.video.BrollCategory
import com.agclio.core.video.BrollConfig
import com.agclio.core.video.VideoBrollLibrary
import com.agclio.theme.AgclioDesign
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
import com.agclio.ui.designsystem.dsGroupedCardColor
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
    var query by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<BrollCategory?>(null) }
    var placementMode by remember { mutableStateOf(BrollPlacementMode.CUTAWAY_KEEP_AUDIO) }
    var items by remember { mutableStateOf(VideoBrollLibrary.CURATED) }
    var isSearching by remember { mutableStateOf(false) }
    var showKeyConfig by remember { mutableStateOf(false) }
    var draftPexels by remember(brollConfig.pexelsApiKey) { mutableStateOf(brollConfig.pexelsApiKey) }
    var draftPixabay by remember(brollConfig.pixabayApiKey) { mutableStateOf(brollConfig.pixabayApiKey) }

    fun runSearch() {
        scope.launch {
            isSearching = true
            items = VideoBrollLibrary.search(context, query, selectedCategory)
            isSearching = false
        }
    }

    LaunchedEffect(selectedCategory) {
        items = VideoBrollLibrary.search(context, query, selectedCategory)
    }

    DsSnapBottomSheet(
        onDismiss = onDismiss,
        heightPolicy = DsSheetHeightPolicy.CONTENT_FIT,
    ) { dismiss ->
        SheetHeader(title = "空镜库（B-roll）", onDone = dismiss)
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
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text("搜空镜：咖啡 / 城市 / 办公 / 大海…") },
                )
                DsButton(
                    text = if (isSearching) "搜索中" else "搜索",
                    onClick = ::runSearch,
                    enabled = !isSearching,
                    kind = DsButtonKind.PRIMARY,
                    size = DsButtonSize.COMPACT,
                )
            }

            DsSlidingSelector(
                options = listOf(
                    DsSegmentOption(BrollPlacementMode.CUTAWAY_KEEP_AUDIO, "主轨切镜（保留原声）"),
                    DsSegmentOption(BrollPlacementMode.PIP_OVERLAY, "叠画中画（PiP）"),
                ),
                selected = placementMode,
                onSelect = { placementMode = it },
                modifier = Modifier.fillMaxWidth(),
                equalWidth = true,
                size = DsSlidingSelectorSize.Compact,
            )

            DsSlidingSelector(
                options = listOf(DsSegmentOption<BrollCategory?>(null, "全部")) +
                    BrollCategory.entries.map { DsSegmentOption(it, it.label) },
                selected = selectedCategory,
                onSelect = { selectedCategory = it },
                modifier = Modifier.fillMaxWidth(),
                equalWidth = false,
                size = DsSlidingSelectorSize.Compact,
            )

            Text(
                text = if (brollConfig.hasLiveProvider) {
                    "已接入免费在线空镜源 · 点击缩略图即按需下载并插入当前播放头"
                } else {
                    "内置精选空镜 · 授权见各素材 · 也可配置 Pexels/Pixabay Key 搜索更多素材"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (items.isEmpty()) {
                Text(
                    text = "没有找到匹配的空镜，试试换个关键词（如 咖啡 / city / tech）。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = AgclioDesign.spacing.md),
                )
            } else {
                val rows = items.chunked(2)
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    rows.forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                        ) {
                            rowItems.forEach { item ->
                                BrollGridCard(
                                    item = item,
                                    enabled = !isInserting,
                                    onClick = {
                                        onInsertBroll(item, placementMode == BrollPlacementMode.PIP_OVERLAY)
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (rowItems.size == 1) {
                                Box(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            DsSectionHeader("免费在线视频图库（可选）")
            DsCard(
                containerColor = dsGroupedCardColor(),
                contentPadding = PaddingValues(AgclioDesign.spacing.md),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showKeyConfig = !showKeyConfig },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Pexels / Pixabay 免费 API Key",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = if (brollConfig.hasLiveProvider) "已配置 · 可搜索在线空镜视频" else "未配置 · 填免费 Key 后智能体和前台均可实时搜视频",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = if (showKeyConfig) "收起" else "配置",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (showKeyConfig) {
                        OutlinedTextField(
                            value = draftPexels,
                            onValueChange = { draftPexels = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("Pexels API Key（免费申请）") },
                        )
                        OutlinedTextField(
                            value = draftPixabay,
                            onValueChange = { draftPixabay = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("Pixabay API Key（可选）") },
                        )
                        DsButton(
                            text = "保存并同步给智能体",
                            onClick = {
                                onSaveConfig(draftPexels, draftPixabay)
                                showKeyConfig = false
                            },
                            kind = DsButtonKind.PRIMARY,
                            size = DsButtonSize.COMPACT,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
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

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(dsGroupedCardColor())
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 10f)
                .background(Color(0xFF14171F)),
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
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(6.dp))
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
