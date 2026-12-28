package com.agclio.data.remote.services

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class AgyGrpcWebJsonTest {
    private fun frame(flag: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = flag.toByte()
        val len = payload.size
        out[1] = ((len ushr 24) and 0xFF).toByte()
        out[2] = ((len ushr 16) and 0xFF).toByte()
        out[3] = ((len ushr 8) and 0xFF).toByte()
        out[4] = (len and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 5, len)
        return out
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    @Test
    fun encodeAndDecodeRoundTripWithTrailerStatusZero() {
        val payload = """{"authResult":{"hasValidAuth":true}}""".toByteArray(Charsets.UTF_8)
        val dataFrame = AgyGrpcWebJson.encodeFrame(payload)
        assertEquals(0x00, dataFrame[0].toInt() and 0xFF)
        assertEquals(5 + payload.size, dataFrame.size)

        val trailerFrame = frame(0x80, "grpc-status: 0\r\n".toByteArray(Charsets.UTF_8))
        val decoded = AgyGrpcWebJson.decodeUnaryResponse(
            body = concat(dataFrame, trailerFrame),
            headerStatus = null,
            headerMessage = null,
            method = "GetAuthStatus",
            requireBody = true,
        )
        assertTrue(decoded.getJSONObject("authResult").protoBool("hasValidAuth"))
    }

    @Test
    fun headerGrpcStatusFallbackSucceedsWhenTrailerAbsent() {
        val dataFrame = AgyGrpcWebJson.encodeFrame("""{"transcribedText":"hello"}""".toByteArray(Charsets.UTF_8))
        val decoded = AgyGrpcWebJson.decodeUnaryResponse(
            body = dataFrame,
            headerStatus = 0,
            headerMessage = null,
            method = "GetTranscription",
            requireBody = true,
        )
        assertEquals("hello", decoded.protoString("transcribedText"))
    }

    @Test
    fun nonZeroTrailerStatusThrowsWithMessage() {
        val trailerFrame = frame(
            0x80,
            "grpc-status: 7\r\ngrpc-message: permission denied\r\n".toByteArray(Charsets.UTF_8),
        )
        val error = runCatching {
            AgyGrpcWebJson.decodeUnaryResponse(
                body = trailerFrame,
                headerStatus = null,
                headerMessage = null,
                method = "DeletePlugin",
            )
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(error!!.message!!.contains("gRPC status 7"))
        assertTrue(error.message!!.contains("permission denied"))
    }

    @Test
    fun requireBodyRejectsTrailersOnlyResponse() {
        val trailerFrame = frame(0x80, "grpc-status: 0\r\n".toByteArray(Charsets.UTF_8))
        val okWithoutBody = AgyGrpcWebJson.decodeUnaryResponse(
            body = trailerFrame,
            headerStatus = null,
            headerMessage = null,
            method = "AuthLogout",
            requireBody = false,
        )
        assertEquals(0, okWithoutBody.length())

        val missing = runCatching {
            AgyGrpcWebJson.decodeUnaryResponse(
                body = trailerFrame,
                headerStatus = null,
                headerMessage = null,
                method = "GetAuthStatus",
                requireBody = true,
            )
        }.exceptionOrNull()
        assertTrue(missing is IOException)
    }

    @Test
    fun truncatedFrameAndMissingStatusAreRejected() {
        val truncated = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x0A, '{'.code.toByte())
        assertTrue(
            runCatching {
                AgyGrpcWebJson.decodeUnaryResponse(truncated, 0, null, "ReadFile")
            }.exceptionOrNull() is IOException
        )

        val noStatus = AgyGrpcWebJson.encodeFrame("{}".toByteArray(Charsets.UTF_8))
        assertTrue(
            runCatching {
                AgyGrpcWebJson.decodeUnaryResponse(noStatus, null, null, "ReadFile")
            }.exceptionOrNull() is IOException
        )
    }

    @Test
    fun protoJsonHelpersHandleNullNumbersEnumsAndTimestamps() {
        val obj = JSONObject(
            """
            {
              "nullStr": null,
              "text": "ok",
              "flag": true,
              "int64Str": "9007199254740993",
              "enumNum": 2,
              "enumStr": "PUBLIC",
              "rfcTs": "2026-12-27T07:00:00Z",
              "objTs": {"seconds": "1700000000", "nanos": 42}
            }
            """.trimIndent()
        )
        val vis = mapOf(0 to "VISIBILITY_UNSPECIFIED", 1 to "PUBLIC", 2 to "GOOGLE_INTERNAL")
        assertEquals("", obj.protoString("nullStr"))
        assertEquals("ok", obj.protoString("text"))
        assertTrue(obj.protoBool("flag"))
        assertFalse(obj.protoBool("missing"))
        assertEquals(9007199254740993L, obj.protoLong("int64Str"))
        assertEquals("GOOGLE_INTERNAL", obj.protoEnumName("enumNum", vis, "VISIBILITY_UNSPECIFIED"))
        assertEquals("PUBLIC", obj.protoEnumName("enumStr", vis, "VISIBILITY_UNSPECIFIED"))
        assertEquals("VISIBILITY_UNSPECIFIED", obj.protoEnumName("missing", vis, "VISIBILITY_UNSPECIFIED"))
        assertEquals("2026-12-27T07:00:00Z", obj.protoTimestampIdentity("rfcTs"))
        assertEquals("1700000000:42", obj.protoTimestampIdentity("objTs"))
        assertNull(obj.protoTimestampIdentity("missingTs"))
    }

    @Test
    fun decodeStreamEmitsMultipleFramesAndChecksTrailerStatus() = runTest {
        val f1 = AgyGrpcWebJson.encodeFrame("""{"isLoading":true,"states":[]}""".toByteArray(Charsets.UTF_8))
        val f2 = AgyGrpcWebJson.encodeFrame("""{"isLoading":false,"states":[{"spec":{"serverName":"demo"}}]}""".toByteArray(Charsets.UTF_8))
        val trailer = frame(0x80, "grpc-status: 0\r\n".toByteArray(Charsets.UTF_8))
        val frames = mutableListOf<JSONObject>()
        AgyGrpcWebJson.decodeStream(
            input = ByteArrayInputStream(concat(f1, f2, trailer)),
            headerStatus = null,
            headerMessage = null,
            method = "SubscribeToMcpServerStates",
        ) { frames.add(it) }
        assertEquals(2, frames.size)
        assertTrue(frames[0].protoBool("isLoading"))
        assertFalse(frames[1].protoBool("isLoading"))
    }

    @Test
    fun decodeStreamRejectsNonZeroTrailerAndTruncatedHeader() = runTest {
        val f1 = AgyGrpcWebJson.encodeFrame("""{"ok":true}""".toByteArray(Charsets.UTF_8))
        val errTrailer = frame(0x80, "grpc-status: 14\r\ngrpc-message: unavailable\r\n".toByteArray(Charsets.UTF_8))
        val err = runCatching {
            AgyGrpcWebJson.decodeStream(
                input = ByteArrayInputStream(concat(f1, errTrailer)),
                headerStatus = null,
                headerMessage = null,
                method = "SubscribeToMcpServerStates",
            ) {}
        }.exceptionOrNull()
        assertTrue(err is IOException)
        assertTrue(err!!.message!!.contains("gRPC status 14"))

        val truncated = byteArrayOf(0x00, 0x00, 0x05)
        val truncErr = runCatching {
            AgyGrpcWebJson.decodeStream(
                input = ByteArrayInputStream(truncated),
                headerStatus = 0,
                headerMessage = null,
                method = "SubscribeToMcpServerStates",
            ) {}
        }.exceptionOrNull()
        assertTrue(truncErr is IOException)
    }

    @Test
    fun modelEnumNumberBijectionMatchesProtoValues() {
        assertEquals(0, AgyModelService.resolveModelNumber(""))
        assertEquals(0, AgyModelService.resolveModelNumber("MODEL_UNSPECIFIED"))
        assertEquals(246, AgyModelService.resolveModelNumber("MODEL_GOOGLE_GEMINI_2_5_PRO"))
        assertEquals(333, AgyModelService.resolveModelNumber("MODEL_CLAUDE_4_5_SONNET"))
        assertEquals(1001, AgyModelService.resolveModelNumber("MODEL_PLACEHOLDER_M1"))
        assertEquals(2650, AgyModelService.resolveModelNumber("MODEL_PLACEHOLDER_M1650"))
        assertEquals("MODEL_CLAUDE_4_5_SONNET", AgyModelService.modelNameForNumber(333))
        assertEquals("MODEL_PLACEHOLDER_M47", AgyModelService.modelNameForNumber(1047))
        assertEquals("MODEL_UNSPECIFIED", AgyModelService.modelNameForNumber(999))
    }
}
