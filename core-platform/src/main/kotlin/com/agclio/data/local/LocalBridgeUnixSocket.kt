package com.agclio.data.local

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory

/**
 * Process-local registry mapping active local Rust bridge loopback ports (`127.0.0.1:<port>`)
 * to their private `0600` Unix Domain Socket paths inside the app's private cache directory.
 *
 * When a local bridge session advertises a `unixSocket` path, OkHttp clients derived from
 * [SharedHttpClient.root] transparently upgrade loopback connections for that port to
 * [LocalSocket] while keeping remote hosts, non-bridge ports, and fallback TCP untouched.
 */
object LocalBridgeUnixSockets {
    private val portToSocketPath = ConcurrentHashMap<Int, String>()

    fun register(baseUrl: String?, unixSocketPath: String?) {
        val port = extractLoopbackPort(baseUrl) ?: return
        val normalized = unixSocketPath?.trim()?.takeIf { it.isNotEmpty() } ?: return
        portToSocketPath[port] = normalized
    }

    fun unregister(baseUrl: String?, unixSocketPath: String?) {
        val port = extractLoopbackPort(baseUrl) ?: return
        val normalized = unixSocketPath?.trim()?.takeIf { it.isNotEmpty() }
        if (normalized != null) {
            portToSocketPath.remove(port, normalized)
        } else {
            portToSocketPath.remove(port)
        }
    }

    fun socketPathForPort(port: Int): String? = portToSocketPath[port]

    internal fun clearForTests() {
        portToSocketPath.clear()
    }

    internal fun extractLoopbackPort(baseUrl: String?): Int? {
        val trimmed = baseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (uri.scheme != "http" && uri.scheme != "ws") return null
        val host = uri.host?.lowercase() ?: return null
        if (host != "127.0.0.1" && host != "localhost") return null
        return uri.port.takeIf { it in 1..65535 }
    }
}

/**
 * [SocketFactory] attached to [SharedHttpClient.root] that transparently routes registered
 * local Rust bridge ports over Android's [LocalSocket] (Unix Domain Socket) and delegates
 * everything else (or any UDS bind/connect fallback) to standard TCP [Socket].
 */
object LocalBridgeSocketFactory : SocketFactory() {
    override fun createSocket(): Socket = LocalBridgeSocket()

    override fun createSocket(host: String, port: Int): Socket =
        LocalBridgeSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        getDefault().createSocket(host, port, localHost, localPort)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        LocalBridgeSocket().apply { connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        getDefault().createSocket(address, port, localAddress, localPort)
}

internal class LocalBridgeSocket : Socket() {
    @Volatile private var localSocket: LocalSocket? = null
    @Volatile private var remoteEndpoint: InetSocketAddress? = null
    @Volatile private var pendingSoTimeout: Int = 0
    @Volatile private var udsConnected: Boolean = false
    @Volatile private var udsClosed: Boolean = false
    @Volatile private var udsInputShutdown: Boolean = false
    @Volatile private var udsOutputShutdown: Boolean = false

    override fun connect(endpoint: SocketAddress) {
        connect(endpoint, 0)
    }

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val inet = endpoint as? InetSocketAddress
        val path = if (inet != null && isLoopbackEndpoint(inet)) {
            LocalBridgeUnixSockets.socketPathForPort(inet.port)
        } else {
            null
        }
        if (path != null) {
            var candidate: LocalSocket? = null
            try {
                candidate = LocalSocket(LocalSocket.SOCKET_STREAM)
                candidate.connect(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
                val configuredTimeout = pendingSoTimeout
                if (configuredTimeout > 0) {
                    candidate.soTimeout = configuredTimeout
                }
                localSocket = candidate
                remoteEndpoint = inet
                udsConnected = true
                return
            } catch (_: IOException) {
                runCatching { candidate?.close() }
            } catch (_: LinkageError) {
                runCatching { candidate?.close() }
            } catch (_: UnsupportedOperationException) {
                runCatching { candidate?.close() }
            } catch (_: RuntimeException) {
                // Android unit test stubs throw RuntimeException("Method ... not mocked")
                runCatching { candidate?.close() }
            }
        }
        super.connect(endpoint, timeout)
    }

    private fun isLoopbackEndpoint(endpoint: InetSocketAddress): Boolean {
        val addr = endpoint.address
        if (addr != null) return addr.isLoopbackAddress
        val host = endpoint.hostString?.lowercase()
        return host == "127.0.0.1" || host == "localhost"
    }

    override fun getInputStream(): InputStream =
        localSocket?.inputStream ?: super.getInputStream()

    override fun getOutputStream(): OutputStream =
        localSocket?.outputStream ?: super.getOutputStream()

    override fun setSoTimeout(timeout: Int) {
        pendingSoTimeout = timeout
        val ls = localSocket
        if (ls != null) {
            ls.soTimeout = timeout
        } else {
            super.setSoTimeout(timeout)
        }
    }

    override fun getSoTimeout(): Int =
        localSocket?.soTimeout ?: super.getSoTimeout()

    override fun shutdownInput() {
        val ls = localSocket
        if (ls != null) {
            udsInputShutdown = true
            ls.shutdownInput()
        } else {
            super.shutdownInput()
        }
    }

    override fun shutdownOutput() {
        val ls = localSocket
        if (ls != null) {
            udsOutputShutdown = true
            ls.shutdownOutput()
        } else {
            super.shutdownOutput()
        }
    }

    override fun isConnected(): Boolean =
        if (localSocket != null) udsConnected else super.isConnected()

    override fun isClosed(): Boolean =
        if (localSocket != null) udsClosed else super.isClosed()

    override fun isInputShutdown(): Boolean =
        if (localSocket != null) udsInputShutdown else super.isInputShutdown()

    override fun isOutputShutdown(): Boolean =
        if (localSocket != null) udsOutputShutdown else super.isOutputShutdown()

    override fun getRemoteSocketAddress(): SocketAddress? =
        if (localSocket != null) remoteEndpoint else super.getRemoteSocketAddress()

    override fun getInetAddress(): InetAddress? =
        if (localSocket != null) remoteEndpoint?.address else super.getInetAddress()

    override fun getPort(): Int =
        if (localSocket != null) (remoteEndpoint?.port ?: 0) else super.getPort()

    override fun getLocalAddress(): InetAddress =
        if (localSocket != null) InetAddress.getLoopbackAddress() else super.getLocalAddress()

    override fun getLocalPort(): Int =
        if (localSocket != null) 0 else super.getLocalPort()

    override fun setTcpNoDelay(on: Boolean) {
        if (localSocket == null) super.setTcpNoDelay(on)
    }

    override fun getTcpNoDelay(): Boolean =
        if (localSocket != null) true else super.getTcpNoDelay()

    override fun setKeepAlive(on: Boolean) {
        if (localSocket == null) super.setKeepAlive(on)
    }

    override fun getKeepAlive(): Boolean =
        if (localSocket != null) false else super.getKeepAlive()

    override fun setSendBufferSize(size: Int) {
        val ls = localSocket
        if (ls != null) runCatching { ls.sendBufferSize = size } else super.setSendBufferSize(size)
    }

    override fun getSendBufferSize(): Int =
        localSocket?.let { runCatching { it.sendBufferSize }.getOrDefault(65536) } ?: super.getSendBufferSize()

    override fun setReceiveBufferSize(size: Int) {
        val ls = localSocket
        if (ls != null) runCatching { ls.receiveBufferSize = size } else super.setReceiveBufferSize(size)
    }

    override fun getReceiveBufferSize(): Int =
        localSocket?.let { runCatching { it.receiveBufferSize }.getOrDefault(65536) } ?: super.getReceiveBufferSize()

    override fun close() {
        val ls = localSocket
        if (ls != null) {
            udsClosed = true
            runCatching { ls.shutdownInput() }
            runCatching { ls.shutdownOutput() }
            runCatching { ls.close() }
        }
        super.close()
    }
}
