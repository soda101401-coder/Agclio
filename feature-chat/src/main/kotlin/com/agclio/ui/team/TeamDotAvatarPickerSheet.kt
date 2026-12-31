package com.agclio.ui.team

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agclio.core.resources.R
import com.agclio.domain.model.AgentKind
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.designsystem.DsAdaptiveSlidingSelector
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSectionFooter
import com.agclio.ui.designsystem.DsSegmentOption
import com.agclio.ui.designsystem.DsSheetHeader
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsTextField
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.designsystem.dsRadialGridEnter
import com.agclio.ui.designsystem.dsSheetHeightCap
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.min

private enum class DotAvatarPickerTab {
    NOTO_ANIMATED,
    NOTO_STATIC,
    CUSTOM_TEXT,
}

@Composable
internal fun teamDotAvatarSummary(avatarValue: String): String = when (val spec = DotAvatarSpec.parse(avatarValue)) {
    DotAvatarSpec.None -> stringResource(R.string.team_dot_avatar_picker_summary_default)
    is DotAvatarSpec.LocalPhoto -> stringResource(R.string.team_dot_avatar_picker_summary_photo)
    is DotAvatarSpec.NotoAnimated -> stringResource(R.string.team_dot_avatar_picker_summary_noto_anim)
    is DotAvatarSpec.NotoStatic -> stringResource(R.string.team_dot_avatar_picker_summary_noto_static)
    is DotAvatarSpec.SymbolText -> spec.text
}

/**
 * Interactive avatar selector with single-visual preview + edit badge used across Dot identity editors.
 */
@Composable
internal fun TeamDotAvatarTrigger(
    avatarValue: String,
    agentKind: AgentKind? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(58.dp)
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.team_dot_avatar_picker_change),
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        TeamDotAvatarBadge(
            avatarText = avatarValue,
            agentKind = agentKind,
            size = 56.dp,
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .size(20.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
                .border(
                    width = 1.5.dp,
                    color = MaterialTheme.colorScheme.surface,
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = DsRoundedIcons.Edit,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(11.dp),
            )
        }
    }
}

/**
 * Unified Dot avatar picker sheet:
 * - Gallery photo upload with in-sheet circular drag & pinch cropper (persisted locally as `img:<id>`)
 * - Google Noto official animated WebP (`noto_anim:<cp>`) & static vector SVG (`noto:<cp>`) catalog
 * - Optional short text / symbol fallback
 */
@Composable
internal fun TeamDotAvatarPickerSheet(
    currentAvatar: String,
    agentKind: AgentKind? = null,
    onDismiss: () -> Unit,
    onSelectAvatar: (String) -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val cropFailedMsg = stringResource(R.string.team_dot_avatar_picker_crop_failed)

    val initialSpec = remember(currentAvatar) { DotAvatarSpec.parse(currentAvatar) }
    var draftAvatar by remember(currentAvatar) { mutableStateOf(currentAvatar.trim()) }
    var activeTab by remember(currentAvatar) {
        mutableStateOf(
            when (initialSpec) {
                is DotAvatarSpec.NotoStatic -> DotAvatarPickerTab.NOTO_STATIC
                is DotAvatarSpec.SymbolText -> DotAvatarPickerTab.CUSTOM_TEXT
                else -> DotAvatarPickerTab.NOTO_ANIMATED
            }
        )
    }
    var customTextDraft by remember(currentAvatar) {
        mutableStateOf((initialSpec as? DotAvatarSpec.SymbolText)?.text.orEmpty())
    }
    var cropBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var cropScale by remember { mutableFloatStateOf(1f) }
    var cropOffsetX by remember { mutableFloatStateOf(0f) }
    var cropOffsetY by remember { mutableFloatStateOf(0f) }
    var savingCrop by remember { mutableStateOf(false) }

    val cropViewportDp = 260.dp
    val cropViewportPx = with(LocalDensity.current) { cropViewportDp.toPx() }

    DisposableEffect(cropBitmap) {
        val current = cropBitmap
        onDispose {
            if (current != null && !current.isRecycled) {
                current.recycle()
            }
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val decoded = TeamDotAvatarStorage.decodeForCrop(context, uri)
            if (decoded == null) {
                AppToastHelper.showToast(cropFailedMsg)
            } else {
                cropScale = 1f
                cropOffsetX = 0f
                cropOffsetY = 0f
                cropBitmap = decoded
            }
        }
    }

    fun exitCrop() {
        cropBitmap = null
        cropScale = 1f
        cropOffsetX = 0f
        cropOffsetY = 0f
    }

    // ui-native: L4 avatar picker modal sheet launched from profile editor
    DsBottomSheet(
        onDismiss = {
            exitCrop()
            onDismiss()
        },
        skipPartiallyExpanded = true,
    ) {
        val isCropping = cropBitmap != null
        BackHandler(enabled = isCropping) { exitCrop() }

        DsSheetHeader(
            title = stringResource(
                if (isCropping) R.string.team_dot_avatar_picker_crop_title
                else R.string.team_dot_avatar_picker_title,
            ),
            modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal),
            leading = {
                DsTopBarIconButton(
                    icon = if (isCropping) DsRoundedIcons.Back else DsRoundedIcons.Close,
                    contentDescription = stringResource(
                        if (isCropping) R.string.team_dot_hub_back_cd
                        else R.string.team_dot_clear_history_cancel,
                    ),
                    onClick = { if (isCropping) exitCrop() else onDismiss() },
                )
            },
            actions = {
                DsTopBarIconButton(
                    icon = DsRoundedIcons.Check,
                    contentDescription = stringResource(R.string.team_dot_action_save),
                    enabled = !savingCrop,
                    onClick = {
                        val bmp = cropBitmap
                        if (bmp != null) {
                            if (!savingCrop) {
                                savingCrop = true
                                scope.launch {
                                    try {
                                        val token = TeamDotAvatarStorage.saveCroppedAvatar(
                                            context = context,
                                            source = bmp,
                                            scale = cropScale,
                                            offsetXFraction = if (cropViewportPx > 0f) cropOffsetX / cropViewportPx else 0f,
                                            offsetYFraction = if (cropViewportPx > 0f) cropOffsetY / cropViewportPx else 0f,
                                        )
                                        if (token != null) {
                                            draftAvatar = token
                                            exitCrop()
                                            onSelectAvatar(token)
                                            onDismiss()
                                        } else {
                                            AppToastHelper.showToast(cropFailedMsg)
                                        }
                                    } finally {
                                        savingCrop = false
                                    }
                                }
                            }
                        } else {
                            onSelectAvatar(draftAvatar)
                            onDismiss()
                        }
                    },
                )
            },
        )

        DsMorphingContent(
            targetState = isCropping,
            modifier = Modifier.fillMaxWidth(),
            direction = { _, to -> if (to) 1 else -1 },
            label = "dot_avatar_picker_crop_route",
        ) { cropping ->
            val bmp = cropBitmap
            if (cropping && bmp != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = AgclioDesign.spacing.screenHorizontal,
                            vertical = AgclioDesign.spacing.md,
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                ) {
                    DotCircularPhotoCropper(
                        bitmap = bmp,
                        viewportDp = cropViewportDp,
                        viewportPx = cropViewportPx,
                        scale = cropScale,
                        offsetX = cropOffsetX,
                        offsetY = cropOffsetY,
                        onTransform = { nextScale, nextX, nextY ->
                            cropScale = nextScale
                            cropOffsetX = nextX
                            cropOffsetY = nextY
                        },
                    )
                    DsSectionFooter(text = stringResource(R.string.team_dot_avatar_picker_crop_hint))
                }
            } else {
                val isZh = (androidx.compose.ui.platform.LocalConfiguration.current.locales[0]?.language ?: Locale.getDefault().language).startsWith("zh")
                DsSheetScrollColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .dsSheetHeightCap(0.82f),
                    contentPadding = PaddingValues(
                        start = AgclioDesign.spacing.screenHorizontal,
                        end = AgclioDesign.spacing.screenHorizontal,
                        top = AgclioDesign.spacing.xs,
                        bottom = AgclioDesign.spacing.lg,
                    ),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md),
                ) {
                    // Live preview + gallery upload & reset controls
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                    ) {
                        TeamDotAvatarBadge(
                            avatarText = draftAvatar,
                            agentKind = agentKind,
                            size = 72.dp,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DsButton(
                                text = stringResource(R.string.team_dot_avatar_picker_upload),
                                leadingIcon = DsRoundedIcons.Image,
                                kind = DsButtonKind.SECONDARY,
                                size = DsButtonSize.COMPACT,
                                onClick = {
                                    photoPickerLauncher.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                    )
                                },
                            )
                            if (draftAvatar.isNotBlank()) {
                                DsButton(
                                    text = stringResource(R.string.team_dot_avatar_picker_reset),
                                    kind = DsButtonKind.TEXT,
                                    size = DsButtonSize.COMPACT,
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        draftAvatar = ""
                                        customTextDraft = ""
                                    },
                                )
                            }
                        }
                    }

                    DsAdaptiveSlidingSelector(
                        options = listOf(
                            DsSegmentOption(
                                DotAvatarPickerTab.NOTO_ANIMATED,
                                stringResource(R.string.team_dot_avatar_picker_tab_anim),
                            ),
                            DsSegmentOption(
                                DotAvatarPickerTab.NOTO_STATIC,
                                stringResource(R.string.team_dot_avatar_picker_tab_static),
                            ),
                            DsSegmentOption(
                                DotAvatarPickerTab.CUSTOM_TEXT,
                                stringResource(R.string.team_dot_avatar_picker_tab_text),
                            ),
                        ),
                        selected = activeTab,
                        onSelect = { activeTab = it },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    var catalogEntries by remember { mutableStateOf(TeamDotNotoAvatarCatalog.ENTRIES) }
                    val initialCp = remember(initialSpec) {
                        when (initialSpec) {
                            is DotAvatarSpec.NotoAnimated -> initialSpec.codepoint
                            is DotAvatarSpec.NotoStatic -> initialSpec.codepoint
                            else -> null
                        }
                    }
                    fun categoryFor(entries: List<NotoAvatarEntry>): NotoAvatarCategory? =
                        initialCp?.let { cp -> entries.firstOrNull {
                            TeamDotNotoAvatarCatalog.normalizeKey(it.codepoint) == TeamDotNotoAvatarCatalog.normalizeKey(cp)
                        }?.category }
                    var selectedCategory by remember(initialSpec) {
                        mutableStateOf(categoryFor(TeamDotNotoAvatarCatalog.ENTRIES) ?: NotoAvatarCategory.SMILEYS)
                    }
                    var categoryUserSelected by remember(initialSpec) { mutableStateOf(false) }
                    val gridState = rememberLazyGridState()
                    LaunchedEffect(initialSpec) {
                        TeamDotNotoAvatarCatalog.cachedCatalogEntries(context)?.let { cached ->
                            catalogEntries = cached
                            if (!categoryUserSelected) categoryFor(cached)?.let { selectedCategory = it }
                        }
                        val merged = TeamDotNotoAvatarCatalog.loadCatalogEntries(context)
                        catalogEntries = merged
                        if (!categoryUserSelected) categoryFor(merged)?.let { selectedCategory = it }
                    }
                    LaunchedEffect(selectedCategory, activeTab) {
                        gridState.scrollToItem(0)
                    }

                    when (activeTab) {
                        DotAvatarPickerTab.NOTO_ANIMATED,
                        DotAvatarPickerTab.NOTO_STATIC,
                        -> {
                            val animated = activeTab == DotAvatarPickerTab.NOTO_ANIMATED
                            val filteredEntries = remember(catalogEntries, selectedCategory) {
                                catalogEntries.filter { it.category == selectedCategory }
                            }
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
                            ) {
                                LazyRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                                ) {
                                    items(NotoAvatarCategory.entries, key = { it.name }) { cat ->
                                        val isSelected = selectedCategory == cat
                                        val chipLabel = stringResource(
                                            when (cat) {
                                                NotoAvatarCategory.SMILEYS -> R.string.team_dot_avatar_cat_smileys
                                                NotoAvatarCategory.HANDS -> R.string.team_dot_avatar_cat_hands
                                                NotoAvatarCategory.ANIMALS -> R.string.team_dot_avatar_cat_animals
                                                NotoAvatarCategory.NATURE -> R.string.team_dot_avatar_cat_nature
                                                NotoAvatarCategory.TOOLS -> R.string.team_dot_avatar_cat_tools
                                                NotoAvatarCategory.LIFESTYLE -> R.string.team_dot_avatar_cat_lifestyle
                                                NotoAvatarCategory.SYMBOLS -> R.string.team_dot_avatar_cat_symbols
                                            }
                                        )
                                        Row(
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(
                                                    if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                                                )
                                                .border(
                                                    width = if (isSelected) 1.dp else AgclioDesign.borders.hairline,
                                                    color = if (isSelected) MaterialTheme.colorScheme.primary
                                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                                    shape = CircleShape,
                                                )
                                                .clickable(role = Role.Tab) {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    categoryUserSelected = true
                                                    selectedCategory = cat
                                                }
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            TeamDotNotoAvatarImage(
                                                codepoint = cat.badgeCodepoint,
                                                animated = false,
                                                size = 16.dp,
                                            )
                                            Text(
                                                text = chipLabel,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                            )
                                        }
                                    }
                                }

                                var gridWaveSettled by remember(activeTab, selectedCategory, filteredEntries.isEmpty()) { mutableStateOf(false) }
                                LaunchedEffect(activeTab, selectedCategory, filteredEntries.isEmpty()) {
                                    delay((AppMotion.Durations.RADIAL_MAX_STAGGER_MS + 260).toLong())
                                    gridWaveSettled = true
                                }
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(4),
                                    state = gridState,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 240.dp, max = 360.dp),
                                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs),
                                ) {
                                    itemsIndexed(
                                        items = filteredEntries,
                                        key = { _, it -> "${animated}_${it.codepoint}" },
                                    ) { index, entry ->
                                        val animateCell = remember(activeTab, selectedCategory, entry.codepoint) {
                                            index < 16 && !gridWaveSettled
                                        }
                                        val token = if (animated) {
                                            DotAvatarSpec.notoAnimatedToken(entry.codepoint)
                                        } else {
                                            DotAvatarSpec.notoStaticToken(entry.codepoint)
                                        }
                                        val selected = TeamDotNotoAvatarCatalog.matchesAvatarToken(draftAvatar, token)
                                        val tileShape = RoundedCornerShape(AgclioDesign.radii.md)
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .dsRadialGridEnter(
                                                    index = index,
                                                    columns = 4,
                                                    totalCount = filteredEntries.size.coerceAtMost(16),
                                                    waveKey = activeTab to selectedCategory,
                                                    enabled = animateCell,
                                                )
                                                .clip(tileShape)
                                                .background(
                                                    if (selected) MaterialTheme.colorScheme.primaryContainer
                                                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                                                )
                                                .border(
                                                    width = if (selected) 1.5.dp else AgclioDesign.borders.hairline,
                                                    color = if (selected) MaterialTheme.colorScheme.primary
                                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                                    shape = tileShape,
                                                )
                                                .clickable(role = Role.RadioButton) {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    categoryUserSelected = true
                                                    draftAvatar = token
                                                }
                                                .padding(vertical = 10.dp, horizontal = 4.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(5.dp),
                                        ) {
                                            TeamDotAvatarBadge(
                                                avatarText = token,
                                                agentKind = null,
                                                size = 42.dp,
                                            )
                                            Text(
                                                text = if (isZh) entry.labelZh else entry.labelEn,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        DotAvatarPickerTab.CUSTOM_TEXT -> {
                            DsTextField(
                                value = customTextDraft,
                                onValueChange = { next ->
                                    val clean = completeDotAvatarSymbol(next)
                                    customTextDraft = clean
                                    draftAvatar = clean.trim()
                                },
                                label = stringResource(R.string.team_dot_identity_avatar_label),
                                placeholder = stringResource(R.string.team_dot_avatar_picker_text_hint),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(modifier = Modifier.height(AgclioDesign.spacing.sm))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DotCircularPhotoCropper(
    bitmap: Bitmap,
    viewportDp: androidx.compose.ui.unit.Dp,
    viewportPx: Float,
    scale: Float,
    offsetX: Float,
    offsetY: Float,
    onTransform: (scale: Float, offsetX: Float, offsetY: Float) -> Unit,
) {
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    val minSide = min(bitmap.width, bitmap.height).coerceAtLeast(1).toFloat()
    val baseScale = if (viewportPx > 0f) viewportPx / minSide else 1f
    val shape = RoundedCornerShape(AgclioDesign.radii.lg)
    val latestScale by rememberUpdatedState(scale)
    val latestOffsetX by rememberUpdatedState(offsetX)
    val latestOffsetY by rememberUpdatedState(offsetY)
    val latestOnTransform by rememberUpdatedState(onTransform)

    Box(
        modifier = Modifier
            .size(viewportDp)
            .clip(shape)
            .background(Color.Black)
            .pointerInput(bitmap, viewportPx) {
                detectTransformGestures { _, pan, zoom, _ ->
                    val nextScale = (latestScale * zoom).coerceIn(1f, 4f)
                    val totalScale = baseScale * nextScale
                    val maxX = ((bitmap.width * totalScale - viewportPx) / 2f).coerceAtLeast(0f)
                    val maxY = ((bitmap.height * totalScale - viewportPx) / 2f).coerceAtLeast(0f)
                    val nextX = (latestOffsetX + pan.x).coerceIn(-maxX, maxX)
                    val nextY = (latestOffsetY + pan.y).coerceIn(-maxY, maxY)
                    latestOnTransform(nextScale, nextX, nextY)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.Image(
            bitmap = imageBitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offsetX
                    translationY = offsetY
                },
        )
        Canvas(modifier = Modifier.fillMaxSize()) {
            val maskPath = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(0f, 0f, size.width, size.height))
                addOval(Rect(0f, 0f, size.width, size.height))
            }
            drawPath(path = maskPath, color = Color.Black.copy(alpha = 0.56f))
            drawCircle(
                color = Color.White.copy(alpha = 0.85f),
                radius = size.minDimension / 2f - 1.dp.toPx(),
                style = Stroke(width = 1.5.dp.toPx()),
            )
        }
    }
}
