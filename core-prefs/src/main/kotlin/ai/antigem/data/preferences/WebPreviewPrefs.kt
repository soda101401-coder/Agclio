package ai.antigem.data.preferences

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    private val _settings = MutableStateFlow(WebPreviewSettings())
    val settings: StateFlow<WebPreviewSettings> = _settings.asStateFlow()

    @Synchronized
    fun ensureInit(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp
        _settings.value = WebPreviewSettings(
            agentMcpEnabled = sp.getBoolean(KEY_AGENT_MCP_ENABLED, true),
            agentActionOverlay = sp.getBoolean(KEY_AGENT_OVERLAY, true),
            hmrPulseAndFlash = sp.getBoolean(KEY_HMR_PULSE_FLASH, true),
            autoErrorBanner = sp.getBoolean(KEY_AUTO_ERROR_BANNER, true),
            boxModelOverlay = sp.getBoolean(KEY_BOX_MODEL, true),
            diagnosticBadge = sp.getBoolean(KEY_DIAGNOSTIC_BADGE, true),
            beforeAfterCompare = sp.getBoolean(KEY_BEFORE_AFTER, true),
            autoDetectDevUrls = sp.getBoolean(KEY_AUTO_DETECT_URLS, true),
        )
    }

    fun update(context: Context? = null, transform: (WebPreviewSettings) -> WebPreviewSettings) {
        if (context != null) ensureInit(context)
        val next = transform(_settings.value)
        _settings.value = next
        prefs?.edit()?.apply {
            putBoolean(KEY_AGENT_MCP_ENABLED, next.agentMcpEnabled)
            putBoolean(KEY_AGENT_OVERLAY, next.agentActionOverlay)
            putBoolean(KEY_HMR_PULSE_FLASH, next.hmrPulseAndFlash)
            putBoolean(KEY_AUTO_ERROR_BANNER, next.autoErrorBanner)
            putBoolean(KEY_BOX_MODEL, next.boxModelOverlay)
            putBoolean(KEY_DIAGNOSTIC_BADGE, next.diagnosticBadge)
            putBoolean(KEY_BEFORE_AFTER, next.beforeAfterCompare)
            putBoolean(KEY_AUTO_DETECT_URLS, next.autoDetectDevUrls)
        }?.apply()
    }
}
