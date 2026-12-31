package com.agclio.theme

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.WindowManager
import androidx.compose.foundation.LocalIndication
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Calendar

val LocalIsDarkTheme = compositionLocalOf { false }

/** Fixed dark workspace chrome, without changing global theme state or system bars. */
val LocalDarkWorkspaceUi = compositionLocalOf { false }

/** Tracks whether the current composition is already inside an elevated dark modal surface. */
internal val LocalIsElevatedSurface = compositionLocalOf { false }

/**
 * Dark-only elevated surface scope (aligned with prism_ui ElevatedSurfaceTheme).
 * Lifts surface tokens up one rung in dark/OLED themes so modal sheets, dialogs, and overlays
 * retain clear container hierarchy against #000000 canvases; no-op in light mode or when already
 * inside an elevated sheet/dialog (prevents dark double-elevation on nested modals).
 */
@Composable
fun DsElevatedSurfaceTheme(content: @Composable () -> Unit) {
    val isDark = LocalIsDarkTheme.current
    if (!isDark || LocalIsElevatedSurface.current) {
        content()
        return
    }
    val currentScheme = MaterialTheme.colorScheme
    val elevatedScheme = remember(currentScheme) { elevateDarkColorScheme(currentScheme) }
    val baseThemeColors = LocalThemeColors.current
    val elevatedThemeColors = remember(baseThemeColors, elevatedScheme) {
        ThemeColors(
            elevatedScheme,
            LinkedHashMap(baseThemeColors.map).apply {
                put("card", elevatedScheme.surfaceContainer.toArgb().toLong() and 0xFFFFFFFFL)
                put("selected_surface", elevatedScheme.surfaceContainerHighest.toArgb().toLong() and 0xFFFFFFFFL)
                put("fill", elevatedScheme.surfaceContainerHigh.toArgb().toLong() and 0xFFFFFFFFL)
            }
        )
    }
    CompositionLocalProvider(
        LocalIsElevatedSurface provides true,
        LocalThemeColors provides elevatedThemeColors,
    ) {
        MaterialTheme(colorScheme = elevatedScheme, content = content)
    }
}

val LocalSettingsGlyphPalette = staticCompositionLocalOf<SettingsGlyphPalette> {
    deriveSettingsGlyphPalette(
        androidx.compose.material3.lightColorScheme(),
        isDark = false,
        style = ThemeColorStyle.VIVID
    )
}

@Composable
fun DarkWorkspaceTheme(content: @Composable () -> Unit) {
    val darkAppTheme = ThemeManager.themeFor(true)
    val darkColors = ThemeManager.colorsOf(darkAppTheme)
    val scheme = darkColors.scheme
    val glyphPalette = remember(scheme, ThemeManager.colorStyle) {
        deriveSettingsGlyphPalette(scheme, isDark = true, style = ThemeManager.colorStyle)
    }
    val pressIndication = remember { DsPressIndication(neutralPressFill(dark = true)) }
    val appTypography by NotoEmojiFontManager.typography.collectAsStateWithLifecycle()
    CompositionLocalProvider(
        LocalIsDarkTheme provides true,
        LocalDarkWorkspaceUi provides true,
        LocalThemeColors provides darkColors,
        LocalSettingsGlyphPalette provides glyphPalette
    ) {
        MaterialTheme(colorScheme = scheme, typography = appTypography) {
            CompositionLocalProvider(LocalIndication provides pressIndication, content = content)
        }
    }
}

@Composable
fun isAppInDarkTheme(): Boolean = LocalIsDarkTheme.current

/** Local device-clock night schedule used by Auto theme mode: 19:00–07:00 Dark, 07:00–19:00 Light. */
fun isLocalNightTime(now: Calendar = Calendar.getInstance()): Boolean {
    val hour = now.get(Calendar.HOUR_OF_DAY)
    return hour >= 19 || hour < 7
}

/** Resolves app dark theme: explicit DARK/LIGHT override, or Auto following device local clock. */
@Composable
fun resolveAppDarkTheme(mode: String): Boolean = when {
    mode.equals("DARK", ignoreCase = true) -> true
    mode.equals("LIGHT", ignoreCase = true) -> false
    else -> isLocalNightTimeObserved()
}

/** Observes device local clock (minute ticks, manual time/timezone changes, and resume) with zero polling. */
@Composable
fun isLocalNightTimeObserved(): Boolean {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var night by remember { mutableStateOf(isLocalNightTime()) }

    DisposableEffect(context, lifecycleOwner) {
        val refresh = { night = isLocalNightTime() }
        refresh()

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                refresh()
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }

        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    return night
}

@Composable
fun GeminiTheme(
    darkTheme: Boolean = isLocalNightTimeObserved(),
    workspaceSurface: Color? = null,
    groupedSystemBars: Boolean = false,
    content: @Composable () -> Unit
) {
    val activeTheme = ThemeManager.themeFor(darkTheme)
    val themeColors = ThemeManager.colorsOf(activeTheme)
    val colorScheme = themeColors.scheme
    val glyphPalette = remember(colorScheme, darkTheme, ThemeManager.colorStyle) {
        deriveSettingsGlyphPalette(colorScheme, isDark = darkTheme, style = ThemeManager.colorStyle)
    }

    // Persist last_dark and sync global fallback state outside composition body.
    LaunchedEffect(darkTheme) {
        ThemeManager.setEffectiveDark(darkTheme)
    }
    // The terminal emulator takes its colors from the theme too (wired by AgclioApplication).
    LaunchedEffect(themeColors) {
        ThemeManager.onThemeColorsApplied?.invoke(themeColors)
    }

    val view = LocalView.current
    val navigationBarSurfaces = remember(view) { ActivityNavigationBarSurfaces(view) }
    if (!view.isInEditMode) {
        val activity = view.context as? Activity
        if (activity != null) {
            val barSurface = workspaceSurface
                ?: if (groupedSystemBars) colorScheme.surfaceContainerLow else colorScheme.background
            val navigationBarSurface = navigationBarSurfaces.current ?: barSurface
            val barSurfaceArgb = barSurface.toArgb()
            val lastWindowBgArgb = remember(activity) { mutableIntStateOf(0) }
            val hasAppliedWindowBg = remember(activity) { androidx.compose.runtime.mutableStateOf(false) }
            SideEffect {
                // A single owner for system bars. Android draws the gesture handle, the screen draws behind it.
                applyEdgeToEdgeBars(activity.window, view, barSurface, navigationBarSurface)
                if (!hasAppliedWindowBg.value || lastWindowBgArgb.intValue != barSurfaceArgb) {
                    hasAppliedWindowBg.value = true
                    lastWindowBgArgb.intValue = barSurfaceArgb
                    activity.window.setBackgroundDrawable(
                        android.graphics.drawable.ColorDrawable(barSurfaceArgb)
                    )
                }
            }
        }
    }

    val reducedMotion = rememberReducedMotion()
    val radii = AppRadii()
    val themeCrossFadeKey = remember(
        darkTheme,
        activeTheme.id,
        ThemeManager.pureBlackEnabled,
        ThemeManager.colorStyle,
        ThemeManager.customAccentArgb
    ) {
        listOf(
            darkTheme,
            activeTheme.id,
            ThemeManager.pureBlackEnabled,
            ThemeManager.colorStyle,
            ThemeManager.customAccentArgb
        )
    }
    CompositionLocalProvider(
        LocalIsDarkTheme provides darkTheme,
        LocalActivityNavigationBarSurfaces provides navigationBarSurfaces,
        LocalThemeColors provides themeColors,
        LocalSettingsGlyphPalette provides glyphPalette,
        LocalReducedMotion provides reducedMotion,
        LocalAppSpacing provides AppSpacing(),
        LocalAppRadii provides radii,
        LocalAppBorders provides AppBorders(),
        LocalAppAlpha provides AppAlpha(),
        LocalAppElevation provides AppElevation(),
        LocalAppIconSizes provides AppIconSizes(),
        LocalAppTypographyTokens provides AppTypographyTokens(),
        LocalAppComponentSizes provides AppComponentSizes()
    ) {
        val pressIndication = remember(darkTheme) { DsPressIndication(neutralPressFill(darkTheme)) }
        val appTypography by NotoEmojiFontManager.typography.collectAsStateWithLifecycle()
        MaterialTheme(
            colorScheme = colorScheme,
            typography = appTypography,
            shapes = radii.materialShapes,
            content = {
                CompositionLocalProvider(LocalIndication provides pressIndication) {
                    DsThemeCrossFade(
                        themeKey = themeCrossFadeKey,
                        enabled = ThemeManager.themeCrossFadeEnabled
                    ) {
                        ProvideDevicePageShape(content)
                    }
                }
            }
        )
    }
}

/** Disable forced OEM contrast scrims so the gesture pill floats cleanly over transparent bars. */
fun applyAgclioWindowEdgeToEdge(window: android.view.Window) {
    window.statusBarColor = android.graphics.Color.TRANSPARENT
    window.navigationBarColor = android.graphics.Color.TRANSPARENT
    window.isNavigationBarContrastEnforced = false
    window.isStatusBarContrastEnforced = false
}

/** Android owns the gesture handle; use the actual visible surface to choose its contrast. */
private fun applyEdgeToEdgeBars(
    window: android.view.Window,
    view: android.view.View,
    surface: Color,
    navigationBarSurface: Color = surface,
) {
    applyAgclioWindowEdgeToEdge(window)
    val controller = WindowCompat.getInsetsController(window, view)
    controller.isAppearanceLightStatusBars = surface.luminance() > 0.179f
    controller.isAppearanceLightNavigationBars = navigationBarSurface.luminance() > 0.179f
}

/** Full-screen dialogs own a separate window and must not override the underlying activity bars. */
@Composable
fun ApplyDialogSystemBars(surface: Color) {
    val view = LocalView.current
    if (view.isInEditMode) return
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    // DsModalDialog owns the transparent window background. Only configure fullscreen
    // geometry once per window: setAttributes/setDimAmount dispatch native window updates
    // even when their values are unchanged.
    SideEffect(window) {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.setDimAmount(0f)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyAgclioWindowEdgeToEdge(window)
    }
    val lightBars = surface.luminance() > 0.179f
    // Theme changes may change the icon contrast, but must not relayout the WebView/window.
    SideEffect(window, view, lightBars) {
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = lightBars
        controller.isAppearanceLightNavigationBars = lightBars
    }
}

/** Modal sheets retain Material's window and inset policy. */
@Composable
fun ApplyDialogSystemBarContrast(surface: Color) {
    val view = LocalView.current
    if (view.isInEditMode) return
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.isStatusBarContrastEnforced = false
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightNavigationBars = surface.luminance() > 0.179f
    }
}
