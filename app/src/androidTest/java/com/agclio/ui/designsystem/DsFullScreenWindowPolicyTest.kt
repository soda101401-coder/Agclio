package com.agclio.ui.designsystem

import android.graphics.drawable.Drawable
import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DsFullScreenWindowPolicyTest {
    @get:Rule val compose = createComposeRule()

    @Test fun recompositionDoesNotReplaceWindowBackgroundOrReapplyGeometry() {
        val open = mutableStateOf(true)
        val surface = mutableStateOf(Color.White)
        lateinit var actualWindow: Window
        lateinit var firstWindow: Window
        var firstBackground: Drawable? = null
        lateinit var originalCallback: Window.Callback
        val appAttributeWrites = AtomicInteger()
        compose.setContent {
            if (open.value) {
                DsFullScreenDialog(onDismissRequest = { open.value = false }, systemBarSurfaceColor = surface.value) {
                    val window = (LocalView.current.parent as DialogWindowProvider).window
                    SideEffect { actualWindow = window }
                    Box(Modifier.fillMaxSize())
                }
            }
        }
        compose.runOnIdle {
            firstWindow = actualWindow
            firstBackground = firstWindow.decorView.background
            originalCallback = checkNotNull(firstWindow.callback)
            firstWindow.callback = object : Window.Callback by originalCallback {
                override fun onWindowAttributesChanged(attrs: WindowManager.LayoutParams) {
                    // AndroidX and the framework may have their own independent window updates.
                    // Count the application-owned modal effects rather than unrelated relayouts.
                    if (Thread.currentThread().stackTrace.any {
                            it.className.startsWith("com.agclio.theme.ThemeKt") ||
                                it.className.startsWith("com.agclio.ui.designsystem.DsFoundationControlsKt")
                        }) {
                        appAttributeWrites.incrementAndGet()
                    }
                    originalCallback.onWindowAttributesChanged(attrs)
                }
            }
            assertEquals(0, firstWindow.attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            assertEquals(0f, firstWindow.attributes.dimAmount, 0f)
        }
        try {
            // Real changing colors with the same light-bar contrast force the full-screen wrapper
            // to receive new parameters without needing a native window update.
            for (shade in listOf(Color(0xFFF0F0F0), Color(0xFFE0E0E0), Color.White)) {
                compose.runOnIdle { surface.value = shade }
                compose.waitForIdle()
            }
            compose.runOnIdle {
                assertSame(firstWindow, actualWindow)
                assertSame(firstBackground, firstWindow.decorView.background)
                assertEquals(0, appAttributeWrites.get())
                assertTrue(WindowCompat.getInsetsController(firstWindow, firstWindow.decorView).isAppearanceLightStatusBars)
                surface.value = Color.Black
            }
            compose.runOnIdle {
                val controller = WindowCompat.getInsetsController(firstWindow, firstWindow.decorView)
                assertFalse(controller.isAppearanceLightStatusBars)
                assertFalse(controller.isAppearanceLightNavigationBars)
                assertSame(firstBackground, firstWindow.decorView.background)
            }
        } finally {
            compose.runOnIdle {
                firstWindow.callback = originalCallback
                open.value = false
            }
        }
        compose.runOnIdle { open.value = true }
        compose.runOnIdle {
            assertNotSame(firstWindow, actualWindow)
            assertEquals(0, actualWindow.attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            assertEquals(0f, actualWindow.attributes.dimAmount, 0f)
            assertFalse(WindowCompat.getInsetsController(actualWindow, actualWindow.decorView).isAppearanceLightStatusBars)
        }
    }
}
