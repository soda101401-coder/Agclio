package com.agclio.data.remote

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.ArrayDeque

/**
 * Network access validation, LAN interface discovery, and per-IP auth rate limiting
 * for [ExternalMcpGateway]. Pure JVM so all security invariants are unit-testable.
 */
internal object ExternalMcpAccess {
    private const val RATE_LIMIT_WINDOW_MS = 60_000L
    private const val RATE_LIMIT_MAX_FAILURES = 10

    /**
     * Returns true if [address] is loopback, RFC1918 private, CGNAT/Tailscale (100.64.0.0/10),
     * IPv6 link-local (fe80::/10), IPv6 ULA (fc00::/7), or an IPv4-mapped IPv6 address in those ranges.
     */
    fun isPrivateOrLanAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress) return true
        val bytes = address.address
        return when (bytes.size) {
            4 -> isPrivateIpv4(bytes)
            16 -> isPrivateIpv6(bytes)
            else -> false
        }
    }

    private fun isPrivateIpv4(b: ByteArray): Boolean {
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return when {
            b0 == 127 -> true                              // 127.0.0.0/8 loopback
            b0 == 10 -> true                               // 10.0.0.0/8 RFC1918
            b0 == 172 && b1 in 16..31 -> true              // 172.16.0.0/12 RFC1918
            b0 == 192 && b1 == 168 -> true                 // 192.168.0.0/16 RFC1918
            b0 == 100 && b1 in 64..127 -> true             // 100.64.0.0/10 CGNAT / Tailscale
            b0 == 169 && b1 == 254 -> true                 // 169.254.0.0/16 link-local
            else -> false
        }
    }

    private fun isPrivateIpv6(b: ByteArray): Boolean {
        // IPv4-mapped IPv6 (::ffff:a.b.c.d)
        var isV4Mapped = true
        for (i in 0 until 10) {
            if (b[i].toInt() != 0) {
                isV4Mapped = false
                break
            }
        }
        if (isV4Mapped && (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF) {
            return isPrivateIpv4(byteArrayOf(b[12], b[13], b[14], b[15]))
        }
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        // fc00::/7 Unique Local Address (ULA)
        if ((b0 and 0xFE) == 0xFC) return true
        // fe80::/10 Link-Local
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
        return false
    }

    /**
     * Validates HTTP Host header against DNS rebinding.
     * Loopback mode strictly allows `127.0.0.1:port`, `localhost:port`, and `[::1]:port`.
     * LAN mode additionally accepts private/LAN IP literals bound on this device (never arbitrary public domains).
     */
    fun isValidHostHeader(
        hostHeader: String,
        boundPort: Int,
        lanEnabled: Boolean,
        allowedLanHosts: Set<String> = emptySet()
    ): Boolean {
        val raw = hostHeader.trim().lowercase()
        val expectedSuffix = ":$boundPort"
        if (!raw.endsWith(expectedSuffix)) return false
        val hostOnly = raw.removeSuffix(expectedSuffix)
        if (hostOnly == "127.0.0.1" || hostOnly == "localhost" || hostOnly == "[::1]") {
            return !lanEnabled || allowedLanHosts.any { parseIpLiteralOrNull(it)?.isLoopbackAddress == true }
        }
        if (!lanEnabled) return false

        val unbracketed = if (hostOnly.startsWith("[") && hostOnly.endsWith("]")) {
            hostOnly.substring(1, hostOnly.length - 1)
        } else {
            hostOnly
        }
        val parsed = parseIpLiteralOrNull(unbracketed) ?: return false
        return isPrivateOrLanAddress(parsed) && allowedLanHosts.any { allowed ->
            parseIpLiteralOrNull(allowed) == parsed
        }
    }

    /** Parses an IPv4 or IPv6 literal without triggering DNS resolution. */
    fun parseIpLiteralOrNull(host: String): InetAddress? {
        if (host.isEmpty() || host.length > 64) return null
        val isIpv4Candidate = host.all { it in '0'..'9' || it == '.' } && host.count { it == '.' } == 3
        val isIpv6Candidate = ':' in host && host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        if (isIpv4Candidate) {
            val octets = host.split('.').map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return null }
            return InetAddress.getByAddress(octets.map(Int::toByte).toByteArray())
        }
        if (!isIpv6Candidate) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
    }

    /**
     * Enumerates active private/LAN addresses on this device, prioritizing IPv4 RFC1918/Tailscale
     * addresses so users get the cleanest LAN URL first.
     */
    fun enumerateLanAddresses(): List<String> {
        val v4 = mutableListOf<String>()
        val v6 = mutableListOf<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isPointToPoint && !nif.name.startsWith("tun") && !nif.name.startsWith("tailscale")) {
                    continue
                }
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr.isLoopbackAddress || !isPrivateOrLanAddress(addr)) continue
                    val host = addr.hostAddress?.substringBefore('%')?.trim().orEmpty()
                    if (host.isEmpty()) continue
                    when (addr) {
                        is Inet4Address -> if (host !in v4) v4.add(host)
                        is Inet6Address -> if (host !in v6) v6.add(host)
                    }
                }
            }
        }
        v4.sortWith(compareBy<String>({ ipv4Priority(it) }, { it }))
        return v4 + v6
    }

    private fun ipv4Priority(ip: String): Int = when {
        ip.startsWith("192.168.") -> 0
        ip.startsWith("10.") -> 1
        ip.startsWith("172.") -> 2
        ip.startsWith("100.") -> 3
        else -> 4
    }

    fun formatUrl(host: String, port: Int): String =
        if (':' in host && !host.startsWith("[")) "http://[$host]:$port/mcp"
        else "http://$host:$port/mcp"

    /**
     * Sliding-window per-IP authentication failure limiter (10 failures / 60s -> HTTP 429).
     */
    class AuthRateLimiter(
        private val maxFailures: Int = RATE_LIMIT_MAX_FAILURES,
        private val windowMs: Long = RATE_LIMIT_WINDOW_MS,
        private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
    ) {
        private val failuresByIp = HashMap<String, ArrayDeque<Long>>()

        @Synchronized
        fun retryAfterSeconds(ip: String): Int? {
            val now = clockMs()
            val queue = failuresByIp[ip] ?: return null
            prune(queue, now)
            if (queue.isEmpty()) {
                failuresByIp.remove(ip)
                return null
            }
            if (queue.size < maxFailures) return null
            val oldest = queue.peekFirst() ?: return 1
            val remainingMs = (oldest + windowMs - now).coerceAtLeast(1_000L)
            return ((remainingMs + 999L) / 1_000L).toInt().coerceAtLeast(1)
        }

        @Synchronized
        fun recordFailure(ip: String) {
            val now = clockMs()
            val queue = failuresByIp.getOrPut(ip) { ArrayDeque() }
            prune(queue, now)
            queue.addLast(now)
            if (failuresByIp.size > 256) {
                val iter = failuresByIp.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    prune(entry.value, now)
                    if (entry.value.isEmpty()) iter.remove()
                }
            }
        }

        @Synchronized
        fun clear() {
            failuresByIp.clear()
        }

        private fun prune(queue: ArrayDeque<Long>, now: Long) {
            val cutoff = now - windowMs
            while (queue.peekFirst()?.let { it <= cutoff } == true) {
                queue.removeFirst()
            }
        }
    }
}
