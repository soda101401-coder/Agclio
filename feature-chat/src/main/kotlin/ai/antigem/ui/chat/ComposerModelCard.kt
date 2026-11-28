package ai.antigem.ui.chat

import ai.antigem.ui.designsystem.DsSlidingSelectorSize
import ai.antigem.ui.designsystem.DsRoundedIcons

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.graphicsLayer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppMotion
import ai.antigem.ui.designsystem.DsFloatingPopover
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSlidingSelectorStyle
import ai.antigem.ui.models.formatCleanCountdown
import ai.antigem.domain.model.quotaPercentText
import ai.antigem.ui.models.quotaLeftColor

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

internal data class ComposerOptionGroup(val title: String, val options: List<ComposerTierOption>)
internal data class ComposerDetail(val title: String, val value: String)

private enum class PopoverExit { DISMISS, OPEN_PICKER }

@Composable
internal fun ComposerModelCardPopover(
    currentModel: AiModel,
    composerWidth: Dp,
    quotaWindows: List<QuotaWindowUi>,
    quotaSections: List<Pair<String, List<QuotaWindowUi>>> = emptyList(),
    quotaLoading: Boolean = false,
    quotaError: String? = null,
    workModes: List<ComposerTierOption>,
    tierOptions: List<ComposerTierOption>,
    permissionOptions: List<ComposerPermissionOption>,
    permissionTitle: String? = null,
    additionalOptions: List<ComposerOptionGroup> = emptyList(),
    details: List<ComposerDetail> = emptyList(),
    onOpenFullPicker: () -> Unit,
    onDismiss: () -> Unit,
) {
    var exit by remember { mutableStateOf<PopoverExit?>(null) }
    val reducedMotion = AntiGemDesign.reducedMotion
    val visibility = remember { Animatable(if (reducedMotion) 1f else 0f) }
    val dismiss by rememberUpdatedState(onDismiss)
    val openFullPicker by rememberUpdatedState(onOpenFullPicker)

    LaunchedEffect(exit, reducedMotion) {
        val action = exit
        if (action == null) {
            if (reducedMotion) visibility.snapTo(1f)
            else visibility.animateTo(1f, AppMotion.popoverReveal(open = true))
        } else {
            if (!reducedMotion) {
                visibility.animateTo(0f, AppMotion.popoverReveal(open = false))
            }
            dismiss()
            if (action == PopoverExit.OPEN_PICKER) openFullPicker()
        }
    }
    Dialog(
        onDismissRequest = {
            if (exit == null) {
                exit = PopoverExit.DISMISS
            }
        },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        ai.antigem.ui.designsystem.ApplyPlainPopoverWindow(
            gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL,
            yOffsetDp = 74.dp,
            matchParentWidth = true
        )
        // The measured composer surface is the source of truth for the card width.
        Box(
            modifier = Modifier.fillMaxWidth()
                .graphicsLayer {
                    val progress = visibility.value
                    alpha = progress
                    translationY = if (reducedMotion) 0f else AppMotion.PopoverRevealOffsetDp.dp.toPx() * (1f - progress)
                }
                // Keep the Compose shadow inside the same animated layer as the card.
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            DsFloatingPopover(
                modifier = Modifier.width(composerWidth),
                contentPadding = PaddingValues(0.dp),
                cornerRadius = AntiGemDesign.radii.composer,
                backdrop = true
            ) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    val sections = quotaSections.ifEmpty {
                        if (quotaWindows.isEmpty()) emptyList() else listOf("" to quotaWindows)
                    }
                    if (sections.isNotEmpty() || quotaLoading || !quotaError.isNullOrBlank()) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            sections.forEach { (title, windows) ->
                                if (title.isNotBlank()) {
                                    Text(title, style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                windows.chunked(2).forEach { pair ->
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        pair.forEach { CompactQuotaMeter(it, Modifier.weight(1f)) }
                                    }
                                }
                            }
                            if (quotaLoading || !quotaError.isNullOrBlank()) {
                                Text(
                                    if (quotaLoading) "正在更新额度…" else quotaError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (quotaLoading) MaterialTheme.colorScheme.onSurfaceVariant
                                        else MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp)
                            .clip(RoundedCornerShape(14.dp)).clickable(enabled = exit == null, role = Role.Button) {
                                exit = PopoverExit.OPEN_PICKER
                            }.heightIn(min = 48.dp).padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ModelBrandLogo(
                            modelId = currentModel.id, displayName = currentModel.displayName, family = currentModel.family,
                            size = 30.dp, tone = BrandLogoTone.BrandColor
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                stringResource(R.string.chat_controls_current_model),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                currentModel.displayName,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis
                            )
                        }
                        Box(
                            Modifier.size(30.dp).clip(CircleShape)
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(DsRoundedIcons.Right, null, tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp))
                        }
                    }
                    if (workModes.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ControlOptions(Icons.Outlined.Lightbulb, stringResource(R.string.chat_controls_work_mode), workModes, track = true)
                    }
                    if (tierOptions.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ControlOptions(Icons.Outlined.Psychology, "推理档位", tierOptions, track = false)
                    }
                    additionalOptions.filter { it.options.isNotEmpty() }.forEach { group ->
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ControlOptions(Icons.Outlined.Psychology, group.title, group.options, track = true)
                    }
                    if (permissionOptions.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        ControlOptions(
                            icon = DsRoundedIcons.Security,
                            title = permissionTitle?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.chat_controls_permission),
                            options = permissionOptions.map { option ->
                                ComposerTierOption(option.id, option.label, option.selected, option.onSelect)
                            },
                            track = false,
                            compactPermissionLabels = true
                        )
                    }
                    if (details.isNotEmpty()) {
                        DsHairlineDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
                        details.forEach { detail ->
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(detail.title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Text(detail.value, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlOptions(
    icon: ImageVector,
    title: String,
    options: List<ComposerTierOption>,
    track: Boolean,
    compactPermissionLabels: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val optionStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        val compactWidth = if (track && options.size <= 3) {
            val textWidth = options.sumOf { option ->
                textMeasurer.measure(
                    AnnotatedString(option.label), style = optionStyle, maxLines = 1, softWrap = false
                ).size.width
            }
            maxOf(144.dp, with(density) { textWidth.toDp() } + 12.dp * options.size + 8.dp)
        } else 0.dp
        // Keep simple work modes inline; larger or longer model-specific sets get a full-width track.
        val titleWidth = with(density) {
            textMeasurer.measure(AnnotatedString(title), style = MaterialTheme.typography.titleMedium,
                maxLines = 1, softWrap = false).size.width.toDp()
        } + 28.dp
        // Inline rows reserve only the measured heading width, then fill the remaining space
        // with the selector. Long labels or larger accessibility fonts use two rows instead.
        val compact = compactWidth > 0.dp && maxWidth >= compactWidth + titleWidth + 26.dp && density.fontScale <= 1.3f
        val label: @Composable () -> Unit = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
        }
        if (compact) {
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                label()
                ControlSelector(options, Modifier.weight(1f), compactPermissionLabels)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.padding(horizontal = 8.dp)) { label() }
                ControlSelector(options, Modifier.fillMaxWidth().padding(horizontal = 4.dp), compactPermissionLabels)
            }
        }
    }
}

@Composable
private fun ControlSelector(
    options: List<ComposerTierOption>,
    modifier: Modifier,
    compactPermissionLabels: Boolean = false
) {
    if (options.isEmpty()) return
    val selectedId = options.firstOrNull { it.selected }?.id
    val shortLabels = options.map { option ->
        if (compactPermissionLabels) compactPermissionLabel(option.label) else option.label
    }
    // If abbreviated labels collide, preserve their original, distinguishable labels.
    val labels = if (shortLabels.distinct().size == shortLabels.size) shortLabels else options.map { it.label }
    val segmentOptions = remember(options, labels) {
        options.mapIndexed { index, option ->
            DsSegmentOption(value = option.id, label = labels[index], contentDescription = option.label)
        }
    }
    val textStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val inset = DsSlidingSelectorSize.Compact.inset
        val spacing = 1.dp
        val textWidths = labels.map { label ->
            textMeasurer.measure(
                text = AnnotatedString(label), style = textStyle, maxLines = 1, softWrap = false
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
        val widthsById = options.mapIndexed { index, option -> option.id to widths[index] }.toMap()
        DsSlidingSelector(
            options = segmentOptions,
            selected = selectedId.orEmpty(),
            onSelect = { id ->
                options.firstOrNull { it.id == id }?.let { option ->
                    if (!option.selected) option.onSelect()
                }
            },
            modifier = if (scroll) Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()) else Modifier.fillMaxWidth(),
            style = DsSlidingSelectorStyle.HighContrast,
            containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
            equalWidth = false,
            size = DsSlidingSelectorSize.Compact,
            itemSpacing = spacing,
            itemContentPadding = PaddingValues(vertical = DsSlidingSelectorSize.Compact.verticalPadding),
            textStyle = textStyle
        ) { option, _, contentColor ->
            Box(
                modifier = Modifier.width(with(density) { widthsById.getValue(option.value).toDp() }),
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

private fun compactPermissionLabel(label: String): String = when (label) {
    "手动确认" -> "手动"
    "自动执行" -> "自动"
    "默认权限" -> "默认"
    "计划模式" -> "计划"
    else -> label
}

@Composable
private fun CompactQuotaMeter(
    window: QuotaWindowUi,
    modifier: Modifier = Modifier
) {
    val pct = quotaPercentText(window.remaining, window.oneDecimal)
    val barColor = quotaLeftColor(window.remaining)
    val resetText = remember(window.resetIso, window.countdown) {
        formatCleanCountdown(window.resetIso, window.countdown)
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp)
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
                text = pct,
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
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
