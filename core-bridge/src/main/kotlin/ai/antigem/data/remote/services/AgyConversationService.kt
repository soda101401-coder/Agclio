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

    private fun toEpochMs(ts: Timestamp): Long =
        ts.seconds * 1000L + (ts.nanos / 1_000_000L)

    private fun toTimestamp(epochMs: Long): Timestamp =
        Timestamp(seconds = epochMs / 1000L, nanos = ((epochMs % 1000L) * 1_000_000L).toInt())

    private fun resolveWaitingInteractionType(step: Step): String {
        val ri = step.requested_interaction
        if (ri != null) {
            return when {
                ri.permission != null -> "permission"
                ri.file_permission != null -> "file_permission"
                ri.run_command != null -> "run_command"
                ri.send_command_input != null -> "send_command_input"
                ri.mcp != null -> "mcp"
                ri.ask_question != null -> "ask_question"
                ri.approval_interaction != null -> "approval_interaction"
                ri.read_url_content != null -> "read_url_content"
                ri.elicitation != null -> "elicitation"
                ri.deploy != null -> "deploy"
                ri.browser_action != null -> "browser_action"
                ri.open_browser_url != null -> "open_browser_url"
                ri.execute_browser_javascript != null -> "execute_browser_javascript"
                ri.capture_browser_screenshot != null -> "capture_browser_screenshot"
                ri.click_browser_pixel != null -> "click_browser_pixel"
                ri.open_browser_setup != null -> "open_browser_setup"
                ri.confirm_browser_setup != null -> "confirm_browser_setup"
                else -> "permission"
            }
        }
        return when {
            step.ask_question != null -> "ask_question"
            step.run_command != null -> "run_command"
            step.send_command_input != null -> "send_command_input"
            step.mcp_tool != null -> "mcp"
            step.read_url_content != null -> "read_url_content"
            step.code_action?.file_permission_request != null -> "file_permission"
            else -> "permission"
        }
    }

    private fun resolveWaitingSummary(step: Step): String? {
        val ri = step.requested_interaction
        return ri?.permission?.action_description?.takeIf { it.isNotBlank() }
            ?: ri?.permission?.reason?.takeIf { it.isNotBlank() }
            ?: ri?.file_permission?.absolute_path_uri?.takeIf { it.isNotBlank() }
            ?: ri?.elicitation?.message?.takeIf { it.isNotBlank() }
            ?: ri?.ask_question?.questions?.firstOrNull()?.question?.takeIf { it.isNotBlank() }
            ?: step.ask_question?.questions?.firstOrNull()?.question?.takeIf { it.isNotBlank() }
            ?: step.run_command?.proposed_command_line?.takeIf { it.isNotBlank() }
            ?: step.run_command?.command_line?.takeIf { it.isNotBlank() }
            ?: step.run_command?.command?.takeIf { it.isNotBlank() }
            ?: step.mcp_tool?.let { m ->
                listOfNotNull(
                    m.server_name.takeIf { it.isNotBlank() },
                    m.tool_call?.name?.takeIf { it.isNotBlank() }
                ).joinToString(" · ").takeIf { it.isNotBlank() }
            }
            ?: step.read_url_content?.url?.takeIf { it.isNotBlank() }
            ?: step.code_action?.description?.takeIf { it.isNotBlank() }
            ?: step.code_action?.file_permission_request?.absolute_path_uri?.takeIf { it.isNotBlank() }
            ?: step.write_to_file?.target_file_uri?.takeIf { it.isNotBlank() }
            ?: step.metadata?.tool_summary?.takeIf { it.isNotBlank() }
            ?: step.metadata?.tool_action?.takeIf { it.isNotBlank() }
            ?: step.metadata?.tool_call?.name?.takeIf { it.isNotBlank() }
    }

    private fun extractLatestDigest(summaryObj: CascadeTrajectorySummary): String? {
        val taskEntry = summaryObj.latest_task_boundary_step
        val notifyEntry = summaryObj.latest_notify_user_step
        val taskText = taskEntry?.step?.task_boundary?.let { tb ->
            tb.task_status.takeIf { it.isNotBlank() }
                ?: tb.task_name.takeIf { it.isNotBlank() }
                ?: tb.delta_summary.takeIf { it.isNotBlank() }
                ?: tb.task_summary.takeIf { it.isNotBlank() }
        }
        val notifyText = notifyEntry?.step?.notify_user?.notification_content
            ?.trim()
            ?.lineSequence()
            ?.firstOrNull { it.isNotBlank() }
            ?.take(160)
        return when {
            taskText != null && notifyText != null ->
                if ((notifyEntry?.step_index ?: -1) >= (taskEntry?.step_index ?: -1)) notifyText else taskText
            notifyText != null -> notifyText
            else -> taskText
        }
    }

    private fun extractSummaryModelId(summaryObj: CascadeTrajectorySummary): String {
        val candidates = listOfNotNull(
            summaryObj.latest_notify_user_step,
            summaryObj.latest_task_boundary_step,
            summaryObj.waiting_steps.lastOrNull()
        ).sortedByDescending { it.step_index }
        for (entry in candidates) {
            val meta = entry.step?.metadata ?: continue
            val gen = meta.generator_model.takeUnless { it == Model.MODEL_UNSPECIFIED }?.name
            if (!gen.isNullOrBlank()) return gen
            val req = meta.requested_model?.model?.takeUnless { it == Model.MODEL_UNSPECIFIED }?.name
            if (!req.isNullOrBlank()) return req
        }
        return ""
    }

    /**
     * Subscribes to live conversation summary updates pushed by the AGY daemon via typed Wire LanguageServerService.
     */
    fun subscribeToSummaries(hubUrl: String = AuthPreferences.currentHubUrl, cloud: Boolean = false): Flow<SummariesUpdate> = flow {
        if (!ai.antigem.data.remote.AgyBridgeService.instance.awaitHubReady(timeoutMs = 10_000L)) {
            throw Exception("Antigravity Hub is not running")
        }
        // cloud = the account's Antigravity cloud chats (Remote Agents), which the hub lists on request
        val request = if (cloud) JetboxSubscribeToSummariesRequest(backend = BackendType.BACKEND_TYPE_REMOTE_AICODE)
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
                        val lastModEpoch = summaryObj.last_modified_time?.let(::toEpochMs) ?: System.currentTimeMillis()
                        val createdEpoch = summaryObj.created_time?.let(::toEpochMs) ?: lastModEpoch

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

                        val waitingSteps = summaryObj.waiting_steps
                        val firstWaiting = waitingSteps.firstOrNull()
                        val lastUserViewTimeMs = annotations?.last_user_view_time?.let(::toEpochMs)?.takeIf { it > 0L }

                        frameList.add(
                            Conversation(
                                id = cid,
                                // a summary made from the first prompt can carry the app's hidden blocks
                                title = ai.antigem.data.remote.PromptExpansion.cleanTitle(summary),
                                modelId = extractSummaryModelId(summaryObj),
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
                                cloudProjectId = if (cloud || summaryObj.cloud) metaObj?.project_id.orEmpty() else null,
                                hasUnread = annotations?.marked_as_unread == true,
                                awaitingApproval = waitingSteps.isNotEmpty(),
                                pinned = annotations?.pinned == true,
                                lastUserViewTimeMs = lastUserViewTimeMs,
                                waitingStepCount = waitingSteps.size,
                                waitingStepIndex = firstWaiting?.step_index,
                                waitingTrajectoryId = if (firstWaiting != null) {
                                    summaryObj.trajectory_id.takeIf { it.isNotBlank() }
                                } else null,
                                waitingInteractionType = firstWaiting?.step?.let(::resolveWaitingInteractionType),
                                waitingSummary = firstWaiting?.step?.let(::resolveWaitingSummary),
                                latestDigest = extractLatestDigest(summaryObj),
                                hasActiveChildren = summaryObj.has_active_children,
                                hasRunningSubagents = summaryObj.has_running_subagents,
                                backgroundTaskCount = summaryObj.background_task_count,
                                hideFromConversationList = metaObj?.source_metadata?.hide_from_conversation_list == true,
                                trajectoryType = summaryObj.trajectory_type.name.takeUnless {
                                    it == "CORTEX_TRAJECTORY_TYPE_UNSPECIFIED"
                                },
                                source = summaryObj.source.name.takeUnless {
                                    it == "CORTEX_TRAJECTORY_SOURCE_UNSPECIFIED"
                                }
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
     * Pins or unpins a chat on the Hub (`ConversationAnnotations.pinned`).
     */
    suspend fun setConversationPinned(
        cascadeId: String,
        pinned: Boolean,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = updateAnnotationsWhole(cascadeId, hubUrl) { base ->
        base.copy(pinned = pinned)
    }

    /**
     * Marks a chat as unread or read on the Hub (`ConversationAnnotations.marked_as_unread`).
     */
    suspend fun setConversationMarkedAsUnread(
        cascadeId: String,
        markedAsUnread: Boolean,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = updateAnnotationsWhole(cascadeId, hubUrl) { base ->
        base.copy(marked_as_unread = markedAsUnread)
    }

    /**
     * Records the user's latest view timestamp (`ConversationAnnotations.last_user_view_time`) on the Hub
     * and optionally clears `marked_as_unread`.
     */
    suspend fun updateLastUserViewTime(
        cascadeId: String,
        viewTimeMs: Long = System.currentTimeMillis(),
        clearUnread: Boolean = true,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> {
        val stamp = toTimestamp(viewTimeMs)
        return updateAnnotationsWhole(cascadeId, hubUrl) { base ->
            base.copy(
                last_user_view_time = stamp,
                marked_as_unread = if (clearUnread) false else base.marked_as_unread
            )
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
     * Reverts a cascade directly to [stepIndex] via RevertToCascadeStep RPC.
     */
    suspend fun revertToCascadeStep(
        cascadeId: String,
        stepIndex: Int,
        modelEnum: String = "",
        hubUrl: String = AuthPreferences.currentHubUrl,
        conversationOnly: Boolean = true
    ): Result<Int> = withAgyHubCascade(hubUrl, cascadeId) { client ->
        require(stepIndex >= 0) { "回退节点索引无效。" }
        val resolvedModelStr = ai.antigem.data.remote.AgyHubClient.resolveModelEnum(modelEnum)
        val modelProto = toModelProto(resolvedModelStr)
        val req = RevertToCascadeStepRequest(
            cascade_id = cascadeId,
            step_index = stepIndex,
            conversation_only = conversationOnly,
            override_config = CascadeConfig(
                planner_config = CascadePlannerConfig(
                    requested_model = if (modelProto != null) ModelOrAlias(model = modelProto) else null
                )
            )
        )
        client.RevertToCascadeStep().execute(req)
        stepIndex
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
        hubUrl: String = AuthPreferences.currentHubUrl,
        conversationOnly: Boolean = true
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
            conversation_only = conversationOnly,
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
        hubUrl: String = AuthPreferences.currentHubUrl,
        conversationOnly: Boolean = true
    ): Result<Int> = revertUserMessage(cascadeId, modelEnum, null, hubUrl, conversationOnly)
}
