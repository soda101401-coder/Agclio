package ai.antigem.data.remote

import ai.antigem.data.preferences.AuthPreferences
import okhttp3.Request

/**
 * Shared HTTP header injection for v2 session/service clients talking to the local or remote bridge.
 */
fun Request.Builder.applyBridgeHeaders(
    baseHeaders: Map<String, String>,
    profile: String? = null,
    extraHeaders: Map<String, String> = emptyMap(),
    profileHeader: String,
    extraAfterProfile: Boolean = true,
): Request.Builder {
    for ((k, v) in baseHeaders) header(k, v)
    if (!extraAfterProfile) {
        for ((k, v) in extraHeaders) header(k, v)
    }
    if (!profile.isNullOrBlank()) header(profileHeader, profile)
    if (extraAfterProfile) {
        for ((k, v) in extraHeaders) header(k, v)
    }
    return this
}

/**
 * Captures the active remote bridge URL + framed auth header at the start of a multi-step
 * management operation so stale calls fail fast if the user switches remote servers mid-flight.
 */
data class PinnedBridgeScope(
    val base: String = AuthPreferences.currentBridgeHttpUrl.trimEnd('/'),
    val header: String = AuthPreferences.currentFramedHeader,
) {
    fun isCurrent(): Boolean =
        base == AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
            header == AuthPreferences.currentFramedHeader

    fun verify(stillManaged: Boolean, errorMessage: String) {
        check(stillManaged && isCurrent()) { errorMessage }
    }
}
