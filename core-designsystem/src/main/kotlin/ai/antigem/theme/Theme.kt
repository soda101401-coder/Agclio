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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DarkWorkspaceTheme(content: @Composable () -> Unit) {
    val darkAppTheme = ThemeManager.themeFor(true)
    val scheme = ThemeManager.schemeOf(darkAppTheme)
    val darkColors = ThemeManager.colorsOf(darkAppTheme)
    val pressIndication = remember(scheme.onSurface) {
        DsPressIndication(color = scheme.onSurface)
    }
    CompositionLocalProvider(
        LocalIsDarkTheme provides true,
        LocalDarkWorkspaceUi provides true,
        LocalThemeColors provides darkColors
    ) {
        MaterialTheme(colorScheme = scheme) {
            CompositionLocalProvider(
                LocalIndication provides pressIndication,
                LocalRippleConfiguration provides null,
                content = content
            )
        }
    }
}

@Composable
fun isAppInDarkTheme(): Boolean = LocalIsDarkTheme.current

@Composable
fun isSystemInDarkThemeRobust(): Boolean {
    val context = LocalContext.current
    val composeIsDark = isSystemInDarkTheme()

    var secureNightMode by remember {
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

    val uiModeManager = remember(context) {
        context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
    }
    val isMgrDark = uiModeManager?.nightMode == UiModeManager.MODE_NIGHT_YES

    return when {
        secureNightMode == 2 -> true
        secureNightMode == 1 -> false
        isMgrDark -> true
        else -> composeIsDark
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GeminiTheme(
    darkTheme: Boolean = isSystemInDarkThemeRobust(),
    terminalSystemBars: Boolean = false,
    groupedSystemBars: Boolean = false,
    content: @Composable () -> Unit
) {
    val activeTheme = ThemeManager.themeFor(darkTheme)
    val colorScheme = ThemeManager.schemeOf(activeTheme)
    val themeColors = ThemeManager.colorsOf(activeTheme)

    // Persist last_dark and sync global fallback state outside composition body.
    LaunchedEffect(darkTheme) {
        ThemeManager.setEffectiveDark(darkTheme)
    }
    // The terminal emulator takes its colors from the theme too (wired by AgclioApplication).
    LaunchedEffect(themeColors) {
        ThemeManager.onThemeColorsApplied?.invoke(themeColors)
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        val activity = view.context as? Activity
        if (activity != null) {
            val barSurface = when {
                terminalSystemBars -> themeColors.terminalBg
                groupedSystemBars -> colorScheme.surfaceContainerLow
                else -> colorScheme.background
            }
            SideEffect {
                // A single owner for system bars. Android draws the gesture handle, the screen draws behind it.
                applyEdgeToEdgeBars(activity.window, view, barSurface)
            }
            LaunchedEffect(activity, barSurface) {
                activity.window.setBackgroundDrawable(
                    android.graphics.drawable.ColorDrawable(barSurface.toArgb())
                )
            }
        }
    }

    val reducedMotion = rememberReducedMotion()
    val radii = AppRadii()
    CompositionLocalProvider(
        LocalIsDarkTheme provides darkTheme,
        LocalThemeColors provides themeColors,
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
                CompositionLocalProvider(
                    LocalIndication provides pressIndication,
                    LocalRippleConfiguration provides null
                ) {
                    ProvideDevicePageShape(content)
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
private fun applyEdgeToEdgeBars(window: android.view.Window, view: android.view.View, surface: Color) {
    applyAgclioWindowEdgeToEdge(window)
    val controller = WindowCompat.getInsetsController(window, view)
    val lightSurface = surface.luminance() > 0.179f
    controller.isAppearanceLightStatusBars = lightSurface
    controller.isAppearanceLightNavigationBars = lightSurface
}

/** Full-screen dialogs own a separate window and must not override the underlying activity bars. */
@Composable
fun ApplyDialogSystemBars(surface: Color) {
    val view = LocalView.current
    if (view.isInEditMode) return
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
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
    androidx.compose.runtime.DisposableEffect(view, surface) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) {
            window.statusBarColor = android.graphics.Color.TRANSPARENT
            window.isStatusBarContrastEnforced = false
            window.navigationBarColor = android.graphics.Color.TRANSPARENT
            window.isNavigationBarContrastEnforced = false
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightNavigationBars = surface.luminance() > 0.179f
        }
        onDispose {}
    }
}
