package ai.antigem.data.agent.acp

import ai.antigem.data.agent.extensions.AGCLIO_MEMORY_MCP_NAME
import ai.antigem.data.agent.extensions.AGCLIO_TEAM_MCP_NAME
import ai.antigem.domain.model.ChatAttachment
import java.io.File
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgyAcpProtocolAdaptationTest {

    @Test
    fun filterAgyHttpMcpServersForwardsOnlyHttpWhenSupportedAndEmptyOtherwise() {
        val mixed = JsonArray(
            listOf(
                httpServer(AGCLIO_MEMORY_MCP_NAME, "http://127.0.0.1:4100/api/mcp/memory"),
                httpServer(AGCLIO_TEAM_MCP_NAME, "http://127.0.0.1:4100/api/mcp/team"),
                httpServer("user-http", "https://mcp.example.com/v1"),
                buildJsonObject {
                    put("name", "local-stdio")
                    put("command", "npx")
                    put("args", JsonArray(listOf(JsonPrimitive("-y"), JsonPrimitive("some-mcp"))))
                },
                buildJsonObject {
                    put("type", "sse")
                    put("name", "legacy-sse")
                    put("url", "https://mcp.example.com/sse")
                },
                buildJsonObject {
                    put("type", "http")
                    put("name", "missing-url")
                },
            )
        )

        assertEquals(JsonArray(emptyList()), filterAgyHttpMcpServers(mixed, supportsHttp = false))

        val filtered = filterAgyHttpMcpServers(mixed, supportsHttp = true)
        assertEquals(3, filtered.size)
        val names = filtered.map { ((it as JsonObject)["name"] as JsonPrimitive).content }
        assertEquals(listOf(AGCLIO_MEMORY_MCP_NAME, AGCLIO_TEAM_MCP_NAME, "user-http"), names)
    }

    // ------------------------------------------------------------------ PDF & Video BlobResourceContents

    @Test
    fun isEmbeddedBlobMimeMatchesPdfAndVideoOnly() {
        assertTrue(isEmbeddedBlobMime("application/pdf"))
        assertTrue(isEmbeddedBlobMime("APPLICATION/PDF"))
        assertTrue(isEmbeddedBlobMime("video/mp4"))
        assertTrue(isEmbeddedBlobMime("video/webm"))
        assertFalse(isEmbeddedBlobMime("image/png"))
        assertFalse(isEmbeddedBlobMime("audio/mpeg"))
        assertFalse(isEmbeddedBlobMime("text/plain"))
        assertFalse(isEmbeddedBlobMime("application/octet-stream"))
        assertFalse(isEmbeddedBlobMime(null))
    }

    @Test
    fun encodeEmbeddedBlobResourceEncodesPdfAndVideoFilesAndFallsBackOnOversize() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "agclio-blob-test-${System.nanoTime()}")
        tempDir.mkdirs()
        try {
            val pdfBytes = "%PDF-1.7\nhello pdf".toByteArray(Charsets.UTF_8)
            val pdfFile = File(tempDir, "spec doc.pdf").apply { writeBytes(pdfBytes) }
            val pdfAttachment = ChatAttachment(
                name = "spec doc.pdf",
                path = pdfFile.absolutePath,
                mimeType = "application/pdf",
            )
            val pdfUri = java.net.URI("file", "", pdfFile.absolutePath, null).toASCIIString()
            val encodedPdf = encodeEmbeddedBlobResource(pdfAttachment, pdfFile, pdfUri, maxBytes = 1024)
            assertNotNull(encodedPdf)
            assertEquals(pdfBytes.size.toLong(), encodedPdf!!.second)
            assertEquals(
                Json.parseToJsonElement(
                    """
                    {
                      "type": "resource",
                      "resource": {
                        "uri": "$pdfUri",
                        "mimeType": "application/pdf",
                        "blob": "${Base64.getEncoder().encodeToString(pdfBytes)}"
                      }
                    }
                    """.trimIndent()
                ),
                encodedPdf.first,
            )

            val videoBytes = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70)
            val videoFile = File(tempDir, "clip.mp4").apply { writeBytes(videoBytes) }
            val videoAttachment = ChatAttachment(
                name = "clip.mp4",
                path = videoFile.absolutePath,
                mimeType = "video/mp4",
            )
            val videoUri = java.net.URI("file", "", videoFile.absolutePath, null).toASCIIString()
            val encodedVideo = encodeEmbeddedBlobResource(videoAttachment, videoFile, videoUri, maxBytes = 1024)
            assertNotNull(encodedVideo)
            assertEquals(videoBytes.size.toLong(), encodedVideo!!.second)
            assertEquals(
                JsonPrimitive(Base64.getEncoder().encodeToString(videoBytes)),
                (encodedVideo.first["resource"] as JsonObject)["blob"],
            )

            // Oversized file must return null so caller falls back cleanly to resource_link.
            assertNull(encodeEmbeddedBlobResource(pdfAttachment, pdfFile, pdfUri, maxBytes = 4))

            // Missing / unreadable file must return null.
            assertNull(encodeEmbeddedBlobResource(pdfAttachment, File(tempDir, "missing.pdf"), pdfUri, maxBytes = 1024))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun encodeEmbeddedBlobResourceHandlesPathlessInlineBase64WithSizeCap() {
        val payload = "tiny-pdf-bytes".toByteArray(Charsets.UTF_8)
        val b64 = Base64.getEncoder().encodeToString(payload)
        val attachment = ChatAttachment(
            id = "att-1",
            name = "inline.pdf",
            path = "",
            mimeType = "application/pdf",
            base64 = b64,
        )
        val encoded = encodeEmbeddedBlobResource(attachment, file = null, fileUri = null, maxBytes = 1024)
        assertNotNull(encoded)
        assertEquals(payload.size.toLong(), encoded!!.second)
        val resource = encoded.first["resource"] as JsonObject
        assertEquals(JsonPrimitive("attachment://agclio/att-1/inline.pdf"), resource["uri"])
        assertEquals(JsonPrimitive("application/pdf"), resource["mimeType"])
        assertEquals(JsonPrimitive(b64), resource["blob"])

        // Exceeding cap returns null.
        assertNull(encodeEmbeddedBlobResource(attachment, file = null, fileUri = null, maxBytes = 4))
    }

    private fun httpServer(name: String, url: String): JsonObject = buildJsonObject {
        put("type", "http")
        put("name", name)
        put("url", url)
        put("headers", JsonArray(emptyList()))
    }
}
