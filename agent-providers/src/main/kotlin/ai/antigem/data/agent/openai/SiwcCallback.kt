package ai.antigem.data.agent.openai

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal data class SiwcCode(val code: String, val clientId: String) {
    override fun toString() = "SiwcCode(redacted)"
}

/** One short-lived loopback listener; no public server, cookies or credential-bearing browser storage. */
internal class SiwcCallback : Closeable {
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 500 }
    val redirect = "http://127.0.0.1:" + listener.localPort + SiwcProtocol.CALLBACK_PATH

    suspend fun await(state: String, requestedClient: String): SiwcCode {
        val deadline = System.nanoTime() + 300_000_000_000L
        while (System.nanoTime() < deadline) {
            currentCoroutineContext().ensureActive()
            val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
            socket.use {
                it.soTimeout = 1500
                val line = try { readLineBounded(it.getInputStream()) } catch (_: Exception) { null }
                val parts = line?.split(' ')
                val path = parts?.getOrNull(1)?.takeIf { p -> p.startsWith(SiwcProtocol.CALLBACK_PATH + "?") }
                val url = path?.let { p -> ("http://127.0.0.1:" + listener.localPort + p).toHttpUrlOrNull() }
                val valid = parts != null && parts.size == 3 && parts[0] == "GET" &&
                    url != null && url.encodedPath == SiwcProtocol.CALLBACK_PATH &&
                    url.queryParameterValues("state").singleOrNull()?.let { returned ->
                        MessageDigest.isEqual(state.toByteArray(), returned.toByteArray())
                    } == true
                val result = if (valid && url != null) {
                    val errors = url.queryParameterValues("error")
                    if (errors.isNotEmpty()) {
                        reply(it.getOutputStream(), errors.size == 1)
                        throw SiwcException(SiwcProtocol.errorCode(errors.singleOrNull()))
                    }
                    val code = url.queryParameterValues("code").singleOrNull()?.takeIf { c -> c.isNotBlank() && c.length <= 8192 }
                    val returnedIds = url.queryParameterValues("client_id")
                    val client = if (requestedClient == SiwcProtocol.DYNAMIC_CLIENT) returnedIds.singleOrNull()
                        else requestedClient.takeIf { returnedIds.isEmpty() || returnedIds.singleOrNull() == requestedClient }
                    if (code != null && SiwcProtocol.issuedClient(client)) SiwcCode(code, checkNotNull(client)) else null
                } else null
                reply(it.getOutputStream(), result != null)
                if (result != null) return result
            }
        }
        throw SiwcException("authorization_timeout")
    }

    private fun readLineBounded(input: InputStream): String {
        val bytes = java.io.ByteArrayOutputStream()
        val deadline = System.nanoTime() + 3_000_000_000L
        repeat(16_384) {
            if (System.nanoTime() >= deadline) throw SiwcException("invalid_callback")
            val b = input.read()
            if (b == -1 || b == 10) return bytes.toString(StandardCharsets.US_ASCII.name()).trimEnd('\r')
            bytes.write(b)
        }
        throw SiwcException("invalid_callback")
    }

    private fun reply(output: java.io.OutputStream, accepted: Boolean) {
        val body = if (accepted) "Authorization received. Return to Agclio." else "Invalid authorization callback."
        val status = if (accepted) "200 OK" else "400 Bad Request"
        runCatching {
            output.write(("HTTP/1.1 " + status + "\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\nContent-Length: " +
                body.toByteArray().size + "\r\n\r\n" + body).toByteArray())
            output.flush()
        }
    }

    override fun close() = listener.close()
}
