package ai.antigem.domain.chat

import ai.antigem.data.remote.AgyHubClient
import ai.antigem.domain.model.ChatMessage
import android.util.Log
import org.json.JSONObject

/**
 * JSON trajectory codec for offline archive export/import fallbacks.
 * Uses native AGY JSON steps directly without generated protobuf types.
 */
object AgyTrajectoryArchiveCodec {
    private const val TAG = "AgyTrajectoryArchive"

    data class TrajectoryFallback(
        val stepJsonEntries: List<String>,
        val messages: List<ChatMessage>,
    )

    suspend fun loadTrajectoryFallback(
        agyHubClient: AgyHubClient,
        conversationId: String,
    ): Result<TrajectoryFallback> =
        agyHubClient.getCascadeTrajectorySteps(conversationId).map { steps ->
            TrajectoryFallback(
                stepJsonEntries = steps.map { it.toString() },
                messages = ProtoStepTranscriptMapper.projectSteps(steps, conversationId),
            )
        }

    fun decodeJsonStepsToMessages(
        stepJsonEntries: List<String>,
        conversationId: String,
    ): List<ChatMessage> {
        if (stepJsonEntries.isEmpty()) return emptyList()
        val steps = ArrayList<JSONObject>(stepJsonEntries.size)
        for (entry in stepJsonEntries) {
            try {
                steps.add(JSONObject(entry))
            } catch (e: Exception) {
                Log.w(TAG, "Error decoding step_json entry: ${e.message}")
            }
        }
        return if (steps.isNotEmpty()) {
            ProtoStepTranscriptMapper.projectSteps(steps, conversationId)
        } else {
            emptyList()
        }
    }
}
