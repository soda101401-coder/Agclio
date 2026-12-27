package ai.antigem.data.remote.services

import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Dedicated RPC service for loading conversation trajectory steps.
 * Uses framed gRPC-Web JSON transport without generated protobuf stubs.
 */
class AgyConversationService {
    companion object {
        val instance by lazy { AgyConversationService() }
    }

    /**
     * Loads raw trajectory step JSON objects for a conversation via GetCascadeTrajectorySteps.
     */
    suspend fun getCascadeTrajectorySteps(
        cascadeId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<JSONObject>> = withContext(Dispatchers.IO) {
        val req = JSONObject()
            .put("cascadeId", cascadeId)
            .put("stepOffset", 0)
        withAgyHubJsonCascade(hubUrl, cascadeId) { client ->
            client.unary("GetCascadeTrajectorySteps", req, requireBody = true)
                .optJSONArray("steps")
                .mapObjects { it }
        }
    }
}
