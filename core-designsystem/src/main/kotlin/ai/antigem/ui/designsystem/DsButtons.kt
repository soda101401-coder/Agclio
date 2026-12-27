package ai.antigem.ui.designsystem

import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.ThemeTokens
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import ai.antigem.theme.LocalReducedMotion
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.zIndex
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// OUTLINE retains its existing call-site contract as a secondary filled action.
enum class DsButtonKind { PRIMARY, SECONDARY, OUTLINE, TEXT, DANGER }

/** Orthogonal button geometry: STANDARD (48dp) for primary/dialog rows, COMPACT (36dp) for inline/card rows. */
enum class DsButtonSize { STANDARD, COMPACT }

/** Neutral opaque tonal fills, independent of the selected accent color. */
internal fun dsTonalActionFill(surface: Color, foreground: Color, lightweight: Boolean): Color =
    foreground.copy(alpha = if (lightweight) 0.07f else 0.14f).compositeOver(surface)

/** Contrast against a known, opaque painted surface. Transparent surfaces require their actual host. */
fun dsReadableForeground(fill: Color, preferred: Color, minimum: Float = 4.5f): Color {
    if (fill.alpha < 1f) return preferred
    if (ThemeTokens.contrast(fill, preferred.compositeOver(fill)) >= minimum) return preferred
    val themed = ThemeTokens.on(fill)
    return if (ThemeTokens.contrast(fill, themed) >= minimum) themed else Color.Black
}

/** Disabled fills remain distinguishable without fading the label twice into an unknown background. */
internal fun dsDisabledActionFill(fill: Color, surface: Color, strength: Float): Color =
    if (fill.alpha == 1f && surface.alpha == 1f) fill.copy(alpha = strength).compositeOver(surface)
    else fill.copy(alpha = fill.alpha * strength)

/**
 * Muted yet legible foreground for disabled buttons: preserves monochrome white/black polarity
 * without snapping back to 100% full-strength ink on mid-tone disabled fills.
 */
internal fun dsDisabledActionForeground(fill: Color, preferred: Color, minimum: Float = 3.0f): Color {
    if (fill.alpha < 1f) return preferred.copy(alpha = preferred.alpha * 0.50f)
    val base = dsReadableForeground(fill, preferred, minimum = 4.5f)
    for (mute in floatArrayOf(0.45f, 0.36f, 0.28f, 0.18f, 0.08f, 0f)) {
        val candidate = lerp(base, fill, mute)
        if (ThemeTokens.contrast(fill, candidate) >= minimum) return candidate
    }
    return base
}

// Rendering and adaptive action-group measurement share the same visual defaults.
@Composable
private fun buttonLabelStyle(kind: DsButtonKind, compact: Boolean) = MaterialTheme.typography.labelLarge.copy(
    fontSize = if (compact) 13.sp else 14.sp,
    fontWeight = if (kind == DsButtonKind.TEXT) FontWeight.Medium else FontWeight.SemiBold
)

@Composable
private fun buttonHorizontalPadding(compact: Boolean): Dp =
    if (compact) AgclioDesign.spacing.md
    else AgclioDesign.spacing.lg + AgclioDesign.spacing.xxs

/** Loading suppresses repeat submissions. [inputEnabled] gates transient surface input, not colors. */
@Composable
fun DsButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: DsButtonKind = DsButtonKind.PRIMARY,
    enabled: Boolean = true,
    loading: Boolean = false,
    leadingIcon: ImageVector? = null,
    containerColor: Color? = null,
    contentColor: Color? = null,
    minHeight: Dp? = null,
    leadingContent: (@Composable () -> Unit)? = null,
    size: DsButtonSize? = null,
    inputEnabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val compact = when (size) {
        DsButtonSize.COMPACT -> true
        DsButtonSize.STANDARD -> false
        null -> kind == DsButtonKind.TEXT
    }
    val resolvedMinHeight = minHeight ?: if (compact) 36.dp else AgclioDesign.sizes.touchTarget
    val hostSurface = dsCurrentSurfaceColor()
    val base = containerColor ?: when (kind) {
        DsButtonKind.PRIMARY -> dsHighContrastFill()
        DsButtonKind.SECONDARY, DsButtonKind.OUTLINE ->
            dsTonalActionFill(hostSurface, scheme.onSurface, lightweight = false)
        DsButtonKind.TEXT ->
            dsTonalActionFill(hostSurface, scheme.onSurface, lightweight = true)
        DsButtonKind.DANGER -> scheme.error
    }
    val preferredForeground = contentColor ?: when (kind) {
        DsButtonKind.PRIMARY -> dsOnHighContrastFill()
        DsButtonKind.DANGER -> scheme.onError
        DsButtonKind.TEXT -> scheme.onSurfaceVariant
        else -> scheme.onSurface
    }
    val paintedFill = if (enabled) base else dsDisabledActionFill(base, hostSurface, AgclioDesign.alpha.disabled)
    val tint = if (enabled) dsReadableForeground(paintedFill, preferredForeground)
        else dsDisabledActionForeground(paintedFill, preferredForeground, minimum = 3f)
    val interaction = remember { MutableInteractionSource() }
    val padding = buttonHorizontalPadding(compact)
    val clickableEnabled = enabled && inputEnabled && !loading
    val tactileEnabled = clickableEnabled && !LocalReducedMotion.current && paintedFill.alpha > 0.01f
    val tactile = rememberDsTactileState(DsTactilePreset.BUTTON)
    Box(
        modifier = modifier
            .heightIn(min = resolvedMinHeight)
            .zIndex(if (tactileEnabled && tactile.isActive) 1f else 0f)
            .then(if (!tactileEnabled) Modifier.dsOpacityPressFeedback(enabled = clickableEnabled) else Modifier)
            .dsTactilePointer(tactile, enabled = tactileEnabled),
        contentAlignment = Alignment.Center,
        propagateMinConstraints = true,
    ) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .dsTactileShell(tactile, CircleShape, enabled = tactileEnabled)
                .background(paintedFill, CircleShape)
                .dsButtonInnerBevel(
                    shape = CircleShape,
                    fillColor = paintedFill,
                    enabled = enabled && kind != DsButtonKind.TEXT && paintedFill.alpha > 0.01f,
                )
        )
        CompositionLocalProvider(LocalContentColor provides tint) {
            Row(
                Modifier
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = interaction,
                        indication = null,
                        enabled = clickableEnabled,
                        role = Role.Button,
                        onClick = onClick
                    )
                    .dsTactileContent(tactile, enabled = tactileEnabled)
                    .padding(horizontal = padding, vertical = if (compact) AgclioDesign.spacing.xs else AgclioDesign.spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (loading) {
                    DsActivityIndicator(diameter = 14.dp, color = tint)
                } else if (leadingContent != null) {
                    leadingContent()
                } else if (leadingIcon != null) {
                    Icon(leadingIcon, null, Modifier.size(AgclioDesign.iconSizes.sm), tint)
                }
                Text(text, style = buttonLabelStyle(kind, compact),
                    color = tint, textAlign = TextAlign.Center)
            }
        }
    }
}

/** An action keeps its actual business callback, priority, and optional icon. */
data class DsAction(
    val label: String,
    val onClick: () -> Unit,
    val kind: DsButtonKind = DsButtonKind.SECONDARY,
    val enabled: Boolean = true,
    val loading: Boolean = false,
    val leadingIcon: ImageVector? = null
)

/** Equal-width buttons when every label fits; otherwise a full-width vertical group. */
@Composable
fun DsActionGroup(
    actions: List<DsAction>,
    modifier: Modifier = Modifier,
    size: DsButtonSize = DsButtonSize.STANDARD,
    inputEnabled: Boolean = true,
) {
    if (actions.isEmpty()) return
    val gap = AgclioDesign.spacing.sm
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val compact = size == DsButtonSize.COMPACT
    val needed = actions.maxOf { action ->
        val style = buttonLabelStyle(action.kind, compact)
        val padding = buttonHorizontalPadding(compact) * 2
        val iconAllowance = if (action.loading || action.leadingIcon != null)
            AgclioDesign.iconSizes.sm + AgclioDesign.spacing.xs else 0.dp
        measurer.measure(action.label, style = style, maxLines = 1, softWrap = false).size.width +
            with(density) { (padding + iconAllowance + 1.dp).roundToPx() }
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val horizontal = with(density) { ((maxWidth - gap * (actions.size - 1)) / actions.size).roundToPx() } >= needed
        val actionButton: @Composable (DsAction, Modifier) -> Unit = { action, m ->
            DsButton(action.label, action.onClick, m, action.kind,
                enabled = action.enabled, loading = action.loading, leadingIcon = action.leadingIcon,
                size = size, inputEnabled = inputEnabled)
        }
        if (horizontal) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalAlignment = Alignment.CenterVertically
            ) {
                actions.forEach { actionButton(it, Modifier.weight(1f)) }
            }
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
                actions.forEach { actionButton(it, Modifier.fillMaxWidth()) }
            }
        }
    }
}

/** Equal-priority adjacent actions share one neutral capsule, without selection semantics. */
@Composable
fun dsJoinedActionPairMinWidth(first: DsAction, second: DsAction): Dp {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val style = buttonLabelStyle(DsButtonKind.SECONDARY, compact = true)
    val padding = buttonHorizontalPadding(compact = true) * 2
    val minimum = listOf(first, second).maxOf { action ->
        val textWidth = with(density) {
            measurer.measure(action.label, style = style, maxLines = 1, softWrap = false).size.width.toDp()
        }
        val iconWidth = if (action.loading || action.leadingIcon != null)
            AgclioDesign.iconSizes.sm + AgclioDesign.spacing.xs else 0.dp
        (textWidth + padding + iconWidth + 1.dp).coerceAtLeast(AgclioDesign.sizes.touchTarget)
    }
    return minimum * 2 + AgclioDesign.borders.hairline
}

@Composable
fun DsJoinedActionPair(first: DsAction, second: DsAction, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val actions = listOf(first, second).map { it.copy(kind = DsButtonKind.SECONDARY) }
    val width = dsJoinedActionPairMinWidth(first, second)
    val fill = dsTonalActionFill(dsGroupedCardColor(), colors.onSurface, lightweight = true)
    val foreground = dsReadableForeground(fill, colors.onSurface)
    val disabledForeground = dsReadableForeground(fill, colors.onSurfaceVariant.copy(alpha = AgclioDesign.alpha.disabled), 3f)
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        if (maxWidth >= width) {
            Row(
                Modifier
                    .width(width)
                    .clip(CircleShape)
                    .background(fill)
                    .dsButtonInnerBevel(shape = CircleShape, fillColor = fill, enabled = first.enabled || second.enabled),
                verticalAlignment = Alignment.CenterVertically
            ) {
                actions.forEachIndexed { index, action ->
                    if (index != 0) Box(
                        Modifier.width(AgclioDesign.borders.hairline).height(18.dp)
                            .background(foreground.copy(alpha = 0.18f))
                    )
                    DsButton(
                        action.label, action.onClick, Modifier.weight(1f),
                        kind = DsButtonKind.SECONDARY, enabled = action.enabled,
                        loading = action.loading, leadingIcon = action.leadingIcon,
                        containerColor = Color.Transparent,
                        contentColor = if (action.enabled) foreground else disabledForeground,
                        minHeight = 44.dp, size = DsButtonSize.COMPACT
                    )
                }
            }
        } else {
            // Respect large accessibility fonts: allow the existing action group to stack.
            DsActionGroup(actions, size = DsButtonSize.COMPACT)
        }
    }
}

/** Confirmation and approval actions share the same width and accessibility fallback. */
@Composable
fun DsActionPair(
    secondaryLabel: String,
    primaryLabel: String,
    onSecondary: () -> Unit,
    onPrimary: () -> Unit,
    modifier: Modifier = Modifier,
    primaryEnabled: Boolean = true,
    secondaryEnabled: Boolean = true,
    destructive: Boolean = false,
    primaryLoading: Boolean = false
) {
    DsActionGroup(
        actions = listOf(
            DsAction(secondaryLabel, onSecondary, enabled = secondaryEnabled),
            DsAction(primaryLabel, onPrimary, if (destructive) DsButtonKind.DANGER else DsButtonKind.PRIMARY,
                enabled = primaryEnabled, loading = primaryLoading)
        ),
        modifier = modifier
    )
}
