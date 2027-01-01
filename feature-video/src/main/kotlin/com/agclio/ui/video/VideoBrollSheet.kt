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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.resources.R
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
import com.agclio.ui.designsystem.DsCategoryStrip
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
            title = stringResource(if (showKeyConfig) R.string.video_broll_config_title else R.string.video_broll_title),
            leading = if (showKeyConfig) {
                {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Back,
                        contentDescription = stringResource(R.string.video_broll_back_desc),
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
                            contentDescription = stringResource(R.string.video_broll_config_key_desc),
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
                        placeholder = stringResource(R.string.video_broll_search_placeholder),
                        submitDescription = stringResource(R.string.video_broll_search_desc),
                        onSubmit = ::runSearch,
                        loading = isSearching,
                        submitEnabled = !isSearching && query.isNotBlank(),
                        keyboardType = KeyboardType.Text,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    DsAdaptiveSlidingSelector(
                        options = listOf(
                            DsSegmentOption(BrollPlacementMode.CUTAWAY_KEEP_AUDIO, stringResource(R.string.video_broll_mode_cutaway)),
                            DsSegmentOption(BrollPlacementMode.PIP_OVERLAY, stringResource(R.string.video_broll_mode_pip)),
                        ),
                        selected = placementMode,
                        onSelect = { placementMode = it },
                        size = DsSlidingSelectorSize.Compact,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    val allCategoryLabel = stringResource(R.string.video_broll_cat_all)
                    val categoryLabels = BrollCategory.entries.associateWith { cat ->
                        stringResource(
                            when (cat) {
                                BrollCategory.CITY_LIFE -> R.string.video_broll_cat_city_life
                                BrollCategory.TECH_WORK -> R.string.video_broll_cat_tech_work
                                BrollCategory.NATURE_MOOD -> R.string.video_broll_cat_nature_mood
                                BrollCategory.FOOD_COFFEE -> R.string.video_broll_cat_food_coffee
                            },
                        )
                    }
                    val categoryOptions = remember(allCategoryLabel, categoryLabels) {
                        listOf(DsSegmentOption<BrollCategory?>(null, allCategoryLabel)) +
                            BrollCategory.entries.map { cat -> DsSegmentOption<BrollCategory?>(cat, categoryLabels.getValue(cat)) }
                    }
                    DsCategoryStrip(
                        items = categoryOptions,
                        selected = selectedCategory,
                        onSelect = { selectedCategory = it },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(
                                if (brollConfig.hasLiveProvider) R.string.video_broll_status_live else R.string.video_broll_status_curated,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        if (!brollConfig.hasLiveProvider) {
                            Text(
                                text = stringResource(R.string.video_broll_config_source),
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
                            text = stringResource(R.string.video_broll_empty),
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
                        label = stringResource(R.string.video_broll_pexels_label),
                        showDescription = stringResource(R.string.video_broll_pexels_show),
                        hideDescription = stringResource(R.string.video_broll_pexels_hide),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DsPasswordField(
                        value = draftPixabay,
                        onValueChange = { draftPixabay = it },
                        label = stringResource(R.string.video_broll_pixabay_label),
                        showDescription = stringResource(R.string.video_broll_pixabay_show),
                        hideDescription = stringResource(R.string.video_broll_pixabay_hide),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DsButton(
                        text = stringResource(R.string.video_broll_save_sync),
                        onClick = {
                            onSaveConfig(draftPexels, draftPixabay)
                            showKeyConfig = false
                        },
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    DsSheetFooterNote(
                        text = stringResource(R.string.video_broll_key_note),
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
                    text = if (item.kind == AssetKind.VIDEO) stringResource(R.string.video_broll_video_duration_badge, (item.durationMs / 1000).toInt()) else item.license,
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
