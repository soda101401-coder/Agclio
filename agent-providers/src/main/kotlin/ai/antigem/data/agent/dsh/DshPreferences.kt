package ai.antigem.data.agent.dsh

import ai.antigem.protocol.dsh.DshCookie
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Local DSH endpoint selection and legacy authority-bound cookie import. */
class DshPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _remoteBaseUrl = MutableStateFlow(prefs.getString(KEY_REMOTE_URL, "").orEmpty())
    /** Optional SSH-forwarded or remote `dsh web` URL (blank = use on-device local runtime). */
    val remoteBaseUrl: StateFlow<String> = _remoteBaseUrl.asStateFlow()

    private val _remoteHostHeader = MutableStateFlow(prefs.getString(KEY_REMOTE_HOST, "").orEmpty())
    val remoteHostHeader: StateFlow<String> = _remoteHostHeader.asStateFlow()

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
        private const val KEY_REMOTE_URL = "remote_base_url"
        private const val KEY_REMOTE_HOST = "remote_host_header"
    }
}
