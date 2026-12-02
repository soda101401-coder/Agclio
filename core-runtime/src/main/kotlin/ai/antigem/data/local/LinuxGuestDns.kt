package ai.antigem.data.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class LinuxDnsMode { AUTO, MANUAL, GUEST, ANDROID, UNAVAILABLE }

data class LinuxDnsState(
    val mode: LinuxDnsMode,
    val servers: List<String> = emptyList(),
    val defaultNetworkPresent: Boolean? = null,
    val diagnostic: String? = null,
    val network: LinuxNetworkSnapshot = LinuxNetworkSnapshot(),
    val listening: Boolean = false,
    val configuration: LinuxDnsConfiguration = LinuxDnsConfiguration.UNKNOWN,
    val resolver: LinuxResolverStatus = LinuxResolverStatus.UNKNOWN,
    val originalSaved: Boolean = false,
    val requestedServers: List<String> = emptyList(),
    val automaticHttps: Boolean = false
) : java.io.Serializable

/** App-context observer. Session/service ownership can later be moved without
 * changing resolver files or selecting a different execution backend. */
internal object LinuxGuestDns {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tracked = mutableSetOf<LinuxTerminalRuntime>()
    private var termuxTracked = false
    private val _states = MutableStateFlow<Map<LinuxTerminalRuntime, LinuxDnsState>>(emptyMap())
    val states = _states.asStateFlow()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var manager: ConnectivityManager? = null
    private var network: Network? = null
    private var snapshot = LinuxNetworkSnapshot()
    private var refreshQueued = false
    private val proxyLock = Any()
    private var httpsProxy: LinuxHttpsProxy? = null
    private var revision = 0L
    private val _revisions = MutableStateFlow(0L)
    val revisions = _revisions.asStateFlow()
    private fun bumpRevision() {
        revision++
        _revisions.value = revision
    }

    private fun caps(s: LinuxNetworkSnapshot, n: Network, c: NetworkCapabilities): LinuxNetworkSnapshot {
        val transports = buildSet {
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add(LinuxNetworkTransport.WIFI)
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add(LinuxNetworkTransport.CELLULAR)
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add(LinuxNetworkTransport.VPN)
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add(LinuxNetworkTransport.ETHERNET)
            if (isEmpty()) add(LinuxNetworkTransport.OTHER)
        }
        return s.capabilities(n.networkHandle, c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), transports)
    }
    private fun links(s: LinuxNetworkSnapshot, n: Network, p: LinkProperties): LinuxNetworkSnapshot {
        val raw = p.dnsServers.mapNotNull { it.hostAddress }
        val addresses = LinuxGuestDnsFiles.normalizeServers(raw)
        val privateDns = when {
            p.privateDnsServerName != null -> LinuxPrivateDns.STRICT
            p.isPrivateDnsActive -> LinuxPrivateDns.OPPORTUNISTIC
            else -> LinuxPrivateDns.OFF
        }
        return s.links(n.networkHandle, addresses, privateDns, p.interfaceName, p.nat64Prefix?.toString(),
            p.linkAddresses.any { it.address is java.net.Inet4Address },
            p.linkAddresses.any { it.address is java.net.Inet6Address && !it.address.isLinkLocalAddress },
            raw.count { LinuxGuestDnsFiles.normalizeServers(listOf(it)).isEmpty() },
            LinuxGuestDnsFiles.normalizeDomains(p.domains.orEmpty().split(Regex("\\s+"))))
    }

    private fun prefs(context: Context) = context.getSharedPreferences("independent-linux-dns", Context.MODE_PRIVATE)
    private fun setting(context: Context, distro: LinuxTerminalRuntime) =
        LinuxGuestDnsFiles.readPolicy(LinuxEnvironmentManager.rootfs(context, distro)) {
            prefs(context).getString(distro.container, null)
        }
    private fun save(context: Context, distro: LinuxTerminalRuntime, value: String?) {
        LinuxGuestDnsFiles.writePolicy(LinuxEnvironmentManager.rootfs(context, distro), value)
        bumpRevision()
    }

    private fun changed(context: Context, value: LinuxNetworkSnapshot) {
        if (snapshot == value) return
        snapshot = value
        bumpRevision()
        scheduleRefresh(context)
    }

    /** Sample the normal host resolver once during new environment provisioning.
     * Use the app's assigned network, including VPN DNS; do not force public DNS. */
    fun initialNetwork(context: Context): LinuxNetworkSnapshot = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return LinuxNetworkSnapshot()
        val active = cm.activeNetwork ?: return LinuxNetworkSnapshot(present = false)
        val properties = cm.getLinkProperties(active) ?: return LinuxNetworkSnapshot()
        if (cm.activeNetwork != active) return LinuxNetworkSnapshot()
        links(LinuxNetworkSnapshot().available(active.networkHandle), active, properties)
    }.getOrDefault(LinuxNetworkSnapshot())

    private fun seed(cm: ConnectivityManager) {
        // Only outside callbacks; verify the default did not change while sampling.
        try {
            val n = cm.activeNetwork
            var next = if (n == null) LinuxNetworkSnapshot(present = false)
                else LinuxNetworkSnapshot().available(n.networkHandle)
            if (n != null) {
                cm.getNetworkCapabilities(n)?.let { next = caps(next, n, it) }
                cm.getLinkProperties(n)?.let { next = links(next, n, it) }
            }
            if (cm.activeNetwork != n) { network = null; snapshot = LinuxNetworkSnapshot() }
            else { network = n; snapshot = next }
        } catch (_: Exception) { network = null; snapshot = LinuxNetworkSnapshot() }
        bumpRevision()
    }

    private fun observe(context: Context) {
        // Once registered, callbacks are authoritative; never overwrite their
        // ordered state by querying ConnectivityManager on every launch.
        if (callback != null) return
        val cm = context.getSystemService(ConnectivityManager::class.java)
        if (cm == null) { network = null; snapshot = LinuxNetworkSnapshot(); bumpRevision(); return }
        manager = cm
        val listener = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(value: Network) = synchronized(lock) {
                if (callback !== this) return@synchronized
                network = value
                changed(context, snapshot.available(value.networkHandle))
            }
            override fun onCapabilitiesChanged(value: Network, capabilities: NetworkCapabilities) = synchronized(lock) {
                if (callback !== this || network != value) return@synchronized
                changed(context, caps(snapshot, value, capabilities))
            }
            override fun onLinkPropertiesChanged(value: Network, properties: LinkProperties) = synchronized(lock) {
                if (callback !== this || network != value) return@synchronized
                changed(context, links(snapshot, value, properties))
            }
            override fun onBlockedStatusChanged(value: Network, blocked: Boolean) = synchronized(lock) {
                if (callback !== this || network != value) return@synchronized
                changed(context, snapshot.blocked(value.networkHandle, blocked))
            }
            override fun onLost(value: Network) = synchronized(lock) {
                if (callback !== this || network != value) return@synchronized
                network = null
                changed(context, snapshot.lost(value.networkHandle))
            }
        }
        try {
            callback = listener
            cm.registerDefaultNetworkCallback(listener)
        } catch (error: Exception) {
            callback = null
            Log.w("LinuxGuestDns", "Default network observation unavailable", error)
        }
        seed(cm)
    }

    private fun prune(context: Context) {
        tracked.retainAll(tracked.filter { LinuxEnvironmentManager.installed(context, it) }.toSet())
        _states.value = _states.value.filterKeys { it in tracked }
        if (tracked.isEmpty() && !termuxTracked) stopLocked()
    }
    private fun stopLocked() {
        val old = callback
        callback = null
        if (old != null) runCatching { manager?.unregisterNetworkCallback(old) }
        manager = null
        network = null
        snapshot = LinuxNetworkSnapshot()
        bumpRevision()
    }
    fun unregister(distro: LinuxTerminalRuntime) = synchronized(lock) {
        tracked.remove(distro)
        _states.value = _states.value - distro
        if (tracked.isEmpty() && !termuxTracked) stopLocked()
    }
    /** Read the latest service reference set while holding the DNS lock.
     * A delayed reconcile must not remove a newly registered environment. */
    fun retainOnly(desired: () -> Set<LinuxTerminalRuntime>) = synchronized(lock) {
        val keep = desired()
        tracked.retainAll(keep)
        _states.value = _states.value.filterKeys { it in tracked }
        if (tracked.isEmpty() && !termuxTracked && callback != null) stopLocked()
    }

    fun stop() = synchronized(lock) {
        tracked.clear()
        termuxTracked = false
        _states.value = emptyMap()
        synchronized(proxyLock) {
            httpsProxy?.close()
            httpsProxy = null
        }
        stopLocked()
    }

    private fun scheduleRefresh(context: Context) {
        if (refreshQueued) return
        refreshQueued = true
        scope.launch {
            synchronized(lock) {
                refreshQueued = false
                prune(context)
                // No captured DNS snapshot: the disk write always sees the latest
                // serialized event and current per-environment setting.
                tracked.toList().forEach { refresh(context, it) }
                if (termuxTracked) refreshTermux(context)
            }
        }
    }

    /** One subscription for the installed Termux prefix, sharing the Android
     * network callback with independent Linux. No polling or launch-time repair. */
    fun observeTermux(context: Context) = synchronized(lock) {
        check(RuntimeHostService.isRuntimeProcess(context))
        if (!LocalEnvironmentManager.isTermuxInstalled(context)) return@synchronized
        termuxTracked = true
        observe(context)
        refreshTermux(context)
    }

    private fun refreshTermux(context: Context) {
        val addresses = snapshot.directServers(null)
        if (addresses.isEmpty()) return
        runCatching {
            val directory = LinuxEnvironmentLease.prepareTermuxPersistenceLease(context)
            LinuxEnvironmentLease.useDirectory(directory).use {
                if (!LocalEnvironmentManager.isTermuxInstalled(context)) return@use
                LinuxEnvironmentLease.dnsWriteTermux(context).use {
                    val prefix = LocalEnvironmentManager.getPrefixDir(context)
                    LinuxGuestDnsFiles.updateTermux(prefix, addresses, snapshot.searchDomains)
                    // Normally glibc follows the prefix's resolv.conf symlink.
                    // Update only an independent regular/missing fallback file.
                    val glibc = java.io.File(prefix, "glibc")
                    val resolver = java.io.File(glibc, "etc/resolv.conf")
                    if (!java.nio.file.Files.isSymbolicLink(resolver.toPath()) && resolver.parentFile?.isDirectory == true)
                        LinuxGuestDnsFiles.updateTermux(glibc, addresses, snapshot.searchDomains)
                }
            }
        }.onFailure { Log.w("LinuxGuestDns", "Termux resolver refresh unavailable", it) }
    }

    fun prepare(context: Context, distro: LinuxTerminalRuntime): LinuxDnsState = synchronized(lock) {
        val app = context.applicationContext
        check(RuntimeHostService.isRuntimeProcess(app)) { "DNS writer belongs to the runtime process" }
        prune(app)
        require(LinuxEnvironmentManager.installed(app, distro)) { "Linux environment not installed" }
        tracked.add(distro)
        observe(app)
        refresh(app, distro)
    }

    /** Read the existing environment policy and the published app network.
     * A cold launch may sample link configuration once, without a network test. */
    fun requiresAndroidHttps(context: Context, distro: LinuxTerminalRuntime): Boolean {
        val policy = runCatching { setting(context, distro) }.getOrElse { return false }
        if (policy == "android") return true
        if (policy != null) return false
        val observed = if (RuntimeHostService.isRuntimeProcess(context)) states.value[distro]
            else RuntimeHostClient.dns.value[distro]
        observed?.network?.takeIf { it.linkKnown || it.present == false }?.let { return it.requiresAndroidHttps }
        return runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val active = cm.activeNetwork ?: return false
            val properties = cm.getLinkProperties(active) ?: return false
            cm.activeNetwork == active && (properties.isPrivateDnsActive ||
                properties.privateDnsServerName != null ||
                LinuxGuestDnsFiles.normalizeServers(properties.dnsServers.mapNotNull { it.hostAddress }).isEmpty())
        }.getOrDefault(false)
    }

    fun systemHttpsEnabled(state: LinuxDnsState): Boolean =
        state.mode == LinuxDnsMode.ANDROID || state.automaticHttps

    fun prepareLaunchProxy(context: Context, distro: LinuxTerminalRuntime): String? = synchronized(proxyLock) {
        check(RuntimeHostService.isRuntimeProcess(context))
        if (!requiresAndroidHttps(context, distro)) return@synchronized null
        sharedLaunchProxyLocked()
    }

    /** The same Android resolver-backed tunnel serves Termux's Linux binaries.
     * It is owned by the runtime service, not by a distro's DNS subscription. */
    fun prepareTermuxLaunchProxy(context: Context): String? = synchronized(proxyLock) {
        check(RuntimeHostService.isRuntimeProcess(context)) { "HTTPS transport belongs to the runtime process" }
        sharedLaunchProxyLocked()
    }

    private fun sharedLaunchProxyLocked(): String? {
        // Failure must not prevent launching offline tools or shells.
        val proxy = httpsProxy?.takeIf { it.isAlive } ?: try {
                httpsProxy?.close()
                httpsProxy = null
                LinuxHttpsProxy.start().also { httpsProxy = it }
            }
            catch (error: Exception) {
                Log.w("LinuxGuestDns", "Android HTTPS transport unavailable: " + error.javaClass.simpleName)
                return null
            }
        return proxy.endpoint
    }

    private fun normalize(servers: List<String>?): List<String>? = servers?.let {
        require(it.isNotEmpty() && it.size <= 3 && it.all { address ->
            LinuxGuestDnsFiles.normalizeServers(listOf(address)).isNotEmpty()
        }) { "Provide one to three numeric IPv4/IPv6 DNS addresses" }
        LinuxGuestDnsFiles.normalizeServers(it)
    }

    fun configure(context: Context, distro: LinuxTerminalRuntime, servers: List<String>?): LinuxDnsState = synchronized(lock) {
        val app = context.applicationContext
        check(RuntimeHostService.isRuntimeProcess(app)) { "DNS writer belongs to the runtime process" }
        require(LinuxEnvironmentManager.installed(app, distro)) { "Linux environment not installed" }
        LinuxEnvironmentLease.dnsWrite(app, distro).use {
            require(LinuxEnvironmentManager.installed(app, distro)) { "Environment changed during DNS request" }
            require(LinuxGuestDnsFiles.ownership(LinuxEnvironmentManager.rootfs(app, distro)) ==
                LinuxGuestDnsFiles.Result.MANAGED) { "Guest owns resolver; explicit takeover required" }
            save(app, distro, normalize(servers)?.joinToString(","))
        }
        prepare(app, distro)
    }

    fun guest(context: Context, distro: LinuxTerminalRuntime, androidTransport: Boolean = false): LinuxDnsState = synchronized(lock) {
        check(RuntimeHostService.isRuntimeProcess(context)) { "DNS writer belongs to the runtime process" }
        require(LinuxEnvironmentManager.installed(context, distro)) { "Linux environment not installed" }
        LinuxEnvironmentLease.dnsWrite(context, distro).use {
            require(LinuxEnvironmentManager.installed(context, distro)) { "Environment changed during DNS request" }
            save(context, distro, if (androidTransport) "android" else "guest")
        }
        prepare(context, distro)
    }

    /** Explicit user operation. Save original bytes/link first, then adopt. */
    fun takeover(context: Context, distro: LinuxTerminalRuntime, servers: List<String>?): LinuxDnsState = synchronized(lock) {
        val app = context.applicationContext
        check(RuntimeHostService.isRuntimeProcess(app)) { "DNS writer belongs to the runtime process" }
        require(LinuxEnvironmentManager.installed(app, distro)) { "Linux environment not installed" }
        val manual = normalize(servers)
        tracked.add(distro)
        observe(app)
        val root = LinuxEnvironmentManager.rootfs(app, distro)
        val addresses = snapshot.directServers(manual)
        require(addresses.isNotEmpty()) { "No usable DNS addresses; enter explicit servers or retain guest DNS" }
        // A failed preference commit must not resume automatic writes after takeover.
        LinuxEnvironmentLease.dnsWrite(app, distro).use {
            require(LinuxEnvironmentManager.installed(app, distro)) { "Environment changed during DNS request" }
            save(app, distro, "guest")
            check(LinuxGuestDnsFiles.takeover(root, addresses, if (manual == null) snapshot.searchDomains else emptyList()) ==
                LinuxGuestDnsFiles.Result.MANAGED) { "Unsafe resolver path" }
            save(app, distro, manual?.joinToString(","))
        }
        refresh(app, distro)
    }

    fun restore(context: Context, distro: LinuxTerminalRuntime): LinuxDnsState = synchronized(lock) {
        check(RuntimeHostService.isRuntimeProcess(context)) { "DNS writer belongs to the runtime process" }
        require(LinuxEnvironmentManager.installed(context, distro)) { "Linux environment not installed" }
        // Persist Guest mode first so even an interrupted restore cannot
        // automatically adopt an originally absent resolver again.
        LinuxEnvironmentLease.dnsWrite(context, distro).use {
            require(LinuxEnvironmentManager.installed(context, distro)) { "Environment changed during DNS request" }
            save(context, distro, "guest")
            LinuxGuestDnsFiles.restore(LinuxEnvironmentManager.rootfs(context, distro))
        }
        prepare(context, distro)
    }

    internal data class QueryTarget(val network: Network, val revision: Long)
    fun prepareInspection(context: Context, distro: LinuxTerminalRuntime): Pair<LinuxDnsState, QueryTarget?> =
        synchronized(lock) { prepare(context, distro) to queryTarget() }
    fun queryTarget(): QueryTarget? = synchronized(lock) {
        network?.takeIf { callback != null && snapshot.present == true && snapshot.blocked == false }?.let { QueryTarget(it, revision) }
    }
    fun isCurrent(target: QueryTarget): Boolean = synchronized(lock) {
        network == target.network && revision == target.revision
    }

    private fun refresh(context: Context, distro: LinuxTerminalRuntime): LinuxDnsState {
        val root = LinuxEnvironmentManager.rootfs(context, distro)
        val result = try {
            LinuxEnvironmentLease.dnsWrite(context, distro).use {
            require(LinuxEnvironmentManager.installed(context, distro)) { "Environment unavailable or maintenance pending" }
            val stored = setting(context, distro)
            val androidTransport = stored == "android"
            val guest = stored == "guest" || androidTransport
            val manual = stored?.takeUnless { guest }?.split(',')?.let(LinuxGuestDnsFiles::normalizeServers)
            val addresses = snapshot.directServers(manual)
            val mode = when {
                androidTransport -> LinuxDnsMode.ANDROID
                guest -> LinuxDnsMode.GUEST
                manual != null -> LinuxDnsMode.MANUAL
                else -> LinuxDnsMode.AUTO
            }
            val outcome = if (guest) LinuxGuestDnsFiles.Result.GUEST_OWNED else LinuxGuestDnsFiles.update(root, addresses, if (manual == null) snapshot.searchDomains else emptyList())
            val resolver = LinuxResolverStatus.valueOf(LinuxGuestDnsFiles.resolver(root).name)
            val configured = if (outcome == LinuxGuestDnsFiles.Result.MANAGED)
                LinuxGuestDnsFiles.configuredServers(root) else emptyList()
            val diagnostic = when {
                androidTransport -> "Android HTTPS compatibility enabled; native DNS remains guest-managed"
                stored == null && snapshot.requiresAndroidHttps ->
                    "Android system DNS used for HTTPS compatibility; raw Linux DNS remains separate"
                outcome == LinuxGuestDnsFiles.Result.UNSAFE_PATH -> "Guest resolver directory is missing or unsafe"
                resolver == LinuxResolverStatus.BROKEN_LINK -> "Broken guest resolver symbolic link; explicit repair available"
                outcome == LinuxGuestDnsFiles.Result.GUEST_OWNED && !snapshot.directAllowed ->
                    "Guest resolver preserved; Android DNS policy is not enforced inside guest programs"
                outcome == LinuxGuestDnsFiles.Result.GUEST_OWNED -> "Guest resolver preserved"
                snapshot.present == false -> "No default network"
                snapshot.blocked == true -> "Android reports network access blocked"
                manual != null -> null
                addresses.isEmpty() && !snapshot.directAllowed ->
                    "Android DNS policy differs from native Linux DNS; existing resolver preserved. Use explicit Android HTTPS compatibility if needed."
                configured.isEmpty() -> "No usable configured DNS servers; set DNS or enable Android HTTPS compatibility"
                else -> null
            }
            LinuxDnsState(
                when (outcome) {
                    LinuxGuestDnsFiles.Result.MANAGED -> mode
                    LinuxGuestDnsFiles.Result.GUEST_OWNED -> if (androidTransport) LinuxDnsMode.ANDROID else LinuxDnsMode.GUEST
                    LinuxGuestDnsFiles.Result.UNSAFE_PATH -> LinuxDnsMode.UNAVAILABLE
                }, configured,
                snapshot.present, diagnostic, snapshot, callback != null,
                when (outcome) {
                    LinuxGuestDnsFiles.Result.MANAGED -> if (configured.isNotEmpty()) LinuxDnsConfiguration.WRITTEN else LinuxDnsConfiguration.UNAVAILABLE
                    LinuxGuestDnsFiles.Result.GUEST_OWNED -> LinuxDnsConfiguration.GUEST
                    LinuxGuestDnsFiles.Result.UNSAFE_PATH -> LinuxDnsConfiguration.UNAVAILABLE
                }, resolver, LinuxGuestDnsFiles.hasBackup(root), manual.orEmpty(),
                automaticHttps = stored == null && snapshot.requiresAndroidHttps)
            }
        } catch (error: Exception) {
            Log.w("LinuxGuestDns", "Guest DNS update failed", error)
            LinuxDnsState(LinuxDnsMode.UNAVAILABLE, defaultNetworkPresent = snapshot.present,
                diagnostic = error.message ?: "Guest DNS update failed", network = snapshot, listening = callback != null,
                configuration = LinuxDnsConfiguration.UNAVAILABLE)
        }
        _states.value = _states.value + (distro to result)
        return result
    }
}
