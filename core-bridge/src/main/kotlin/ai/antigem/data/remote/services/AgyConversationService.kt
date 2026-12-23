package ai.antigem.data.remote.services

import android.util.Log
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient.SummariesUpdate
import ai.antigem.domain.model.Conversation
import exa.language_server_pb.BackendType
import exa.language_server_pb.CascadeConfig
import exa.language_server_pb.CascadePlannerConfig
import exa.language_server_pb.CascadeRunStatus
import exa.language_server_pb.CascadeTrajectorySummary
import exa.language_server_pb.ClientTrajectoryVerbosity
import exa.language_server_pb.ConversationAnnotations
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.DeleteCascadeTrajectoryRequest
import exa.language_server_pb.ForkConversationRequest
import exa.language_server_pb.ForkTarget
import exa.language_server_pb.GetCascadeTrajectoryStepsRequest
import exa.language_server_pb.JetboxSubscribeToSummariesRequest
import exa.language_server_pb.Model
import exa.language_server_pb.ModelOrAlias
import exa.language_server_pb.RevertToCascadeStepRequest
import exa.language_server_pb.Step
import exa.language_server_pb.Timestamp
import exa.language_server_pb.UpdateConversationAnnotationsRequest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * Dedicated RPC service for conversation lifecycle: summaries subscription, step counting,
 * conversation annotations (title, archived, pinned, unread, last view time),
 * conversation forking, deletion, trajectory loading, and message reverting.
 */
class AgyConversationService {
    companion object {
        private const val TAG = "AgyConversationService"
        val instance by lazy { AgyConversationService() }
    }

    private fun toTimestamp(epochMs: Long): Timestamp =
        Timestamp(seconds = epochMs / 1000L, nanos = ((epochMs % 1000L) * 1_000_000L).toInt())

    /**
     * Forks conversation up to the specified stepIndex (or latest step if null).
     */
    suspend fun forkConversation(
        sourceCascadeId: String,
        forkAtStepIndex: Int? = null,
        hubUrl: String = AuthPreferences.currentHubUrl,
        targetForkWorkspace: ForkTarget = ForkTarget.FORK_TARGET_UNSPECIFIED
    ): Result<String> = withAgyHubCascade(hubUrl, sourceCascadeId, forkedId = { it }) { client ->
        val steps = client.GetCascadeTrajectorySteps().execute(
            GetCascadeTrajectoryStepsRequest(
                cascade_id = sourceCascadeId,
                trajectory_verbosity = ClientTrajectoryVerbosity.CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_UNSPECIFIED
            )
        ).steps
        check(steps.isNotEmpty()) { "无法确认可分叉的历史节点。" }
        val targetStep = forkAtStepIndex ?: steps.lastIndex
        require(targetStep in steps.indices) { "分叉节点超出原生历史范围。" }

        val req = ForkConversationRequest(
            source_cascade_id = sourceCascadeId,
            fork_at_step_index = targetStep,
            target_fork_workspace = targetForkWorkspace
        )
        val response = client.ForkConversation().execute(req)
        check(response.new_cascade_id.isNotBlank()) { "Hub 未返回分叉会话身份。" }
        response.new_cascade_id
    }

    /** The annotations the summaries stream last pushed per chat (boolean toggling sends them back whole). */
    private class BoundAnnotation(val value: ConversationAnnotations, val verify: () -> Unit)
    private val lastAnnotations = ConcurrentHashMap<String, BoundAnnotation>()

    private suspend fun updateAnnotationsWhole(
        cascadeId: String,
        hubUrl: String,
        transform: (ConversationAnnotations) -> ConversationAnnotations
    ): Result<Unit> = withContext(Dispatchers.IO) {
        withAgyHubCascade(hubUrl, cascadeId) { client ->
            val cached = lastAnnotations[cascadeId]
            cached?.verify?.invoke()
            val known = cached?.value
            val updated = transform(known ?: ConversationAnnotations())
            val req = UpdateConversationAnnotationsRequest(
                cascade_ids = listOf(cascadeId),
                annotations = updated,
                merge_annotations = known == null
            )
            cached?.verify?.invoke()
            client.UpdateConversationAnnotations().execute(req)
            if (cached != null) {
                lastAnnotations[cascadeId] = BoundAnnotation(updated, cached.verify)
            }
            Unit
        }
    }

    /**
     * Archives or unarchives a chat (ConversationAnnotations.archived, as the Antigravity IDE does). The known
     * annotations are sent back whole without merging: a merge may skip `archived = false`, the proto default.
     */
    suspend fun setConversationArchived(
        cascadeId: String,
        archived: Boolean,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> {
        val stamp = toTimestamp(System.currentTimeMillis())
        return updateAnnotationsWhole(cascadeId, hubUrl) { base ->
            base.copy(archived = archived, archival_status_timestamp = stamp)
        }
    }

    /**
     * Loads raw trajectory steps for a conversation via Wire typed RPC
     */
    suspend fun getCascadeTrajectorySteps(
        cascadeId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<List<Step>> = withContext(Dispatchers.IO) {
        val req = GetCascadeTrajectoryStepsRequest(
            cascade_id = cascadeId,
            trajectory_verbosity = ClientTrajectoryVerbosity.CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_UNSPECIFIED
        )
        withAgyHubCascade(hubUrl, cascadeId) { client -> client.GetCascadeTrajectorySteps().execute(req) }.map { res ->
            res.steps
        }
    }

    private fun toModelProto(name: String?): Model? {
        if (name.isNullOrBlank()) return null
        return try {
            Model.valueOf(name)
        } catch (_: Exception) {
            null
        }
    }

}
