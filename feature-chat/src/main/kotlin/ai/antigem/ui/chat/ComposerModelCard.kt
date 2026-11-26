package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.graphicsLayer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.domain.model.QuotaWindowUi
import ai.antigem.domain.model.AiModel
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.ModelBrandLogo
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.theme.QuotaAmber
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import ai.antigem.ui.models.formatCleanCountdown
import kotlin.math.roundToInt

internal data class ComposerTierOption(
    val id: String,
    val label: String,
    val selected: Boolean,
    val onSelect: () -> Unit,
)

internal data class ComposerPermissionOption(
    val id: String,
    val label: String,
    val selected: Boolean,
    val onSelect: () -> Unit,
)

private enum class PopoverExit { DISMISS, OPEN_PICKER }

@Composable
internal fun ComposerModelCardPopover(
    currentModel: AiModel,
    quotaWindows: List<QuotaWindowUi>,
    workModes: List<ComposerTierOption>,
    tierOptions: List<ComposerTierOption>,
    permissionOptions: List<ComposerPermissionOption>,
    onRefresh: (() -> Unit)? = null,
    onOpenFullPicker: () -> Unit,
    onDismiss: () -> Unit,
) {
    var showingPermissions by remember { mutableStateOf(false) }
    var exit by remember { mutableStateOf<PopoverExit?>(null) }
    val reducedMotion = AntiGemDesign.reducedMotion
    val visibility = remember { Animatable(if (reducedMotion) 1f else 0f) }
    val dismiss by rememberUpdatedState(onDismiss)
    val openFullPicker by rememberUpdatedState(onOpenFullPicker)

    LaunchedEffect(exit, reducedMotion) {
        val action = exit
        if (action == null) {
            if (reducedMotion) visibility.snapTo(1f)
            else visibility.animateTo(1f, AppMotion.standardTween(AppMotion.Durations.FAST))
        } else {
            if (!reducedMotion) {
                visibility.animateTo(0f, tween(durationMillis = 95, easing = AppMotion.Easings.Standard))
            }
            dismiss()
            if (action == PopoverExit.OPEN_PICKER) openFullPicker()
        }
    }
    Dialog(
        onDismissRequest = {
            if (exit == null) {
                if (showingPermissions) showingPermissions = false else exit = PopoverExit.DISMISS
            }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val offset = with(LocalDensity.current) { 82.dp.roundToPx() }
        DisposableEffect(window, offset) {
            window?.apply {
                setDimAmount(0f)
                setWindowAnimations(0)
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                setLayout(
                    android.view.WindowManager.LayoutParams.MATCH_PARENT,
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT
                )
                setGravity(android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL)
                attributes = attributes.apply { y = offset }
            }
            onDispose { }
        }
        // Full-width dialog constraints on phones; keep the card bounded and centered on wider screens.
        Box(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            DsFloatingPopover(
                modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth()
                    .graphicsLayer {
                        val progress = visibility.value
                        alpha = progress
                        translationY = if (reducedMotion) 0f else 8.dp.toPx() * (1f - progress)
                    },
                contentPadding = PaddingValues(0.dp),
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 12.dp)
                ) {
                    if (showingPermissions) {
                        SubChoicePopoverPage(
                            title = stringResource(R.string.chat_controls_permission),
                            options = permissionOptions.map { Triple(it.id, it.label, it.selected) },
                            onBack = { showingPermissions = false },
                            onSelect = { id ->
                                permissionOptions.firstOrNull { it.id == id }?.onSelect?.invoke()
                                showingPermissions = false
                            }
                        )
                    } else {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp).clip(RoundedCornerShape(14.dp)).clickable {
                                if (exit == null) exit = PopoverExit.OPEN_PICKER
                            }.heightIn(min = 48.dp).padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            ModelBrandLogo(
                                modelId = currentModel.id, displayName = currentModel.displayName, family = currentModel.family,
                                size = 28.dp, tone = BrandLogoTone.BrandColor
                            )
                            Text(
                                currentModel.displayName, modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis
                            )
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }

                        if (quotaWindows.isNotEmpty()) {
                            DsHairlineDivider()
                            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                quotaWindows.take(2).forEach { CompactQuotaMeter(it, Modifier.weight(1f)) }
                                if (onRefresh != null) IconButton(onClick = onRefresh, modifier = Modifier.size(40.dp)) {
                                    Icon(Icons.Rounded.Refresh, "刷新额度", Modifier.size(18.dp))
                                }
                            }
                        }
                        if (workModes.isNotEmpty()) {
                            DsHairlineDivider()
                            ControlOptions(Icons.Outlined.Lightbulb, stringResource(R.string.chat_controls_work_mode), workModes, track = true)
                        }
                        if (tierOptions.isNotEmpty()) {
                            DsHairlineDivider()
                            ControlOptions(Icons.Outlined.Psychology, "推理档位", tierOptions, track = false)
                        }
                        if (permissionOptions.isNotEmpty()) {
                            DsHairlineDivider()
                            FooterNavigationRow(Icons.Outlined.Shield, stringResource(R.string.chat_controls_permission),
                                permissionOptions.firstOrNull { it.selected }?.label ?: "默认",
                                onClick = { showingPermissions = true })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlOptions(icon: ImageVector, title: String, options: List<ComposerTierOption>, track: Boolean) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = if (track) 8.dp else 10.dp)) {
        val compact = track && maxWidth >= 276.dp && LocalDensity.current.fontScale <= 1.3f
        val label: @Composable () -> Unit = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
        }
        if (compact) {
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { label() }
                ControlSelector(options, Modifier.width(144.dp))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.padding(horizontal = 8.dp)) { label() }
                ControlSelector(options, Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ControlSelector(options: List<ComposerTierOption>, modifier: Modifier) {
    if (options.isEmpty()) return
    val segmentOptions = remember(options) {
        options.mapIndexed { index, option -> DsSegmentOption(value = index, label = option.label) }
    }
    val selectedIndex = options.indexOfFirst { it.selected }
    val textStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val inset = 3.dp
        val spacing = 2.dp
        val textWidths = options.map { option ->
            textMeasurer.measure(
                text = AnnotatedString(option.label), style = textStyle, maxLines = 1, softWrap = false
            ).size.width
        }
        // Allocate in pixels so measured labels, rounded padding and segment widths fit exactly.
        val available = with(density) {
            (constraints.maxWidth - 2 * inset.roundToPx() -
                spacing.roundToPx() * (options.size - 1)).coerceAtLeast(0)
        }
        val minPadding = with(density) { 5.dp.roundToPx() * 2 }
        val minWidths = textWidths.map { it + minPadding }
        val scroll = minWidths.sum() > available
        val equalWidth = !scroll && (minWidths.maxOrNull() ?: 0) <= available / options.size
        val widths = if (scroll) {
            // Small-screen / large-font fallback: preserve full text and a single row.
            val scrollPadding = with(density) { 8.dp.roundToPx() * 2 }
            textWidths.map { it + scrollPadding }
        } else {
            val baseWidths = if (equalWidth) List(options.size) { 0 } else minWidths
            val remaining = available - baseWidths.sum()
            baseWidths.mapIndexed { index, base ->
                base + remaining / options.size + if (index < remaining % options.size) 1 else 0
            }
        }
        DsSlidingSelector(
            options = segmentOptions,
            selected = selectedIndex,
            onSelect = { index ->
                options.getOrNull(index)?.let { option ->
                    if (!option.selected) option.onSelect()
                }
            },
            modifier = if (scroll) Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()) else Modifier.fillMaxWidth(),
            style = DsSlidingSelectorStyle.HighContrast,
            equalWidth = false,
            contentPadding = PaddingValues(inset),
            itemSpacing = spacing,
            itemContentPadding = PaddingValues(vertical = 6.dp),
            minItemHeight = 36.dp,
            textStyle = textStyle
        ) { option, _, contentColor ->
            Box(
                modifier = Modifier.width(with(density) { widths[option.value].toDp() }),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = option.label,
                    style = textStyle,
                    color = contentColor,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

@Composable
private fun SubChoicePopoverPage(
    title: String,
    options: List<Triple<String, String, Boolean>>,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.size(34.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = title,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
        DsHairlineDivider()
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            options.forEach { (id, label, selected) ->
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onSelect(id) },
                    shape = RoundedCornerShape(14.dp),
                    color = if (selected) dsSoftSelectedFill() else Color.Transparent
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = label,
                            fontSize = 15.5.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        if (selected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FooterNavigationRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    value: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = title,
            fontSize = 15.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            fontSize = 14.5.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.width(4.dp))
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun CompactQuotaMeter(
    window: QuotaWindowUi,
    modifier: Modifier = Modifier
) {
    val pct = (window.remaining * 100f).roundToInt().coerceIn(0, 100)
    val barColor = when {
        window.remaining > 0.5f -> QuotaGreen
        window.remaining > 0.2f -> QuotaAmber
        else -> QuotaRed
    }
    val resetText = remember(window.resetIso, window.countdown) {
        formatCleanCountdown(window.resetIso, window.countdown)
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = window.label,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 1
            )
            Text(
                text = "$pct%",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = barColor
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(window.remaining.coerceIn(0f, 1f))
                    .clip(CircleShape)
                    .background(barColor)
            )
        }
        if (resetText.isNotBlank()) {
            Text(
                text = resetText,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
