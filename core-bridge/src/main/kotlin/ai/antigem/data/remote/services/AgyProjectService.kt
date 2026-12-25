package ai.antigem.data.remote.services

import ai.antigem.data.preferences.AuthPreferences
import exa.language_server_pb.DeleteMediaArtifactRequest
import exa.language_server_pb.ReadFileRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Dedicated RPC service for file reading and media artifacts.
 * Uses typed Square Wire AgyLanguageService gRPC client.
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
     * Returns raw binary bytes directly without Base64 encoding.
     */
    suspend fun readFileBytes(
        uri: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        val req = ReadFileRequest(uri = formatReadFileUri(uri))
        withAgyHubAccount(hubUrl) { it.ReadFile().execute(req) }.map { res ->
            res.content.toByteArray()
        }
    }

    /**
     * Reads a file via LanguageServerService/ReadFile RPC.
     * Returns base64 encoded content string.
     */
    suspend fun readFileAsBase64(
        uri: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<String> = withContext(Dispatchers.IO) {
        val req = ReadFileRequest(uri = formatReadFileUri(uri))
        withAgyHubAccount(hubUrl) { it.ReadFile().execute(req) }.map { res ->
            res.content.base64()
        }
    }

    /**
     * Deletes a media artifact file on the host.
     */
    suspend fun deleteMediaArtifact(
        uri: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val req = DeleteMediaArtifactRequest(uri = uri)
        withAgyHubAccount(hubUrl) { it.DeleteMediaArtifact().execute(req); Unit }
    }
}
