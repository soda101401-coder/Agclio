package com.agclio.ui.designsystem

import androidx.compose.runtime.CompositionLocalProvider
import com.agclio.theme.AppMotion
import com.agclio.theme.LocalReducedMotion
import com.agclio.theme.PopupMotionStyle
import com.agclio.theme.ThemeManager
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.remember
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.agclio.theme.AgclioDesign
import com.agclio.theme.isAppInDarkTheme
import com.agclio.theme.LocalDarkWorkspaceUi

/** 悬浮圆形图标按钮（44dp，用于聊天首页顶栏、极简操作入口）。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DsCircleIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = AgclioDesign.sizes.topBarCircleButton,
    iconSize: Dp = 20.dp,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    @Suppress("UNUSED_PARAMETER") shadowElevation: Dp = 0.dp,
    border: BorderStroke? = null,
    onLongClick: (() -> Unit)? = null,
    longClickLabel: String? = null,
    separatedSurface: Boolean = false,
    animatePress: Boolean = true,
    /** Optional smaller painted circle, retaining [size] as the inline button's touch target. */
    visualSize: Dp = size,
) {
    val foreground = dsReadableForeground(containerColor, contentColor, 3f)
    val glass = separatedSurface && dsMaterialHasBackdrop() && containerColor.alpha > 0f
    val isDark = isAppInDarkTheme()
    val fill = if (separatedSurface) dsMaterialCardColor(containerColor) else containerColor
    val surfaceColor = if (glass) Color.Transparent else fill
    val useLiquidCapsulePress = separatedSurface && containerColor.alpha > 0f
    val chromeMod = Modifier.dsFloatingSurfaceChrome(
        shape = CircleShape,
        isDark = isDark,
        backdropBase = if (useLiquidCapsulePress) containerColor else null,
        pressedScale = if (animatePress) 1.10f else 1f,
        elevationEnabled = useLiquidCapsulePress,
        rimEnabled = useLiquidCapsulePress, continuousControlRim = true,
    )
    val interaction = remember { MutableInteractionSource() }
    val reducedMotion = LocalReducedMotion.current
    val tactileCapsule = useLiquidCapsulePress && !(glass && dsMaterialHandlesOwnPress()) && animatePress && !reducedMotion
    val circleTactilePreset = if (ThemeManager.popupMotionStyle == PopupMotionStyle.JELLY) {
        DsTactilePreset.JELLY_CARD
    } else {
        DsTactilePreset.CAPSULE
    }
    val tactileState = rememberDsTactileState(circleTactilePreset)
    val opacityPressMod = if (!useLiquidCapsulePress && animatePress) {
        Modifier.dsOpacityPressFeedback(enabled = true)
    } else {
        Modifier
    }
    val clickMod = if (onLongClick != null) {
        Modifier.combinedClickable(
            interactionSource = interaction,
            indication = null,
            role = Role.Button,
            onClick = onClick,
            onLongClick = onLongClick,
            onLongClickLabel = longClickLabel,
        )
    } else {
        Modifier.clickable(
            interactionSource = interaction,
            indication = null,
            role = Role.Button,
            onClick = onClick,
        )
    }
    if (tactileCapsule) {
        Box(
            modifier = modifier
                .size(size)
                .zIndex(if (tactileState.isActive) 1f else 0f)
                .dsTactilePointer(tactileState, enabled = true),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = CircleShape,
                color = surfaceColor,
                shadowElevation = 0.dp,
                border = null,
                modifier = Modifier
                    .matchParentSize()
                    .dsTactileShell(tactileState, CircleShape, enabled = true)
                    .then(chromeMod),
                content = {},
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .then(clickMod)
                    .dsTactileContent(tactileState, enabled = true),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = foreground,
                    modifier = Modifier.size(iconSize),
                )
            }
        }
        return
    }
    if (!separatedSurface && visualSize < size) {
        Box(
            modifier = modifier.size(size).then(opacityPressMod).then(clickMod),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = CircleShape,
                color = surfaceColor,
                shadowElevation = 0.dp,
                border = border,
                modifier = Modifier.size(visualSize).then(chromeMod),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = contentDescription,
                        tint = foreground,
                        modifier = Modifier.size(iconSize),
                    )
                }
            }
        }
        return
    }
    Surface(
        shape = CircleShape,
        color = surfaceColor,
        shadowElevation = 0.dp,
        border = if (useLiquidCapsulePress) null else border,
        modifier = modifier.size(size).then(opacityPressMod).then(chromeMod)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(clickMod),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = foreground,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

/** 高对比度胶囊主按钮（浅色黑底白字，深色白底黑字，用于保存、升级、确认等主要操作）。 */
@Composable
fun DsPrimaryPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    containerColor: Color = dsHighContrastFill(),
    contentColor: Color = dsOnHighContrastFill()
) {
    DsButton(
        text = text, onClick = onClick, modifier = modifier, enabled = enabled,
        leadingIcon = leadingIcon, containerColor = containerColor, contentColor = contentColor,
        minHeight = AgclioDesign.sizes.primaryPillHeight
    )
}

/**
 * 悬浮实底容器。用作操作弹层时，[frosted] 接入胶囊磨砂材质。
 */
@Composable
fun DsSolidFloatingSurface(
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    border: BorderStroke? = null,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    frosted: Boolean = false,
    content: @Composable () -> Unit
) {
    val isDark = isAppInDarkTheme()
    val base = dsElevatedFloatingSurfaceColor().copy(alpha = 1f)
    val backdrop = if (frosted) dsFrostedCardBackdrop() else null
    val jellyOwnsShadow = LocalJellyOwnsPopoverShadow.current
    val bodyOnly = LocalFluidPopupBody.current == true
    val surfaceModifier = if (bodyOnly) {
        modifier
    } else {
        modifier.dsFloatingSurfaceChrome(
            shape = shape,
            isDark = isDark,
            rimEnabled = backdrop == null,
            elevationEnabled = !jellyOwnsShadow,
        ).dsFrostedSurface(
            backdrop = backdrop,
            shape = shape,
            base = dsExpandedSurfaceColor(base = base, isDark = isDark),
            isDark = isDark,
            fallback = base,
        )
    }
    Surface(
        modifier = surfaceModifier.dsBorder(if (bodyOnly) null else border, shape),
        shape = shape,
        color = if (bodyOnly || backdrop != null) Color.Transparent else base,
        contentColor = contentColor,
        shadowElevation = AgclioDesign.elevation.flat,
        tonalElevation = 0.dp,
        border = null,
        content = content
    )
}

/**
 * 锚定悬浮菜单容器（24dp 圆角 + 独立表面 + 轻量阴影）。
 * 磨砂和玻璃档共用胶囊的磨砂背板与主题薄纱。[opaque] 控制缺少背板时的实底回退。
 */
@Composable
fun DsFloatingPopover(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(8.dp),
    containerColor: Color? = null,
    cornerRadius: Dp = AgclioDesign.radii.popover,
    shadowElevation: Dp? = null,
    backdrop: Boolean = false,
    animateSizeChanges: Boolean = false,
    opaque: Boolean = false,
    elasticPress: Boolean = true,
    scrollForSlideSelection: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val isDark = isAppInDarkTheme()
    val shape = DsSquircleShape(cornerRadius)
    val base = containerColor ?: dsElevatedFloatingSurfaceColor()
    val fixedDark = LocalDarkWorkspaceUi.current
    val frostedBackdrop = if (backdrop && !opaque && base.alpha > 0f) dsFrostedCardBackdrop() else null
    val materialColor = if (fixedDark || opaque || !backdrop || frostedBackdrop == null) {
        base.copy(alpha = 1f)
    } else {
        dsExpandedSurfaceColor(base = base, isDark = isDark)
    }
    val resolvedShadow = shadowElevation ?: DsMaterialPreset.popoverShadowElevation.resolve(isDark)
    val jellyOwnsShadow = LocalJellyOwnsPopoverShadow.current
    val bodyOnly = LocalFluidPopupBody.current == true
    val slide = LocalButtonPopupSlideMenu.current
    val interactive = LocalActionSurfaceInteractive.current
    val enableElastic = !bodyOnly && elasticPress && ThemeManager.popupMotionStyle != PopupMotionStyle.CRISP
    val surfaceModifier = if (bodyOnly) modifier else modifier
        .then(if (slide != null) Modifier.dsPopupSlideTracking(
            slide.controller, interactive, slide.carryState, slide.scrollState, onInvalidRelease = slide.onDismiss,
            observeOnly = slide.observeOnly,
        ).dsPopupOvershootStretch(slide.controller, interactive, shape)
        else Modifier.dsElasticPress(enabled = enableElastic, highlightShape = shape))
        .dsFloatingSurfaceChrome(
            shape = shape,
            isDark = isDark,
            usePopoverShadow = true,
            popoverCornerRadius = cornerRadius,
            popoverElevation = resolvedShadow,
            shadowAlphaScale = materialColor.alpha.coerceIn(0f, 1f),
            rimTier = if (backdrop && !opaque) DsSurfaceRimTier.FLOATING else DsSurfaceRimTier.TACTILE,
            rimEnabled = frostedBackdrop == null && base.alpha > 0.01f,
            elevationEnabled = !jellyOwnsShadow,
        )
        .dsFrostedSurface(
            backdrop = frostedBackdrop,
            shape = shape,
            base = materialColor,
            isDark = isDark || fixedDark,
            fallback = base.copy(alpha = 1f),
        )
    Surface(
        modifier = surfaceModifier,
        shape = shape,
        color = if (bodyOnly || frostedBackdrop != null) Color.Transparent else materialColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = null,
        shadowElevation = 0.dp,
        tonalElevation = 0.dp
    ) {
        // Animate the measured content inside Surface so its shape, border and shadow resize together.
        val sizeModifier = if (animateSizeChanges) {
            Modifier.animateContentSize(
                animationSpec = AppMotion.Springs.disclosureSize(AgclioDesign.reducedMotion),
                alignment = Alignment.TopStart
            )
        } else Modifier
        val bodyModifier = sizeModifier.then(LocalJellyPopupBodyMotion.current).padding(contentPadding)
        if (slide != null && scrollForSlideSelection) {
            Box(bodyModifier.onGloballyPositioned { slide.controller.viewportCoordinates = it }) {
                CompositionLocalProvider(LocalPopupSlideController provides slide.controller) {
                    Column(
                        modifier = (slide.scrollState?.let { Modifier.verticalScroll(it) } ?: Modifier)
                            .dsPopupSlidePillBackground(slide.controller),
                        content = content,
                    )
                }
            }
        } else {
            DsSpacedColumn(modifier = bodyModifier, verticalSpacing = 2.dp, content = content)
        }
    }
}

/**
 * Plain floating Dialog window. Compose owns the surface, shadow and motion;
 * the platform window must not introduce a second background, shadow, or animation.
 */
@Composable
fun ApplyPlainPopoverWindow(
    gravity: Int = android.view.Gravity.CENTER,
    yOffsetDp: Dp = 0.dp,
    matchParentWidth: Boolean = false,
    xOffsetDp: Dp = 0.dp
) {
    val view = androidx.compose.ui.platform.LocalView.current
    val window = (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
    val density = androidx.compose.ui.platform.LocalDensity.current
    val xPx = with(density) { xOffsetDp.roundToPx() }
    val yPx = with(density) { yOffsetDp.roundToPx() }
    androidx.compose.runtime.DisposableEffect(window, gravity, xPx, yPx, matchParentWidth) {
        window?.apply {
            clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND or
                android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            setDimAmount(0f)
            setWindowAnimations(0)
            setBackgroundBlurRadius(0)
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            decorView.elevation = 0f
            setGravity(gravity)
            attributes = attributes.apply { x = xPx; y = yPx }
            setLayout(
                if (matchParentWidth) android.view.WindowManager.LayoutParams.MATCH_PARENT
                else android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                android.view.WindowManager.LayoutParams.WRAP_CONTENT
            )
        }
        onDispose { }
    }
}

/** An icon-only action with the app's shared press feedback. */
@Composable
fun DsIconButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    iconSize: Dp = AgclioDesign.iconSizes.md,
    enabled: Boolean = true,
    loading: Boolean = false,
    loadingIndicatorSize: Dp = iconSize
) {
    val interactionSource = remember { MutableInteractionSource() }
    val canClick = enabled && !loading
    val tactileEnabled = canClick && !LocalReducedMotion.current
    val tactile = rememberDsTactileState(DsTactilePreset.BUTTON)
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = AgclioDesign.sizes.touchTarget, minHeight = AgclioDesign.sizes.touchTarget)
            .semantics { contentDescription = label }
            .then(if (!tactileEnabled) Modifier.dsOpacityPressFeedback(enabled = canClick) else Modifier)
            .dsTactilePointer(tactile, enabled = tactileEnabled)
            .clip(CircleShape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = canClick,
                role = Role.Button,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(modifier = Modifier.dsTactileContent(tactile, enabled = tactileEnabled), contentAlignment = Alignment.Center) {
            if (loading) {
                DsActivityIndicator(modifier = Modifier.size(loadingIndicatorSize), color = tint)
            } else {
                Icon(icon, contentDescription = null, tint = if (canClick || loading) tint else tint.copy(alpha = minOf(tint.alpha, AgclioDesign.alpha.disabled)), modifier = Modifier.size(iconSize))
            }
        }
    }
}
