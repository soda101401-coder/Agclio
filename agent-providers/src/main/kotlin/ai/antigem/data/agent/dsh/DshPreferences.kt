package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshCookie
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Local preferences for DeepSeek Harness (DSH): selected model, reasoning effort,
 * optional remote `dsh web` endpoint override, and authority-bound session cookies.
 */
class DshPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _selectedModel = MutableStateFlow(prefs.getString(KEY_MODEL, "").orEmpty())
    /** Composite `"provider:model"` id; blank lets DSH pick its default (e.g. `deepseek-account`). */
    val selectedModel: StateFlow<String> = _selectedModel.asStateFlow()

    private val _reasoningEffort = MutableStateFlow(prefs.getString(KEY_REASONING_EFFORT, "").orEmpty())
    val reasoningEffort: StateFlow<String> = _reasoningEffort.asStateFlow()

    private val _remoteBaseUrl = MutableStateFlow(prefs.getString(KEY_REMOTE_URL, "").orEmpty())
    /** Optional SSH-forwarded or remote `dsh web` URL (blank = use on-device local runtime). */
    val remoteBaseUrl: StateFlow<String> = _remoteBaseUrl.asStateFlow()

    private val _remoteHostHeader = MutableStateFlow(prefs.getString(KEY_REMOTE_HOST, "").orEmpty())
    val remoteHostHeader: StateFlow<String> = _remoteHostHeader.asStateFlow()

    private val _defaultPermissionPreset = MutableStateFlow(prefs.getString(KEY_DEFAULT_PERMISSION_PRESET, "").orEmpty())
    /** Permanent default permission preset applied to new sessions and synced to DSH host settings (blank = host default). */
    val defaultPermissionPreset: StateFlow<String> = _defaultPermissionPreset.asStateFlow()

    fun setSelectedModel(compositeId: String) {
        prefs.edit().putString(KEY_MODEL, compositeId).apply()
        _selectedModel.value = compositeId
    }

    fun setReasoningEffort(effort: String) {
        prefs.edit().putString(KEY_REASONING_EFFORT, effort).apply()
        _reasoningEffort.value = effort
    }

    fun setDefaultPermissionPreset(preset: String) {
        val clean = preset.trim()
        prefs.edit().putString(KEY_DEFAULT_PERMISSION_PRESET, clean).apply()
        _defaultPermissionPreset.value = clean
    }

    fun setRemoteEndpoint(baseUrl: String, hostHeader: String = "") {
        val cleanUrl = baseUrl.trim()
        val cleanHost = hostHeader.trim()
        prefs.edit()
            .putString(KEY_REMOTE_URL, cleanUrl)
            .putString(KEY_REMOTE_HOST, cleanHost)
            .apply()
        _remoteBaseUrl.value = cleanUrl
        _remoteHostHeader.value = cleanHost
    }

    fun saveCookie(cookie: DshCookie, verifiedBaseUrl: String? = null, verifiedProfile: String? = null) {
        val prefix = cookiePrefix(cookie.authority)
        prefs.edit()
            .putString("${prefix}name", cookie.name)
            .putString("${prefix}value", cookie.value)
            .putLong("${prefix}expires", cookie.expiresAtMs ?: -1L)
            .putString("${prefix}base", verifiedBaseUrl?.trim()?.trimEnd('/'))
            .putString("${prefix}profile", verifiedProfile)
            .apply()
    }

    fun loadCookie(authority: String): DshCookie? {
        val prefix = cookiePrefix(authority)
        val name = prefs.getString("${prefix}name", null)?.takeIf { it.isNotBlank() } ?: return null
        val value = prefs.getString("${prefix}value", null)?.takeIf { it.isNotBlank() } ?: return null
        val exp = prefs.getLong("${prefix}expires", -1L).takeIf { it > 0L }
        val cookie = DshCookie(name = name, value = value, authority = authority, expiresAtMs = exp)
        return cookie.takeUnless { it.isExpired() }
    }

    fun loadRemoteCookie(baseUrl: String, authority: String, profile: String): DshCookie? =
        loadCookie(authority)?.takeIf {
            prefs.getString("${cookiePrefix(authority)}base", null) == baseUrl.trim().trimEnd('/') &&
                prefs.getString("${cookiePrefix(authority)}profile", null) == profile
        }

    private fun cookiePrefix(authority: String): String = "cookie_${authority}_"

    companion object {
        private const val PREFS_NAME = "dsh_prefs"
        private const val KEY_MODEL = "selected_model"
        private const val KEY_REASONING_EFFORT = "reasoning_effort"
        private const val KEY_REMOTE_URL = "remote_base_url"
        private const val KEY_REMOTE_HOST = "remote_host_header"
        private const val KEY_DEFAULT_PERMISSION_PRESET = "default_permission_preset"
    }
}
