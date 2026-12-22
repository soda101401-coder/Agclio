package ai.antigem.data.remote

import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.SharedHttpClient
import ai.antigem.data.local.localSharedBridgeScope
import ai.antigem.data.local.routeSharedBridge
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.SessionUsageSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

object ConfirmedProjectionBridgeClient {
    private const val CAPABILITY = "confirmed-projection-v1"
    private val json = Json { encodeDefaults = true }
    private val mediaType = "application/json".toMediaType()
    private val http by lazy {
        SharedHttpClient.root.newBuilder()
            .callTimeout(3, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .build()
    }

    @Serializable
    data class Snapshot(
        val messages: List<ChatMessage>,
        val runState: AgentRunSnapshot,
        val contextState: ContextWindowState,
        val sessionUsage: SessionUsageSummary,
    )

    @Serializable
    private data class Update(
        val provider: String,
        val conversationId: String,
        val sourceRevision: Long,
        val snapshot: Snapshot,
    )

    fun localScope(): String? = RustPublicServices.localSharedBridgeScope(CAPABILITY)

    suspend fun publish(
        scope: String,
        provider: String,
        conversationId: String,
        sourceRevision: Long,
        snapshot: Snapshot,
    ) = withContext(Dispatchers.IO) {
        val update = Update(provider, conversationId, sourceRevision, snapshot)
        val request = Request.Builder()
            .url(AuthPreferences.currentBridgeHttpUrl.trimEnd('/') + "/api/trajectory/confirmed")
            .tag(RustPublicServices.TrajectoryRequest::class.java, RustPublicServices.TrajectoryRequest(scope))
            .post(json.encodeToString(update).toRequestBody(mediaType))
            .build()
        val routed = RustPublicServices.routeSharedBridge(request, scope, CAPABILITY)
        http.newCall(routed).execute().use { response ->
            check(response.isSuccessful) { "Rust projection rejected with HTTP ${response.code}" }
        }
    }
}
