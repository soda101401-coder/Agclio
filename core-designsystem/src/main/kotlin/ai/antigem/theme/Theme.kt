package ai.antigem.theme

import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat

val LocalIsDarkTheme = compositionLocalOf { false }

/** Fixed dark workspace chrome, without changing global theme state or system bars. */
val LocalDarkWorkspaceUi = compositionLocalOf { false }

/** Current 4-tier surface hierarchy level (Page -> Card -> Block -> Inset). */
val LocalSurfaceLevel = compositionLocalOf { DsSurfaceLevel.Page }

/** Scopes descendants to a specific surface hierarchy level. */
@Composable
fun DsSurfaceScope(
    level: DsSurfaceLevel,
    content: @Composable () -> Unit
) {
    CompositionLocalProvider(LocalSurfaceLevel provides level, content = content)
}

/**
 * Dark-only elevated surface scope (aligned with prism_ui ElevatedSurfaceTheme).
 * Lifts surface tokens up one rung in dark/OLED themes so modal sheets, dialogs, and overlays
 * retain clear container hierarchy against #000000 canvases; no-op in light mode.
 */
@Composable
fun DsElevatedSurfaceTheme(content: @Composable () -> Unit) {
    val isDark = LocalIsDarkTheme.current
    if (!isDark) {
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
    CompositionLocalProvider(LocalThemeColors provides elevatedThemeColors) {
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
    val pressIndication = remember(scheme.onSurface) {
        DsPressIndication(color = scheme.onSurface)
    }
    CompositionLocalProvider(
        LocalIsDarkTheme provides true,
        LocalDarkWorkspaceUi provides true,
        LocalSurfaceLevel provides DsSurfaceLevel.Page,
        LocalThemeColors provides darkColors,
        LocalSettingsGlyphPalette provides glyphPalette
    ) {
        MaterialTheme(colorScheme = scheme) {
            CompositionLocalProvider(LocalIndication provides pressIndication, content = content)
        }
    }
}

@Composable
fun isAppInDarkTheme(): Boolean = LocalIsDarkTheme.current

/** Only follow and observe Android's night mode when there is no explicit app override. */
@Composable
fun resolveAppDarkTheme(mode: String): Boolean = when (mode) {
    "DARK" -> true
    "LIGHT" -> false
    else -> isSystemInDarkThemeRobust()
}

@Composable
fun isSystemInDarkThemeRobust(): Boolean {
    val context = LocalContext.current

    var secureNightMode by remember(context) {
        mutableIntStateOf(
            try {
                Settings.Secure.getInt(context.contentResolver, "ui_night_mode", -1)
            } catch (e: Exception) {
                -1
            }
        )
    }

    DisposableEffect(context) {
        val uri = Settings.Secure.getUriFor("ui_night_mode")
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                try {
                    secureNightMode = Settings.Secure.getInt(context.contentResolver, "ui_night_mode", -1)
                } catch (e: Exception) {
                    // Ignore
                }
            }
        }
        try {
            context.contentResolver.registerContentObserver(uri, false, observer)
        } catch (e: Exception) {
            // Ignore
        }
        onDispose {
            try {
                context.contentResolver.unregisterContentObserver(observer)
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    return when (secureNightMode) {
        2 -> true
        1 -> false
        else -> if (isSystemInDarkTheme()) {
            true
        } else {
            val uiModeManager = remember(context) {
                context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            }
            uiModeManager?.nightMode == UiModeManager.MODE_NIGHT_YES
        }
    }
}

@Composable
fun GeminiTheme(
    darkTheme: Boolean = isSystemInDarkThemeRobust(),
    terminalSystemBars: Boolean = false,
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
            val barSurface = when {
                terminalSystemBars -> themeColors.terminalBg
                groupedSystemBars -> colorScheme.surfaceContainerLow
                else -> colorScheme.background
            }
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
        LocalSurfaceLevel provides DsSurfaceLevel.Page,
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
        val pressIndication = remember(colorScheme.onSurface, darkTheme) {
            DsPressIndication(
                color = colorScheme.onSurface,
                pressedAlpha = if (darkTheme) AppMotion.Press.HIGHLIGHT_ALPHA_DARK else AppMotion.Press.HIGHLIGHT_ALPHA_LIGHT
            )
        }
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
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
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.setDimAmount(0f)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyEdgeToEdgeBars(window, view, surface)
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
