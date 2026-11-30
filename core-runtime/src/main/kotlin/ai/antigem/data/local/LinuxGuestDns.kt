package ai.antigem.data.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class LinuxDnsMode { AUTO, MANUAL, GUEST, UNAVAILABLE }

data class LinuxDnsState(
    val mode: LinuxDnsMode,
    val servers: List<String> = emptyList(),
    /** Presence of a default network, not proof of Internet access. */
    val defaultNetworkPresent: Boolean? = null,
    val diagnostic: String? = null
)

/** Android owns network observation; no DNS policy is imposed on the host. */
internal object LinuxGuestDns {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tracked = mutableSetOf<LinuxTerminalRuntime>()
    private val _states = MutableStateFlow<Map<LinuxTerminalRuntime, LinuxDnsState>>(emptyMap())
    val states = _states.asStateFlow()
    private var registered = false
    private var network: Network? = null
    private var snapshot = Snapshot(null)

    private data class Snapshot(
        val present: Boolean?,
        val servers: List<String> = emptyList(),
        val strictPrivateDns: Boolean = false
    )

    private fun snapshot(network: Network?, properties: LinkProperties?): Snapshot {
        if (network == null) return Snapshot(false)
        return Snapshot(true, LinuxGuestDnsFiles.normalizeServers(
            properties?.dnsServers.orEmpty().mapNotNull { it.hostAddress }
        ), properties?.privateDnsServerName != null)
    }

    private fun prefs(context: Context) = context.getSharedPreferences("independent-linux-dns", Context.MODE_PRIVATE)

    private fun observe(context: Context) {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (cm == null) { snapshot = Snapshot(null); return }
        if (!registered) {
            try {
                cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(value: Network) = synchronized(lock) {
                        network = value
                        snapshot = Snapshot(true)
                        // Link properties follow on current Android. Do not query
                        // ConnectivityManager synchronously inside the callback.
                    }

                    override fun onLinkPropertiesChanged(value: Network, properties: LinkProperties) {
                        synchronized(lock) {
                            if (network != value) return
                            snapshot = snapshot(value, properties)
                            scheduleRefresh(context)
                        }
                    }

                    override fun onLost(value: Network) {
                        synchronized(lock) {
                            if (network != value) return
                            network = null
                            snapshot = Snapshot(false)
                            scheduleRefresh(context)
                        }
                    }
                })
                registered = true
            } catch (error: Exception) {
                Log.w("LinuxGuestDns", "Default network observation unavailable", error)
            }
        }
        // Initial launch can precede the callback; outside callbacks a snapshot
        // query is allowed. All disk updates and callback snapshots share the lock.
        try {
            network = cm.activeNetwork
            snapshot = snapshot(network, network?.let { cm.getLinkProperties(it) })
        } catch (error: Exception) {
            snapshot = Snapshot(null)
            Log.w("LinuxGuestDns", "Default network snapshot unavailable", error)
        }
    }

    private fun scheduleRefresh(context: Context) {
        scope.launch {
            synchronized(lock) {
                val installed = tracked.filter { LinuxEnvironmentManager.installed(context, it) }
                tracked.retainAll(installed.toSet())
                _states.value = _states.value.filterKeys { it in tracked }
                installed.forEach { refresh(context, it) }
            }
        }
    }

    fun prepare(context: Context, distro: LinuxTerminalRuntime): LinuxDnsState = synchronized(lock) {
        val app = context.applicationContext
        tracked.add(distro)
        observe(app)
        refresh(app, distro)
    }

    fun configure(context: Context, distro: LinuxTerminalRuntime, servers: List<String>?): LinuxDnsState =
        synchronized(lock) {
            val app = context.applicationContext
            require(LinuxEnvironmentManager.installed(app, distro)) { "Linux environment not installed" }
            require(LinuxGuestDnsFiles.ownership(LinuxEnvironmentManager.rootfs(app, distro)) ==
                LinuxGuestDnsFiles.Result.MANAGED) { "Guest owns its resolver configuration; preserve it" }
            val normalized = servers?.let {
                require(it.isNotEmpty() && it.size <= 3 &&
                    it.all { address -> LinuxGuestDnsFiles.normalizeServers(listOf(address)).isNotEmpty() }) {
                    "Provide one to three numeric IPv4/IPv6 DNS addresses"
                }
                LinuxGuestDnsFiles.normalizeServers(it)
            }
            val editor = prefs(app).edit()
            if (normalized == null) editor.remove(distro.container)
            else editor.putString(distro.container, normalized.joinToString(","))
            check(editor.commit()) { "Could not save DNS mode" }
            prepare(app, distro)
        }

    private fun refresh(context: Context, distro: LinuxTerminalRuntime): LinuxDnsState {
        val result = try {
            val manual = prefs(context).getString(distro.container, null)?.split(',')
            val addresses = if (snapshot.strictPrivateDns) emptyList()
                else manual ?: snapshot.servers
            val mode = if (manual == null) LinuxDnsMode.AUTO else LinuxDnsMode.MANUAL
            when (LinuxGuestDnsFiles.update(LinuxEnvironmentManager.rootfs(context, distro), addresses)) {
                LinuxGuestDnsFiles.Result.MANAGED -> LinuxDnsState(
                    mode, addresses, snapshot.present,
                    when {
                        snapshot.strictPrivateDns -> "Strict Android Private DNS: direct guest DNS unavailable; Android resolver forwarding required"
                        snapshot.present == false -> "No default network"
                        addresses.isEmpty() -> "No supported DNS addresses"
                        !registered -> "Default network callback unavailable; refresh on launch only"
                        else -> null
                    }
                )
                LinuxGuestDnsFiles.Result.GUEST_OWNED -> LinuxDnsState(LinuxDnsMode.GUEST,
                    defaultNetworkPresent = snapshot.present,
                    diagnostic = "Existing or modified guest resolver preserved (including symbolic links)")
                LinuxGuestDnsFiles.Result.UNSAFE_PATH -> LinuxDnsState(LinuxDnsMode.UNAVAILABLE,
                    defaultNetworkPresent = snapshot.present, diagnostic = "Guest resolver directory is missing or unsafe")
            }
        } catch (error: Exception) {
            Log.w("LinuxGuestDns", "Guest DNS update failed", error)
            LinuxDnsState(LinuxDnsMode.UNAVAILABLE, defaultNetworkPresent = snapshot.present,
                diagnostic = error.message ?: "Guest DNS update failed")
        }
        _states.value = _states.value + (distro to result)
        return result
    }
}
