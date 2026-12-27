package ai.antigem.domain.chat

import ai.antigem.data.remote.AgyHubClient
import ai.antigem.domain.model.ChatMessage
import android.util.Base64
import android.util.Log
import exa.language_server_pb.Step

/**
 * Wire-protobuf codec bridge for `.antigem` trajectory export/import fallbacks.
 *
 * Isolates `exa.language_server_pb.Step` encoding/decoding inside `core-bridge` so
 * UI modules (`core-ui-components`, `feature-chat`) remain free of protobuf types.
 */
object AgyTrajectoryArchiveCodec {
    private const val TAG = "AgyTrajectoryArchive"

    data class EncodedTrajectoryFallback(
        val encodedStepsBase64: List<String>,
        val messages: List<ChatMessage>,
    )

    suspend fun loadEncodedTrajectoryFallback(
        agyHubClient: AgyHubClient,
        conversationId: String,
    ): Result<EncodedTrajectoryFallback> =
        agyHubClient.getCascadeTrajectorySteps(conversationId).map { steps ->
            val encoded = steps.map { step ->
                Base64.encodeToString(Step.ADAPTER.encode(step), Base64.NO_WRAP)
            }
            EncodedTrajectoryFallback(
                encodedStepsBase64 = encoded,
                messages = ProtoStepTranscriptMapper.projectSteps(steps, conversationId),
            )
        }

    fun decodeProtoStepsToMessages(
        encodedStepsBase64: List<String>,
        conversationId: String,
    ): List<ChatMessage> {
        if (encodedStepsBase64.isEmpty()) return emptyList()
        val steps = ArrayList<Step>(encodedStepsBase64.size)
        for (encoded in encodedStepsBase64) {
            try {
                val bytes = Base64.decode(encoded, Base64.NO_WRAP)
                steps.add(Step.ADAPTER.decode(bytes))
            } catch (e: Exception) {
                Log.w(TAG, "Error decoding proto_step entry: ${e.message}")
            }
        }
        return if (steps.isNotEmpty()) {
            ProtoStepTranscriptMapper.projectSteps(steps, conversationId)
        } else {
            emptyList()
        }
    }
}
