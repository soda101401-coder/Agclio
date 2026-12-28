package ai.antigem.data.preferences

import android.content.Context
import kotlinx.coroutines.flow.StateFlow

/**
 * Persistent user toggles for Agclio's in-app Web Dev Preview interactive features.
 * All defaults prioritize high-signal feedback with zero build-plugin requirements.
 */
data class WebPreviewSettings(
    val agentMcpEnabled: Boolean = true,
    val agentActionOverlay: Boolean = true,
    val hmrPulseAndFlash: Boolean = true,
    val autoErrorBanner: Boolean = true,
    val boxModelOverlay: Boolean = true,
    val diagnosticBadge: Boolean = true,
    val beforeAfterCompare: Boolean = true,
    val autoDetectDevUrls: Boolean = true,
)

object WebPreviewPrefs {
    private const val PREFS_NAME = "web_preview_prefs"
    private const val KEY_AGENT_MCP_ENABLED = "agent_mcp_enabled"
    private const val KEY_AGENT_OVERLAY = "agent_action_overlay"
    private const val KEY_HMR_PULSE_FLASH = "hmr_pulse_and_flash"
    private const val KEY_AUTO_ERROR_BANNER = "auto_error_banner"
    private const val KEY_BOX_MODEL = "box_model_overlay"
    private const val KEY_DIAGNOSTIC_BADGE = "diagnostic_badge"
    private const val KEY_BEFORE_AFTER = "before_after_compare"
    private const val KEY_AUTO_DETECT_URLS = "auto_detect_dev_urls"

    private val store = StateFlowPrefs(
        prefsName = PREFS_NAME,
        defaultValue = WebPreviewSettings(),
        read = { sp ->
            WebPreviewSettings(
                agentMcpEnabled = sp.getBoolean(KEY_AGENT_MCP_ENABLED, true),
                agentActionOverlay = sp.getBoolean(KEY_AGENT_OVERLAY, true),
                hmrPulseAndFlash = sp.getBoolean(KEY_HMR_PULSE_FLASH, true),
                autoErrorBanner = sp.getBoolean(KEY_AUTO_ERROR_BANNER, true),
                boxModelOverlay = sp.getBoolean(KEY_BOX_MODEL, true),
                diagnosticBadge = sp.getBoolean(KEY_DIAGNOSTIC_BADGE, true),
                beforeAfterCompare = sp.getBoolean(KEY_BEFORE_AFTER, true),
                autoDetectDevUrls = sp.getBoolean(KEY_AUTO_DETECT_URLS, true),
            )
        },
        write = { next ->
            putBoolean(KEY_AGENT_MCP_ENABLED, next.agentMcpEnabled)
            putBoolean(KEY_AGENT_OVERLAY, next.agentActionOverlay)
            putBoolean(KEY_HMR_PULSE_FLASH, next.hmrPulseAndFlash)
            putBoolean(KEY_AUTO_ERROR_BANNER, next.autoErrorBanner)
            putBoolean(KEY_BOX_MODEL, next.boxModelOverlay)
            putBoolean(KEY_DIAGNOSTIC_BADGE, next.diagnosticBadge)
            putBoolean(KEY_BEFORE_AFTER, next.beforeAfterCompare)
            putBoolean(KEY_AUTO_DETECT_URLS, next.autoDetectDevUrls)
        },
    )

    val settings: StateFlow<WebPreviewSettings> = store.state

    fun ensureInit(context: Context) {
        store.ensureInit(context)
    }

    fun update(context: Context? = null, transform: (WebPreviewSettings) -> WebPreviewSettings) {
        store.update(context, transform)
    }
}
