package com.agclio.data.local

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android-side HTTPS CONNECT and SOCKS5 CONNECT transport for Linux programs. The host resolves names
 * with the normal Android resolver and never terminates TLS. A per-service credential
 * restricts access to app-owned launches; no provider secrets are inspected or logged.
 */
internal class LinuxHttpsProxy private constructor(private val listener: ServerSocket) : Closeable {
    private val secret = ByteArray(32).also(SecureRandom()::nextBytes)
        .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    private val authorization = Base64.getEncoder().encodeToString("agclio:$secret".toByteArray())
    val endpoint = "http://agclio:$secret@127.0.0.1:${listener.localPort}"
    private val closed = AtomicBoolean(false)
    val isAlive: Boolean get() = !closed.get() && !listener.isClosed && acceptThread.isAlive
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val slots = Semaphore(32)
    private val workers = ThreadPoolExecutor(
        64,
        64,
        120L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
    ) { task ->
        Thread(task, "linux-https-tunnel").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
    private val acceptThread = Thread(::acceptLoop, "linux-https-listener").apply {
        isDaemon = true
        start()
    }

    private fun release(socket: Socket) {
        sockets.remove(socket)
        runCatching { socket.close() }
    }

    private fun track(socket: Socket): Socket {
        sockets.add(socket)
        if (closed.get()) release(socket)
        return socket
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val client = try { listener.accept() } catch (_: Exception) { break }
            if (!slots.tryAcquire()) { client.close(); continue }
            track(client)
            try {
                workers.execute {
                    try { handle(client) }
                    finally { release(client); slots.release() }
                }
            } catch (_: Exception) {
                release(client)
                slots.release()
            }
        }
    }

    private fun readHeader(input: BufferedInputStream): String? {
        val bytes = ByteArrayOutputStream()
        var tail = 0
        repeat(16 * 1024) {
            val value = input.read()
            if (value < 0) return null
            bytes.write(value)
            tail = (tail shl 8) or value
            if (tail == 0x0d0a0d0a) return bytes.toString(Charsets.ISO_8859_1.name())
        }
        return null
    }

    private fun reply(client: Socket, status: String, headers: String = "") {
        client.getOutputStream().apply {
            write(("HTTP/1.1 $status\r\n$headers\r\n").toByteArray(Charsets.US_ASCII))
            flush()
        }
    }

    private fun connect(host: String, port: Int): Socket {
        // java.net resolves via the Android app's default network (including VPN and
        // Private DNS), not through the guest's glibc resolv.conf or a public DNS.
        val addresses = InetAddress.getAllByName(host)
            .sortedBy { if (it is Inet4Address) 0 else 1 }
        val deadline = System.nanoTime() + 10_000_000_000L
        for (address in addresses) {
            val remaining = (deadline - System.nanoTime()) / 1_000_000L
            if (remaining <= 0 || closed.get()) break
            val socket = track(Socket())
            try {
                socket.connect(InetSocketAddress(address, port), remaining.coerceIn(1, 2500).toInt())
                return socket
            } catch (_: Exception) { release(socket) }
        }
        throw java.io.IOException("Upstream connection failed")
    }

    private fun handle(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 10_000
            val input = BufferedInputStream(client.getInputStream())
            input.mark(1)
            val first = input.read()
            if (first < 0) return
            input.reset()
            if (first == 5) {
                val remote = openSocks(client, DataInputStream(input)) ?: return
                upstream = remote
                tunnel(client, input, remote)
                return
            }
            val header = readHeader(input) ?: return
            val lines = header.split("\r\n")
            val request = lines.first().split(' ')
            val auth = lines.drop(1).filter { it.substringBefore(':').equals("Proxy-Authorization", true) }
                .singleOrNull()?.substringAfter(':')?.trim().orEmpty()
            if (!auth.startsWith("Basic ", ignoreCase = true) ||
                !MessageDigest.isEqual(auth.substringAfter(' ').toByteArray(), authorization.toByteArray())) {
                reply(client, "407 Proxy Authentication Required", "Proxy-Authenticate: Basic realm=\"Agclio\"\r\nConnection: close\r\n")
                return
            }
            if (request.size != 3 || request[0] != "CONNECT" || request[2] !in setOf("HTTP/1.0", "HTTP/1.1")) {
                reply(client, "405 Method Not Allowed", "Connection: close\r\n")
                return
            }
            val uri = runCatching { URI("https://" + request[1]) }.getOrNull()
            val host = uri?.host
            val port = uri?.port ?: -1
            if (host.isNullOrBlank() || port !in 1..65535 || uri.rawUserInfo != null ||
                !uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) {
                reply(client, "400 Bad Request", "Connection: close\r\n")
                return
            }
            val remote = try { connect(host.removeSurrounding("[", "]"), port) }
                catch (_: Exception) {
                    reply(client, "502 Bad Gateway", "Connection: close\r\n")
                    return
                }
            upstream = remote
            reply(client, "200 Connection Established")
            tunnel(client, input, remote)
        } catch (_: Exception) {
            // Do not log target URLs, proxy credentials or tunnel contents.
        } finally {
            upstream?.let(::release)
        }
    }

    /** RFC 1928/1929: authenticated TCP CONNECT only, domain lookup on Android. */
    private fun openSocks(client: Socket, input: DataInputStream): Socket? {
        val output = client.getOutputStream()
        fun send(vararg bytes: Int) {
            output.write(bytes.map { it.toByte() }.toByteArray())
            output.flush()
        }
        fun readBytes(size: Int) = ByteArray(size).also(input::readFully)
        if (input.readUnsignedByte() != 5) return null
        val methods = readBytes(input.readUnsignedByte())
        if (2.toByte() !in methods) { send(5, 255); return null }
        send(5, 2)
        if (input.readUnsignedByte() != 1) return null
        val user = readBytes(input.readUnsignedByte())
        val password = readBytes(input.readUnsignedByte())
        val authenticated = MessageDigest.isEqual(user, "agclio".toByteArray()) and
            MessageDigest.isEqual(password, secret.toByteArray())
        send(1, if (authenticated) 0 else 1)
        if (!authenticated) return null
        fun result(code: Int) = send(5, code, 0, 1, 0, 0, 0, 0, 0, 0)
        if (input.readUnsignedByte() != 5) return null
        val command = input.readUnsignedByte()
        if (input.readUnsignedByte() != 0) return null
        if (command != 1) { result(7); return null }
        val host = when (input.readUnsignedByte()) {
            1 -> InetAddress.getByAddress(readBytes(4)).hostAddress
            3 -> readBytes(input.readUnsignedByte()).toString(Charsets.US_ASCII)
            4 -> InetAddress.getByAddress(readBytes(16)).hostAddress
            else -> { result(8); return null }
        }
        val port = input.readUnsignedShort()
        if (host.isNullOrBlank() || host.any { it.isISOControl() || it.isWhitespace() } || port == 0) {
            result(8); return null
        }
        val remote = try { connect(host, port) } catch (_: Exception) { result(4); return null }
        try { result(0) } catch (failure: Exception) { release(remote); throw failure }
        return remote
    }

    private fun tunnel(client: Socket, input: BufferedInputStream, remote: Socket) {
        client.soTimeout = 0
        val downstream = workers.submit {
                try {
                    remote.getInputStream().copyTo(client.getOutputStream())
                    client.shutdownOutput()
                } catch (_: Exception) {
                    release(client)
                    release(remote)
                }
            }
            try {
                input.copyTo(remote.getOutputStream())
                remote.shutdownOutput()
                downstream.get()
            } catch (_: Exception) {
                release(client)
                release(remote)
            }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { listener.close() }
        sockets.toList().forEach(::release)
        workers.shutdownNow()
    }

    companion object {
        // Launch plans and the Rust supervisor belong to their calling Android
        // process. Keep its endpoint independent of other bound services.
        private var processProxy: LinuxHttpsProxy? = null

        @Synchronized
        fun processEndpoint(): String {
            processProxy?.takeIf { it.isAlive }?.let { return it.endpoint }
            processProxy?.close()
            processProxy = null
            return start().also { processProxy = it }.endpoint
        }

        @Synchronized
        fun closeProcessEndpoint() {
            processProxy?.close()
            processProxy = null
        }

        fun start(): LinuxHttpsProxy {
            val listener = ServerSocket()
            try {
                listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                return LinuxHttpsProxy(listener)
            } catch (failure: Exception) {
                listener.close()
                throw failure
            }
        }

        fun hasExplicitProxy(overrides: Map<String, String>): Boolean =
            overrides.keys.any { it.uppercase() in setOf("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY") }

        /** Translate a direct Android system proxy, not the VPN itself.
         * No connection attempt, proxy discovery or PAC evaluation is performed. */
        fun systemEnvironment(context: android.content.Context, overrides: Map<String, String>): Map<String, String> {
            if (hasExplicitProxy(overrides)) return emptyMap()
            return runCatching {
                val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
                val proxy = cm?.defaultProxy ?: return emptyMap()
                val pac = proxy.pacFileUrl != null && proxy.pacFileUrl != android.net.Uri.EMPTY
                // Android publishes its loopback PAC interpreter's port once ready.
                // Reuse it rather than downloading/evaluating PAC or guessing a port.
                if (pac) pacEnvironment(proxy.port, overrides)
                else directEnvironment(proxy.host.orEmpty(), proxy.port, proxy.exclusionList.toList(), overrides)
            }.getOrDefault(emptyMap())
        }

        internal fun pacEnvironment(port: Int, overrides: Map<String, String>): Map<String, String> =
            directEnvironment("localhost", port, emptyList(), overrides)

        internal fun directEnvironment(host: String, port: Int, exclusions: List<String>,
            overrides: Map<String, String>): Map<String, String> {
            if (hasExplicitProxy(overrides) || host.isBlank() || port !in 1..65535) return emptyMap()
            val endpoint = runCatching { URI("http", null, host.removeSurrounding("[", "]"), port, null, null, null).toASCIIString() }
                .getOrNull() ?: return emptyMap()
            val noProxy = overrides.entries.firstOrNull { it.key.equals("NO_PROXY", true) }?.value
                ?: (listOf("localhost", "127.0.0.1", "::1") + exclusions.map { it.trim() }
                    .filter(String::isNotEmpty).map { if (it.startsWith("*.")) it.removePrefix("*") else it }).distinct().joinToString(",")
            return mapOf("HTTP_PROXY" to endpoint, "http_proxy" to endpoint,
                "HTTPS_PROXY" to endpoint, "https_proxy" to endpoint,
                "NO_PROXY" to noProxy, "no_proxy" to noProxy,
                "NODE_USE_ENV_PROXY" to (overrides["NODE_USE_ENV_PROXY"] ?: "1"))
        }

        /** Preserve explicitly configured proxies and keep callbacks on loopback. */
        fun environment(endpoint: String?, overrides: Map<String, String>): Map<String, String> {
            if (endpoint == null || hasExplicitProxy(overrides)) return emptyMap()
            val exclusions = overrides.entries.firstOrNull { it.key.equals("NO_PROXY", true) }?.value
                ?: "localhost,127.0.0.1,::1"
            val socks = "socks5h://" + endpoint.removePrefix("http://")
            return mapOf("HTTPS_PROXY" to endpoint, "https_proxy" to endpoint,
                // APT requires SOCKS for plain HTTP repositories. Do not advertise
                // it as a generic fallback to every CLI HTTP client.
                "AGCLIO_APT_PROXY" to socks,
                "NO_PROXY" to exclusions, "no_proxy" to exclusions,
                "NODE_USE_ENV_PROXY" to (overrides["NODE_USE_ENV_PROXY"] ?: "1"))
        }
    }
}
