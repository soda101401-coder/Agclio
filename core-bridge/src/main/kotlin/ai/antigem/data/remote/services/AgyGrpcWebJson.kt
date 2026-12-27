package ai.antigem.data.remote.services

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Bound framed gRPC-Web JSON client targeting a verified AGY Hub endpoint.
 *
 * AGY Hub natively exposes `exa.language_server_pb.LanguageServerService` as framed
 * `application/grpc-web+json` (the same wire format used by Rust `agy_hub_rpc.rs`),
 * allowing Kotlin callers to retire generated Square Wire protobuf types.
 */
class AgyGrpcWebJsonClient internal constructor(
    private val transport: OkHttpClient,
    private val baseUrl: String,
) {
    fun unary(
        method: String,
        body: JSONObject = JSONObject(),
        requireBody: Boolean = false,
    ): JSONObject = AgyGrpcWebJson.unary(
        client = transport,
        baseUrl = baseUrl,
        method = method,
        body = body,
        requireBody = requireBody,
    )
}

internal object AgyGrpcWebJson {
    private const val SERVICE_PATH = "exa.language_server_pb.LanguageServerService"
    private const val CONTENT_TYPE = "application/grpc-web+json"
    private val MEDIA_TYPE = CONTENT_TYPE.toMediaType()
    internal const val MAX_BODY_BYTES = 16 * 1024 * 1024

    internal fun encodeFrame(jsonBytes: ByteArray): ByteArray {
        val size = jsonBytes.size
        val frame = ByteArray(5 + size)
        frame[0] = 0x00
        frame[1] = ((size ushr 24) and 0xFF).toByte()
        frame[2] = ((size ushr 16) and 0xFF).toByte()
        frame[3] = ((size ushr 8) and 0xFF).toByte()
        frame[4] = (size and 0xFF).toByte()
        System.arraycopy(jsonBytes, 0, frame, 5, size)
        return frame
    }

    internal fun decodeUnaryResponse(
        body: ByteArray,
        headerStatus: Int?,
        headerMessage: String?,
        method: String,
        requireBody: Boolean = false,
    ): JSONObject {
        var offset = 0
        var data: JSONObject? = null
        var trailerStatus: Int? = null
        var trailerMessage: String? = null

        while (offset < body.size) {
            if (body.size - offset < 5) {
                throw IOException("AGY $method truncated gRPC-Web frame header")
            }
            val flag = body[offset].toInt() and 0xFF
            val size = ((body[offset + 1].toInt() and 0xFF) shl 24) or
                ((body[offset + 2].toInt() and 0xFF) shl 16) or
                ((body[offset + 3].toInt() and 0xFF) shl 8) or
                (body[offset + 4].toInt() and 0xFF)
            offset += 5
            if (size < 0 || size > MAX_BODY_BYTES) {
                throw IOException("AGY $method gRPC-Web frame size $size exceeds limit")
            }
            if (size > body.size - offset) {
                throw IOException("AGY $method truncated gRPC-Web frame payload")
            }
            val start = offset
            offset += size

            when (flag) {
                0x00 -> {
                    if (data == null) {
                        data = if (size == 0) {
                            JSONObject()
                        } else {
                            val text = String(body, start, size, Charsets.UTF_8)
                            try {
                                JSONObject(text)
                            } catch (e: JSONException) {
                                throw IOException("Invalid AGY $method gRPC-Web JSON payload", e)
                            }
                        }
                    }
                }
                0x80 -> {
                    val raw = String(body, start, size, Charsets.UTF_8)
                    val (status, message) = parseTrailers(raw)
                    if (status != null) trailerStatus = status
                    if (message != null) trailerMessage = message
                }
                else -> throw IOException(
                    "Unsupported AGY $method gRPC-Web frame flag: 0x${flag.toString(16)}"
                )
            }
        }

        val finalStatus = trailerStatus ?: headerStatus
        val finalMessage = trailerMessage ?: headerMessage
        return when (finalStatus) {
            0 -> {
                if (requireBody && data == null) {
                    throw IOException("AGY $method missing response message")
                }
                data ?: JSONObject()
            }
            null -> throw IOException("AGY $method missing grpc-status trailer")
            else -> throw IOException(
                if (!finalMessage.isNullOrBlank()) {
                    "AGY $method gRPC status $finalStatus: $finalMessage"
                } else {
                    "AGY $method gRPC status $finalStatus"
                }
            )
        }
    }

    private fun parseTrailers(raw: String): Pair<Int?, String?> {
        var status: Int? = null
        var message: String? = null
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            val sep = trimmed.indexOf(':')
            if (sep <= 0) continue
            val key = trimmed.substring(0, sep).trim()
            val value = trimmed.substring(sep + 1).trim()
            if (key.equals("grpc-status", ignoreCase = true)) {
                status = value.toIntOrNull()
            } else if (key.equals("grpc-message", ignoreCase = true) && value.isNotEmpty()) {
                message = value
            }
        }
        return status to message
    }

    fun unary(
        client: OkHttpClient,
        baseUrl: String,
        method: String,
        body: JSONObject = JSONObject(),
        requireBody: Boolean = false,
    ): JSONObject {
        val request = buildRequest(baseUrl, method, body)
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("AGY $method HTTP ${response.code}")
            }
            val headerStatus = response.header("grpc-status")?.trim()?.toIntOrNull()
            val headerMessage = response.header("grpc-message")?.trim()?.takeIf { it.isNotEmpty() }
            val bytes = readBoundedBytes(response.body, MAX_BODY_BYTES, method)
            return decodeUnaryResponse(
                body = bytes,
                headerStatus = headerStatus,
                headerMessage = headerMessage,
                method = method,
                requireBody = requireBody,
            )
        }
    }

    internal fun buildRequest(baseUrl: String, method: String, body: JSONObject): Request {
        val jsonBytes = body.toString().toByteArray(Charsets.UTF_8)
        val frame = encodeFrame(jsonBytes)
        val url = "${baseUrl.trimEnd('/')}/$SERVICE_PATH/$method"
        return Request.Builder()
            .url(url)
            .header("User-Agent", "antiGem-Android-Native")
            .header("X-Grpc-Web", "1")
            .post(frame.toRequestBody(MEDIA_TYPE))
            .build()
    }

    /**
     * The reader may be blocked in OkHttp with no read timeout. A separately
     * cancellable guard must close the call as cancellation starts, not wait
     * for the reader's Job completion. Start it before entering blocking I/O.
     */
    internal suspend fun stream(
        call: Call,
        method: String,
        verify: () -> Unit,
        onFrame: suspend (JSONObject) -> Unit,
    ) = coroutineScope {
        val guard = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                while (true) {
                    delay(500)
                    verify()
                }
            } finally {
                call.cancel()
            }
        }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("AGY $method HTTP ${response.code}")
                }
                val headerStatus = response.header("grpc-status")?.trim()?.toIntOrNull()
                val headerMessage = response.header("grpc-message")?.trim()?.takeIf { it.isNotEmpty() }
                val stream = response.body?.byteStream() ?: throw IOException("AGY $method empty stream body")
                decodeStream(stream, headerStatus, headerMessage, method) { frame ->
                    verify()
                    onFrame(frame)
                }
            }
        } catch (failure: IOException) {
            // A socket exception caused by cancellation is not a new RPC failure.
            currentCoroutineContext().ensureActive()
            throw failure
        } finally {
            guard.cancel()
            call.cancel()
        }
    }

    internal suspend fun decodeStream(
        input: InputStream,
        headerStatus: Int?,
        headerMessage: String?,
        method: String,
        onFrame: suspend (JSONObject) -> Unit,
    ) {
        val header = ByteArray(5)
        var trailerStatus: Int? = null
        var trailerMessage: String? = null
        var sawData = false

        while (true) {
            val headerRead = readExact(input, header, 5)
            if (headerRead == 0) break
            if (headerRead < 5) {
                throw IOException("AGY $method truncated gRPC-Web stream frame header")
            }
            val flag = header[0].toInt() and 0xFF
            val size = ((header[1].toInt() and 0xFF) shl 24) or
                ((header[2].toInt() and 0xFF) shl 16) or
                ((header[3].toInt() and 0xFF) shl 8) or
                (header[4].toInt() and 0xFF)
            if (size < 0 || size > MAX_BODY_BYTES) {
                throw IOException("AGY $method gRPC-Web stream frame size $size exceeds limit")
            }
            val payload = ByteArray(size)
            if (size > 0 && readExact(input, payload, size) < size) {
                throw IOException("AGY $method truncated gRPC-Web stream frame payload")
            }
            when (flag) {
                0x00 -> {
                    val obj = if (size == 0) {
                        JSONObject()
                    } else {
                        val text = String(payload, Charsets.UTF_8)
                        try {
                            JSONObject(text)
                        } catch (e: JSONException) {
                            throw IOException("Invalid AGY $method gRPC-Web stream JSON payload", e)
                        }
                    }
                    sawData = true
                    onFrame(obj)
                }
                0x80 -> {
                    val raw = String(payload, Charsets.UTF_8)
                    val (status, message) = parseTrailers(raw)
                    if (status != null) trailerStatus = status
                    if (message != null) trailerMessage = message
                }
                else -> throw IOException(
                    "Unsupported AGY $method gRPC-Web stream frame flag: 0x${flag.toString(16)}"
                )
            }
        }

        val finalStatus = trailerStatus ?: headerStatus
        val finalMessage = trailerMessage ?: headerMessage
        when (finalStatus) {
            0 -> return
            null -> {
                if (!sawData) {
                    throw IOException("AGY $method stream missing grpc-status trailer")
                }
            }
            else -> throw IOException(
                if (!finalMessage.isNullOrBlank()) {
                    "AGY $method gRPC status $finalStatus: $finalMessage"
                } else {
                    "AGY $method gRPC status $finalStatus"
                }
            )
        }
    }

    private fun readExact(input: InputStream, target: ByteArray, length: Int): Int {
        var total = 0
        while (total < length) {
            val read = input.read(target, total, length - total)
            if (read < 0) break
            total += read
        }
        return total
    }

    private fun readBoundedBytes(body: ResponseBody?, maxBytes: Int, method: String): ByteArray {
        val stream = body?.byteStream() ?: return ByteArray(0)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IOException("AGY $method response exceeded size limit")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }
}

internal fun JSONObject.protoString(key: String): String =
    if (isNull(key)) "" else optString(key, "")

internal fun JSONObject.protoBool(key: String): Boolean =
    !isNull(key) && optBoolean(key, false)

internal fun JSONObject.protoInt(key: String): Int =
    if (isNull(key)) 0 else optInt(key, 0)

internal fun JSONObject.protoLong(key: String): Long = when (val value = opt(key)) {
    is Number -> value.toLong()
    is String -> value.trim().toLongOrNull() ?: 0L
    else -> 0L
}

internal fun JSONObject.protoStringList(key: String): List<String> {
    val array = optJSONArray(key) ?: return emptyList()
    return buildList(array.length()) {
        for (i in 0 until array.length()) {
            if (!array.isNull(i)) {
                val item = array.opt(i)
                if (item is String) add(item)
            }
        }
    }
}

internal fun JSONObject.protoStringMap(key: String): Map<String, String> {
    val obj = optJSONObject(key) ?: return emptyMap()
    val result = LinkedHashMap<String, String>()
    val keys = obj.keys()
    while (keys.hasNext()) {
        val k = keys.next()
        if (!obj.isNull(k)) {
            val v = obj.opt(k)
            if (v is String) result[k] = v
        }
    }
    return result
}

internal fun JSONObject.protoEnumName(
    key: String,
    byNumber: Map<Int, String>,
    defaultName: String,
): String {
    val raw = opt(key) ?: return defaultName
    if (raw === JSONObject.NULL) return defaultName
    return when (raw) {
        is Number -> byNumber[raw.toInt()] ?: defaultName
        is String -> raw.trim().let { text ->
            if (text.isEmpty()) defaultName
            else text.toIntOrNull()?.let { byNumber[it] } ?: text
        }
        else -> defaultName
    }
}

internal fun JSONObject.protoTimestampIdentity(key: String): String? {
    val raw = opt(key) ?: return null
    if (raw === JSONObject.NULL) return null
    return when (raw) {
        is String -> raw.trim().takeIf { it.isNotEmpty() }
        is JSONObject -> {
            val seconds = raw.protoLong("seconds")
            val nanos = raw.protoInt("nanos")
            "$seconds:$nanos"
        }
        else -> null
    }
}

internal inline fun <T> JSONArray?.mapObjects(transform: (JSONObject) -> T): List<T> {
    val array = this ?: return emptyList()
    return buildList(array.length()) {
        for (i in 0 until array.length()) {
            array.optJSONObject(i)?.let { add(transform(it)) }
        }
    }
}
