package com.agclio.data.local

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Centralized Android network adaptation for GitHub raw/release downloads and metadata fetches:
 * - IPv4-preferred DNS (avoids 5G IPv6 blackhole stalls on OkHttp 4.x where Happy Eyeballs is absent).
 * - Shared ConnectionPool with automatic socket eviction on Wi-Fi / 5G / VPN handovers.
 * - Fast-failover route list (Direct GitHub first, then verified acceleration mirrors) for
 *   GitHub raw and release download URLs. Callers downloading binaries MUST keep SHA-256 or
 *   Android APK signature verification enabled.
 */
object GitHubNetworkHelper {

    private const val TAG = "GitHubNetworkHelper"

    data class Route(val label: String, val url: String)

    private val ACCELERATION_MIRRORS: List<Pair<String, String>> = listOf(
        "gh-proxy.com" to "https://gh-proxy.com/",
        "hk.gh-proxy.com" to "https://hk.gh-proxy.com/",
        "ghfast.top" to "https://ghfast.top/"
    )

    val ipv4PreferredDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
    }

    val sharedConnectionPool: ConnectionPool = ConnectionPool(5, 3, TimeUnit.MINUTES)

    /** Short timeouts without hidden retries for JSON manifests and HEAD probes. */
    val metadataClient: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectionPool(sharedConnectionPool)
            .dns(ipv4PreferredDns)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** Fast-failover client for large release downloads; callers handle route failover and Range resume. */
    val downloadClient: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectionPool(sharedConnectionPool)
            .dns(ipv4PreferredDns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** Standard API client with IPv4 preference and shared pool (e.g. api.github.com). */
    val apiClient: OkHttpClient by lazy {
        SharedHttpClient.root.newBuilder()
            .connectionPool(sharedConnectionPool)
            .dns(ipv4PreferredDns)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val observerRegistered = AtomicBoolean(false)

    /**
     * Evicts idle pooled sockets whenever the default Android network or VPN transport changes,
     * preventing OkHttp from stalling on dead sockets left over from a previous interface.
     */
    fun observeNetworkChanges(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        if (!observerRegistered.compareAndSet(false, true)) return
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                @Volatile
                private var lastNetworkId: String? = null
                @Volatile
                private var lastVpnState: Boolean? = null

                override fun onAvailable(network: Network) {
                    val id = network.toString()
                    if (lastNetworkId != null && lastNetworkId != id) {
                        sharedConnectionPool.evictAll()
                        Log.d(TAG, "Default network changed ($lastNetworkId -> $id); evicted idle sockets")
                    }
                    lastNetworkId = id
                }

                override fun onLost(network: Network) {
                    sharedConnectionPool.evictAll()
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    val hasVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    if (lastVpnState != null && lastVpnState != hasVpn) {
                        sharedConnectionPool.evictAll()
                        Log.d(TAG, "VPN transport toggled ($lastVpnState -> $hasVpn); evicted idle sockets")
                    }
                    lastVpnState = hasVpn
                }
            })
        }.onFailure {
            observerRegistered.set(false)
            Log.w(TAG, "Failed to register network change observer: ${it.message}")
        }
    }

    fun buildRoutes(directUrl: String): List<Route> = buildList {
        add(Route("GitHub 直连", directUrl))
        if (directUrl.startsWith("https://github.com/") || directUrl.startsWith("https://raw.githubusercontent.com/")) {
            ACCELERATION_MIRRORS.forEach { (label, prefix) ->
                add(Route(label, prefix + directUrl))
            }
        }
    }

    fun fetchTextWithFailover(
        directUrl: String,
        userAgent: String = "Agclio-Android",
        acceptHeader: String? = null,
        noCache: Boolean = true
    ): Result<String> {
        val routes = buildRoutes(directUrl)
        var lastError: Exception? = null
        val failures = mutableListOf<String>()
        for (route in routes) {
            try {
                val builder = Request.Builder()
                    .url(route.url)
                    .header("User-Agent", userAgent)
                if (!acceptHeader.isNullOrBlank()) builder.header("Accept", acceptHeader)
                if (noCache) builder.header("Cache-Control", "no-cache")
                metadataClient.newCall(builder.build()).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val text = resp.body?.string()
                        if (text != null) return Result.success(text)
                        lastError = IllegalStateException("Empty response body")
                    } else {
                        lastError = IllegalStateException("HTTP ${resp.code}")
                    }
                }
            } catch (e: Exception) {
                lastError = e
            }
            lastError?.let { failures += "${route.label}: ${it.message ?: it.javaClass.simpleName}" }
        }
        return Result.failure(IllegalStateException(failures.joinToString("; "), lastError))
    }

    fun headProbeWithFailover(
        directUrl: String,
        userAgent: String = "Agclio-Android"
    ): Boolean {
        for (route in buildRoutes(directUrl)) {
            val ok = runCatching {
                val req = Request.Builder()
                    .url(route.url)
                    .head()
                    .header("User-Agent", userAgent)
                    .build()
                metadataClient.newCall(req).execute().use { it.isSuccessful || it.isRedirect }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    /**
     * Downloads a file with automatic mirror failover and HTTP Range resume.
     * Throws on total failure.
     */
    fun downloadFileWithFailover(
        directUrl: String,
        destination: File,
        userAgent: String = "Agclio-Android",
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ) {
        val routes = buildRoutes(directUrl)
        var lastError: Exception? = null
        val failures = mutableListOf<String>()
        for (route in routes) {
            try {
                val existing = if (destination.exists() && destination.length() > 0L) destination.length() else 0L
                val builder = Request.Builder()
                    .url(route.url)
                    .header("User-Agent", userAgent)
                if (existing > 0L) builder.header("Range", "bytes=$existing-")
                downloadClient.newCall(builder.build()).execute().use { resp ->
                    if (resp.code == 416 && destination.exists()) {
                        destination.delete()
                        lastError = IllegalStateException("HTTP 416 Range mismatch")
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        lastError = IllegalStateException("HTTP ${resp.code}")
                        return@use
                    }
                    val body = resp.body ?: run {
                        lastError = IllegalStateException("Empty response body")
                        return@use
                    }
                    val isResume = resp.code == 206 && existing > 0L
                    val offset = if (isResume) existing else 0L
                    val len = body.contentLength()
                    val total = when {
                        isResume && len > 0L -> offset + len
                        len > 0L -> len
                        else -> -1L
                    }
                    var downloaded = offset
                    val buffer = ByteArray(64 * 1024)
                    FileOutputStream(destination, isResume).use { out ->
                        body.byteStream().use { input ->
                            var read: Int
                            while (input.read(buffer).also { read = it } != -1) {
                                out.write(buffer, 0, read)
                                downloaded += read
                                onProgress?.invoke(downloaded, total)
                            }
                            out.flush()
                        }
                    }
                    return
                }
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Download route failed (${route.label}): ${e.message}")
            }
            lastError?.let { failures += "${route.label}: ${it.message ?: it.javaClass.simpleName}" }
        }
        throw IllegalStateException(failures.joinToString("; "), lastError)
    }
}
