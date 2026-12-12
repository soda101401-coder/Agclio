package ai.antigem.data.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri

/**
 * Snapshot of the Android host's effective outbound network environment for local daemons.
 *
 * Long-lived local runtimes (AGY, Codex, OpenCode, DSH) inherit proxy and DNS environment
 * variables once at process launch; when this signature changes, running daemons must be
 * restarted so they pick up the new proxy/network configuration.
 */
internal data class LocalNetworkSignature(
    val proxyHost: String,
    val proxyPort: Int,
    val pacUrl: String,
    val networkHandle: Long?,
    val hasVpn: Boolean,
    val privateDnsActive: Boolean,
) {
    companion object {
        fun capture(context: Context): LocalNetworkSignature? = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val active = cm.activeNetwork ?: return null
            val caps = cm.getNetworkCapabilities(active) ?: return null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
            val props = cm.getLinkProperties(active)
            val proxy = cm.defaultProxy ?: props?.httpProxy
            val pacUrl = proxy?.pacFileUrl?.takeIf { it != Uri.EMPTY }?.toString().orEmpty()
            val privateDns = props != null && (props.isPrivateDnsActive || props.privateDnsServerName != null)
            LocalNetworkSignature(
                proxyHost = proxy?.host.orEmpty().trim(),
                proxyPort = proxy?.port ?: -1,
                pacUrl = pacUrl,
                networkHandle = active.networkHandle,
                hasVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                privateDnsActive = privateDns,
            )
        }.getOrNull()

        /**
         * Returns true only when transitioning between two live network signatures that differ.
         * Initial observation (`previous == null`) and offline periods (`current == null`) never
         * trigger a daemon restart.
         */
        fun requiresDaemonRefresh(
            previous: LocalNetworkSignature?,
            current: LocalNetworkSignature?,
        ): Boolean = previous != null && current != null && previous != current
    }
}
