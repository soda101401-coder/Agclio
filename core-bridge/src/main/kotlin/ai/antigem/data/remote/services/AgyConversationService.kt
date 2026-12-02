package ai.antigem.data.remote.services

import android.util.Log
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient.SummariesUpdate

import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.*

import exa.language_server_pb.CascadeConfig
import exa.language_server_pb.CascadePlannerConfig
import exa.language_server_pb.CascadeRunStatus
import exa.language_server_pb.ConversationAnnotations
import exa.language_server_pb.ClientTrajectoryVerbosity
import exa.language_server_pb.CortexStepType
import exa.language_server_pb.DeleteCascadeTrajectoryRequest
import exa.language_server_pb.ForkConversationRequest
import exa.language_server_pb.GetCascadeTrajectoryStepsRequest
import exa.language_server_pb.JetboxSubscribeToSummariesRequest
import exa.language_server_pb.Model
import exa.language_server_pb.ModelOrAlias
import exa.language_server_pb.RevertToCascadeStepRequest
import exa.language_server_pb.Step
import exa.language_server_pb.UpdateConversationAnnotationsRequest

/**
 * Dedicated RPC service for conversation lifecycle: summaries subscription, step counting,
 * conversation forking, deletion, trajectory loading, and message reverting.
 */
class AgyConversationService {
    companion object {
        private const val TAG = "AgyConversationService"
        val instance by lazy { AgyConversationService() }
    }

    /**
     * Subscribes to live conversation summary updates pushed by the AGY daemon via typed Wire LanguageServerService.
     */
    fun subscribeToSummaries(hubUrl: String = AuthPreferences.currentHubUrl, cloud: Boolean = false): Flow<SummariesUpdate> = flow {
        if (!ai.antigem.data.remote.AgyBridgeService.instance.awaitHubReady(timeoutMs = 10_000L)) {
            throw Exception("Antigravity Hub is not running")
        }
        // cloud = the account's Antigravity cloud chats (Remote Agents), which the hub lists on request
        val request = if (cloud) JetboxSubscribeToSummariesRequest(backend = exa.language_server_pb.BackendType.BACKEND_TYPE_REMOTE_AICODE)
            else JetboxSubscribeToSummariesRequest()
        lateinit var verifyOrigin: () -> Unit
        var localBinding: ai.antigem.data.local.LocalServerManager.AgyHubRpcBinding? = null
        boundAgyHubStream(hubUrl, request, onBinding = { verifyOrigin = it }, onLocalBinding = { localBinding = it }) { it.JetboxSubscribeToSummaries() }
            .collect { response ->
                try {
                    verifyOrigin()
                    val frameList = mutableListOf<Conversation>()
                    val removedIds = response.deletes.toMutableSet()

                    for ((cid, summaryObj) in response.updates) {
                        if (localBinding?.let { !ai.antigem.data.local.LocalServerManager.observeAgyHubCascade(it, cid, cloud || summaryObj.cloud) } == true) continue
                        val annotations = summaryObj.annotations
                        if (annotations != null) lastAnnotations[cid] = BoundAnnotation(annotations, verifyOrigin) else lastAnnotations.remove(cid)
                        val annTitle = annotations?.title?.takeIf { it.isNotBlank() }
                        val rawSummary = summaryObj.summary.takeIf { it.isNotBlank() }
                        val stepCount = summaryObj.step_count
                        val status = summaryObj.status
                        val isDeleted = status == CascadeRunStatus.CASCADE_RUN_STATUS_UNSPECIFIED && summaryObj.killed

                        val hasContent = (annTitle != null || rawSummary != null || stepCount > 0) && !isDeleted
                        if (!hasContent) {
                            removedIds.add(cid)
                            continue
                        }

                        val summary = annTitle ?: rawSummary ?: "Conversation"
                        val lastModEpoch = summaryObj.last_modified_time?.let { ts ->
                            ts.seconds * 1000L + (ts.nanos / 1_000_000L)
                        } ?: System.currentTimeMillis()

                        val createdEpoch = summaryObj.created_time?.let { ts ->
                            ts.seconds * 1000L + (ts.nanos / 1_000_000L)
                        } ?: lastModEpoch

                        val notFullyIdle = summaryObj.not_fully_idle
                        val hasActivity = summaryObj.has_activity
                        val isRunning = status == CascadeRunStatus.CASCADE_RUN_STATUS_RUNNING

                        val metaObj = summaryObj.trajectory_metadata
                        val parentCid = metaObj?.parent_conversation_id?.takeIf { it.isNotBlank() }
                            ?: summaryObj.fork_parent_conversation_id.takeIf { it.isNotBlank() }
                        val subagentSpec = metaObj?.subagent_spec
                        val subagentRole = subagentSpec?.role?.takeIf { it.isNotBlank() }
                        val subagentTypeName = subagentSpec?.type_name?.takeIf { it.isNotBlank() }
                        val nestingDepth = metaObj?.nesting_depth ?: 0

                        val wsUri = metaObj?.workspace_uris?.firstOrNull { it.isNotBlank() }
                            ?: summaryObj.workspaces.firstOrNull()?.workspace_folder_absolute_uri?.takeIf { it.isNotBlank() }
                            ?: ""

                        frameList.add(
                            Conversation(
                                id = cid,
                                // a summary made from the first prompt can carry the app's hidden blocks
                                title = ai.antigem.data.remote.PromptExpansion.cleanTitle(summary),
                                modelId = "",
                                sessionId = cid,
                                summary = summary,
                                createdAt = createdEpoch,
                                updatedAt = lastModEpoch,
                                isRunning = isRunning,
                                notFullyIdle = notFullyIdle,
                                hasActivity = hasActivity,
                                runStatus = status.name,
                                stepCount = stepCount,
                                workspaceUri = wsUri,
                                parentConversationId = parentCid,
                                subagentRole = subagentRole,
                                subagentTypeName = subagentTypeName,
                                nestingDepth = nestingDepth,
                                archived = annotations?.archived == true,
                                cloudProjectId = if (cloud || summaryObj.cloud) metaObj?.project_id.orEmpty() else null
                            )
                        )
                    }
                    verifyOrigin()
                    emit(SummariesUpdate(frameList, removedIds))
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    verifyOrigin()
                    Log.e(TAG, "Error processing conversation updates: ${e.message}", e)
                }
            }
    }.flowOn(Dispatchers.IO)

    /**
     * Gets raw step count for a conversation
     */
    suspend fun getRawStepCount(cascadeId: String, hubUrl: String = AuthPreferences.currentHubUrl): Int =
        withContext(Dispatchers.IO) {
            val req = GetCascadeTrajectoryStepsRequest(
                cascade_id = cascadeId,
                trajectory_verbosity = ClientTrajectoryVerbosity.CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_UNSPECIFIED
            )
            withAgyHubCascade(hubUrl, cascadeId) { client -> client.GetCascadeTrajectorySteps().execute(req) }.map { res ->
                res.steps.size
            }.getOrDefault(0)
        }

    /**
     * Forks conversation up to the specified stepIndex (or latest step if null)
     */
    suspend fun forkConversation(
        sourceCascadeId: String,
        forkAtStepIndex: Int? = null,
        hubUrl: String = AuthPreferences.currentHubUrl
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
            fork_at_step_index = targetStep
        )
        val response = client.ForkConversation().execute(req)
        check(response.new_cascade_id.isNotBlank()) { "Hub 未返回分叉会话身份。" }
        response.new_cascade_id
    }

    /**
     * Deletes a conversation trajectory from daemon storage
     */
    suspend fun deleteCascadeTrajectory(
        cascadeId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val req = DeleteCascadeTrajectoryRequest(cascade_id = cascadeId)
        withAgyHubCascade(hubUrl, cascadeId) { client -> client.DeleteCascadeTrajectory().execute(req); true }
    }

    /**
     * Sets a custom conversation title. Stored by the daemon in ConversationAnnotations.title; the summaries stream
     * pushes it back. merge_annotations keeps the other annotations (pinned, archived, tags, ...).
     */
    suspend fun updateConversationTitle(
        cascadeId: String,
        title: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val req = UpdateConversationAnnotationsRequest(
            cascade_ids = listOf(cascadeId),
            annotations = ConversationAnnotations(title = title),
            merge_annotations = true
        )
        withAgyHubCascade(hubUrl, cascadeId) { it.UpdateConversationAnnotations().execute(req); Unit }
    }

    /** The annotations the summaries stream last pushed per chat (archive toggling sends them back whole). */
    private class BoundAnnotation(val value: ConversationAnnotations, val verify: () -> Unit)
    private val lastAnnotations = java.util.concurrent.ConcurrentHashMap<String, BoundAnnotation>()

    /**
     * Archives or unarchives a chat (ConversationAnnotations.archived, as the Antigravity IDE does). The known
     * annotations are sent back whole without merging: a merge may skip `archived = false`, the proto default.
     */
    suspend fun setConversationArchived(
        cascadeId: String,
        archived: Boolean,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val stamp = exa.language_server_pb.Timestamp(seconds = now / 1000, nanos = ((now % 1000) * 1_000_000).toInt())
        withAgyHubCascade(hubUrl, cascadeId) { client ->
        val cached = lastAnnotations[cascadeId]
        cached?.verify?.invoke()
        val known = cached?.value
        val req = UpdateConversationAnnotationsRequest(
            cascade_ids = listOf(cascadeId),
            annotations = (known ?: ConversationAnnotations()).copy(archived = archived, archival_status_timestamp = stamp),
            merge_annotations = known == null
        )
        cached?.verify?.invoke()
        client.UpdateConversationAnnotations().execute(req)
        Unit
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

    /**
     * Reverts a user message turn on the AGY hub daemon trajectory.
     * If [targetStepIndex] is provided, reverts to the step before that user message.
     * If [targetStepIndex] is null, reverts to the step before the last user message.
     */
    suspend fun revertUserMessage(
        cascadeId: String,
        modelEnum: String = "",
        targetStepIndex: Int? = null,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Int> = withAgyHubCascade(hubUrl, cascadeId) { client ->
        val steps = client.GetCascadeTrajectorySteps().execute(
            GetCascadeTrajectoryStepsRequest(
                cascade_id = cascadeId,
                trajectory_verbosity = ClientTrajectoryVerbosity.CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_UNSPECIFIED
            )
        ).steps
        fun isUserStep(step: Step): Boolean =
            step.type == CortexStepType.CORTEX_STEP_TYPE_USER_INPUT || step.user_input != null
        val userStep = targetStepIndex ?: steps.indexOfLast(::isUserStep)
        require(userStep in steps.indices && isUserStep(steps[userStep])) { "无法确认要回退的用户消息。" }
        if (userStep == 0) {
            client.DeleteCascadeTrajectory().execute(DeleteCascadeTrajectoryRequest(cascade_id = cascadeId))
            return@withAgyHubCascade -1
        }
        val targetStep = userStep - 1
        val resolvedModelStr = ai.antigem.data.remote.AgyHubClient.resolveModelEnum(modelEnum)
        val modelProto = toModelProto(resolvedModelStr)

        val req = RevertToCascadeStepRequest(
            cascade_id = cascadeId,
            step_index = targetStep,
            conversation_only = true,
            override_config = CascadeConfig(
                planner_config = CascadePlannerConfig(
                    requested_model = if (modelProto != null) ModelOrAlias(model = modelProto) else null
                )
            )
        )
        client.RevertToCascadeStep().execute(req)
        targetStep
    }

    suspend fun revertLastUserMessage(
        cascadeId: String,
        modelEnum: String = "",
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Int> = revertUserMessage(cascadeId, modelEnum, null, hubUrl)
}

