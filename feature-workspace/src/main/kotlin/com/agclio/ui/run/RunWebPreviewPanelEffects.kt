package com.agclio.ui.run

import com.agclio.data.preferences.WebPreviewSettings
import com.agclio.data.run.RunEntry
import com.agclio.data.run.RunManager
import com.agclio.data.run.RunStatus
import com.agclio.data.webpreview.WebPreviewBridge
import com.agclio.ui.components.PreviewWebView
import com.agclio.ui.components.capturePreviewBitmap
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay

@Composable
internal fun WebPreviewPanelEffects(
    actionTimestamp: Long?,
    activeWebView: () -> PreviewWebView?,
    settings: WebPreviewSettings,
    isVisible: Boolean,
    runs: List<RunEntry>,
    onDetectedUrls: (List<Pair<String, RunEntry>>) -> Unit,
    onBeforeSnapshot: (Bitmap) -> Unit,
) {
    // Watchdog: auto-clear live agent action highlight so it can never get stuck
    LaunchedEffect(actionTimestamp) {
        val ts = actionTimestamp ?: return@LaunchedEffect
        delay(1400L)
        if (WebPreviewBridge.state.value.agentAction?.ts == ts) {
            WebPreviewBridge.clearAgentAction()
        }
    }

    // Push user preference flags into the active WebView probe
    LaunchedEffect(activeWebView(), settings.boxModelOverlay, settings.hmrPulseAndFlash) {
        activeWebView()?.evaluateJavascript(
            "window.__agclioPreview?.setFlags({boxModel:${settings.boxModelOverlay},hmrFlash:${settings.hmrPulseAndFlash}});",
            null
        )
    }

    // Auto-capture Before bitmap right before agent mutating actions for Hold-to-Compare
    LaunchedEffect(settings.beforeAfterCompare, activeWebView()) {
        if (!settings.beforeAfterCompare) return@LaunchedEffect
        WebPreviewBridge.beforeActionEvents.collect {
            val wv = activeWebView() ?: return@collect
            if (wv.isAttachedToWindow && wv.width > 0 && wv.height > 0) {
                val bmp = capturePreviewBitmap(wv)
                if (bmp != null) {
                    onBeforeSnapshot(bmp)
                }
            }
        }
    }

    // Periodically scan running dev servers for localhost URLs while visible
    LaunchedEffect(isVisible, runs, settings.autoDetectDevUrls) {
        if (!settings.autoDetectDevUrls) {
            onDetectedUrls(emptyList())
            return@LaunchedEffect
        }
        while (isVisible) {
            onDetectedUrls(runs.filter { it.status == RunStatus.RUNNING }.flatMap { run ->
                WebPreviewBridge.extractDevUrls(RunManager.recentOutput(run.id, 60)).map { it to run }
            })
            delay(1500)
        }
    }
}
