package com.agclio.data.remote.services

import com.agclio.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Base64

/**
 * Dedicated RPC service for file reading and media artifacts.
 * Uses framed gRPC-Web JSON transport without generated protobuf stubs.
 */
class AgyProjectService {
    companion object {
        val instance by lazy { AgyProjectService() }
    }

    private fun formatReadFileUri(uri: String): String =
        if (uri.startsWith("file://") || uri.startsWith("http://") || uri.startsWith("https://")) {
            uri
        } else {
            "file://$uri"
        }

    /**
     * Reads a file via LanguageServerService/ReadFile RPC.
     */
    suspend fun readFileBytes(
        uri: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        val req = JSONObject().put("uri", formatReadFileUri(uri))
        withAgyHubJsonAccount(hubUrl) { client ->
            val res = client.unary("ReadFile", req, requireBody = true)
            val encoded = res.protoString("content")
            if (encoded.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(encoded)
        }
    }

    /**
     * Deletes a media artifact file on the host.
     */
    suspend fun deleteMediaArtifact(
        uri: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val req = JSONObject().put("uri", uri)
        withAgyHubJsonAccount(hubUrl) { it.unary("DeleteMediaArtifact", req); Unit }
    }
}
