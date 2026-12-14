package ai.antigem.data.remote.services

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyHubClient.AgyMediaItem
import ai.antigem.data.remote.AgyHubClient.Companion.resolveModelEnum

import ai.antigem.data.remote.dto.AskQuestionResponseItemDto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

import exa.language_server_pb.ApprovalInteraction
import exa.language_server_pb.AskQuestionEntry
import exa.language_server_pb.AskQuestionInteraction
import exa.language_server_pb.AskQuestionOption
import exa.language_server_pb.AutoCommandConfig
import exa.language_server_pb.BuiltinAgentConfig
import exa.language_server_pb.CancelCascadeInvocationRequest
import exa.language_server_pb.CancelCascadeStepsRequest
import exa.language_server_pb.CascadeBrowserActionInteraction
import exa.language_server_pb.CascadeCommandsAutoExecution
import exa.language_server_pb.CascadeConfig
import exa.language_server_pb.CascadeExecutorConfig
import exa.language_server_pb.CascadeMcpInteraction
import exa.language_server_pb.CascadePlannerConfig
import exa.language_server_pb.CascadeReadUrlContentInteraction
import exa.language_server_pb.CascadeToolConfig
import exa.language_server_pb.CascadeUserInteraction
import exa.language_server_pb.ConversationHistoryConfig
import exa.language_server_pb.CortexTrajectorySource
import exa.language_server_pb.CustomAgentSpec
import exa.language_server_pb.DefaultAgentConfig
import exa.language_server_pb.DeleteAgentMessageRequest
import exa.language_server_pb.HandleCascadeUserInteractionRequest
import exa.language_server_pb.Media
import exa.language_server_pb.MessageDeliveryStrategy
import exa.language_server_pb.Model
import exa.language_server_pb.ModelOrAlias
import exa.language_server_pb.NotifyUserConfig
import exa.language_server_pb.PermissionInteraction
import exa.language_server_pb.PermissionScope
import exa.language_server_pb.ProjectEnvironmentConfig
import exa.language_server_pb.ResolveOutstandingStepsRequest
import exa.language_server_pb.RunCommandToolConfig
import exa.language_server_pb.SendUserCascadeMessageRequest
import exa.language_server_pb.StartCascadeRequest
import exa.language_server_pb.TextOrScopeItem
import exa.language_server_pb.ContextScopeItem
import exa.language_server_pb.GetSlashCommandsRequest
import exa.language_server_pb.SlashCommandDefinition
import exa.language_server_pb.SlashCommandScopeItem
import exa.language_server_pb.SlashCommandType
import okio.ByteString
import okio.ByteString.Companion.decodeBase64

/**
 * Dedicated RPC service for chat sessions: starting cascades, sending prompts, streaming state frames,
 * canceling invocations/steps, handling interactive approvals, and resolving blocking steps.
 */
class AgyChatService {
    companion object {
        val instance by lazy { AgyChatService() }

        /** The tag a sent message carries in its user-input step / queued entry (same format as the hub web UI). */
        fun clientMsgTag(clientMessageId: String) = "client_msg:$clientMessageId"

        /** Stored alongside the native message tag; survives trajectory replay without changing the prompt. */
        const val STEERING_TAG = "agclio:steer"

        internal fun promptTags(clientMessageId: String?, isSupplement: Boolean): List<String> = buildList {
            if (!clientMessageId.isNullOrBlank()) add(clientMsgTag(clientMessageId))
            if (isSupplement) add(STEERING_TAG)
        }

        // Only a leading command token is executable; ordinary absolute paths such as /a/b remain text.
        internal fun slashName(text: String): String? =
            Regex("""^/([A-Za-z0-9_.:-]+)(?=\s|$)""").find(text.trimStart())?.groupValues?.get(1)

        /** Keep the Hub's actual command metadata, rather than asking the model to interpret /name. */
        internal fun nativeSlashItems(
            text: String, definitions: List<SlashCommandDefinition>, compactAction: Boolean = false,
        ): List<TextOrScopeItem> {
            if (compactAction) require(text == "/compact")
            val name = slashName(text) ?: return listOf(TextOrScopeItem(text = text))
            val definition = definitions.singleOrNull { command ->
                command.info?.let { info ->
                    info.name.removePrefix("/") == name &&
                        (info.type == SlashCommandType.SLASH_COMMAND_TYPE_SYSTEM ||
                            info.type == SlashCommandType.SLASH_COMMAND_TYPE_SKILL)
                } == true
            } ?: error("当前 AGY Hub 会话不支持 /$name；请使用原生终端或选择已支持的命令。")
            if (compactAction) {
                // A refreshed catalog must not turn the context action into a same-named skill.
                require(definition.info?.type == SlashCommandType.SLASH_COMMAND_TYPE_SYSTEM &&
                    definition.info?.plugin?.name.isNullOrBlank()) { "AGY Hub 未提供原生 /compact" }
            }
            val tail = text.trimStart().substring(name.length + 1).trim()
            val arguments = definition.arguments
            val values = linkedMapOf<String, String>()
            if (arguments.size == 1) {
                val arg = arguments.single()
                require(tail.isNotBlank() || !arg.required || arg.default_value.isNotBlank()) {
                    "/$name 缺少参数："+arg.name
                }
                if (tail.isNotBlank()) values[arg.name] = tail
            } else if (arguments.size > 1) {
                // A multi-argument command uses positional tokens, with the last argument consuming the remainder.
                // Quoted individual arguments may contain spaces.
                val tokens = Regex("""(?:"[^"]*"|'[^']*'|\S+)""").findAll(tail).map { it.value }.toList()
                for ((index, arg) in arguments.withIndex()) {
                    val raw = if (index == arguments.lastIndex) tokens.drop(index).joinToString(" ")
                        else tokens.getOrNull(index).orEmpty()
                    val value = raw.removeSurrounding("\"").removeSurrounding("'")
                    require(value.isNotBlank() || !arg.required || arg.default_value.isNotBlank()) {
                        "/$name 缺少参数："+arg.name
                    }
                    if (value.isNotBlank()) values[arg.name] = value
                }
            }
            return buildList {
                add(TextOrScopeItem(item = ContextScopeItem(slash_command = SlashCommandScopeItem(
                    info = definition.info, argument_values = values
                ))))
                // Commands/skills without a named argument schema can still receive a task as accompanying text.
                if (arguments.isEmpty() && tail.isNotBlank()) add(TextOrScopeItem(text = tail))
            }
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
     * Starts a new conversation session on the daemon via typed AgyLanguageService.
     */
    suspend fun startCascade(
        cascadeId: String = UUID.randomUUID().toString(),
        modelEnum: String = "",
        workspaceUri: String = "",
        hubUrl: String = AuthPreferences.currentHubUrl,
        /** Start it as an Antigravity cloud chat (Remote Agents) in this cloud project; null = on the hub's machine. */
        cloudProjectId: String? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        val cid = cascadeId
        val resolvedModelStr = resolveModelEnum(modelEnum)
        val modelProto = toModelProto(resolvedModelStr)
        val normalizedUri = if (workspaceUri.isNotBlank() && cloudProjectId == null) {
            if (workspaceUri.startsWith("file://")) workspaceUri else "file://$workspaceUri"
        } else ""

        val req = StartCascadeRequest(
            cascade_id = cid,
            source = CortexTrajectorySource.CORTEX_TRAJECTORY_SOURCE_CASCADE_CLIENT,
            requested_model = modelProto ?: Model.MODEL_UNSPECIFIED,
            workspace_uris = if (normalizedUri.isNotBlank()) listOf(normalizedUri) else emptyList(),
            override_workspace_uris = if (normalizedUri.isNotBlank()) listOf(normalizedUri) else emptyList(),
            // a cloud chat: the hub runs it in a Google VM with the project's repos (as the Antigravity app does)
            backend = if (cloudProjectId != null) exa.language_server_pb.BackendType.BACKEND_TYPE_REMOTE_AICODE else exa.language_server_pb.BackendType.BACKEND_TYPE_UNSPECIFIED,
            project_env_config = cloudProjectId?.let {
                exa.language_server_pb.ProjectEnvironmentConfig(
                    project_id = it,
                    default_project_environment = exa.language_server_pb.DefaultProjectEnvironment()
                )
            }
        )

        withAgyHubCascade(hubUrl, cid, createCloud = cloudProjectId != null) { it.StartCascade().execute(req); cid }
    }

    /**
     * Constructs and sends the full prompt message payload via typed AgyLanguageService.
     */
    suspend fun sendUserPrompt(
        cascadeId: String,
        text: String,
        modelEnum: String = "",
        autoExecutionPolicy: String = "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER",
        media: List<AgyMediaItem> = emptyList(),
        hubUrl: String = AuthPreferences.currentHubUrl,
        // NEXT_INVOCATION delivers at the next model invocation; it does not cancel the running tool.
        // WHEN_IDLE queues until the current turn ends.
        deliveryStrategy: MessageDeliveryStrategy = MessageDeliveryStrategy.MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE,
        // tagged `client_msg:<id>` (as the hub web UI does), so the echoed step / queued entry can be recognised
        clientMessageId: String? = null,
        // media already in daemon form (a queued message sent again with "Send now")
        rawMedia: List<Media> = emptyList(),
        // a cloud chat (Remote Agents) ignores requested_model after its start; it switches models by plan_model
        cloud: Boolean = false,
        // Only an explicit in-flight instruction is a supplement, regardless of delivery strategy.
        isSupplement: Boolean = false,
        compactScope: ai.antigem.data.remote.SlashCommandsCache.Scope? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val resolvedModelStr = resolveModelEnum(modelEnum)
        val modelProto = toModelProto(resolvedModelStr)
        val promptText = if (text.isNotBlank()) text else if (media.isNotEmpty()) (media.firstOrNull()?.description ?: "Voice note") else ""

        val autoPolicyVal = when (autoExecutionPolicy) {
            "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER" -> CascadeCommandsAutoExecution.CASCADE_COMMANDS_AUTO_EXECUTION_EAGER
            "CASCADE_COMMANDS_AUTO_EXECUTION_AUTO" -> CascadeCommandsAutoExecution.CASCADE_COMMANDS_AUTO_EXECUTION_AUTO
            "CASCADE_COMMANDS_AUTO_EXECUTION_OFF" -> CascadeCommandsAutoExecution.CASCADE_COMMANDS_AUTO_EXECUTION_OFF
            "CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX" -> CascadeCommandsAutoExecution.CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX
            else -> CascadeCommandsAutoExecution.CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED
        }

        val mediaItems = media.map { m ->
            val isImageOrAudio = m.mimeType.startsWith("image/") || m.mimeType.startsWith("audio/")
            val rawBytes = if (isImageOrAudio && m.base64.isNotBlank()) {
                m.base64.decodeBase64() ?: ByteString.EMPTY
            } else ByteString.EMPTY

            Media(
                mime_type = m.mimeType,
                inline_data = rawBytes,
                duration_seconds = if (m.durationSeconds > 0) m.durationSeconds.toFloat() else 0f,
                description = m.description,
                uri = m.uri ?: ""
            )
        }

        val req = SendUserCascadeMessageRequest(
            cascade_id = cascadeId,
            items = listOf(TextOrScopeItem(text = promptText)),
            media = mediaItems + rawMedia,
            cascade_config = CascadeConfig(
                planner_config = CascadePlannerConfig(
                    tool_config = CascadeToolConfig(
                        run_command = RunCommandToolConfig(
                            auto_command_config = AutoCommandConfig(
                                auto_execution_policy = autoPolicyVal
                            ).takeUnless { autoPolicyVal == CascadeCommandsAutoExecution.CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED }
                        ),
                        notify_user = NotifyUserConfig()
                    ),
                    requested_model = if (modelProto != null) ModelOrAlias(model = modelProto) else null,
                    plan_model = if (cloud && modelProto != null) modelProto else Model.MODEL_UNSPECIFIED,
                    use_ai_credits = false,
                    supports_latex_rendering = true
                ),
                executor_config = CascadeExecutorConfig(use_core_direct = true),
                conversation_history_config = ConversationHistoryConfig()
            ),
            custom_agent_spec = CustomAgentSpec(
                builtin_agent = BuiltinAgentConfig(
                    default_agent = DefaultAgentConfig(
                        is_google = false,
                        is_interactive = true
                    )
                )
            ),
            delivery_strategy = deliveryStrategy,
            tags = promptTags(clientMessageId, isSupplement),
            client_message_id = clientMessageId.orEmpty()
        )

        withAgyHubCascade(hubUrl, cascadeId) { client ->
            if (compactScope != null) require(promptText == "/compact" && media.isEmpty() && rawMedia.isEmpty() &&
                compactScope.cascadeId == cascadeId && compactScope.hubUrl == hubUrl && cascadeId.isNotBlank())
            val items = if (slashName(promptText) == null) req.items else {
                val definitions = client.GetSlashCommands().execute(GetSlashCommandsRequest(
                    cascade_id = cascadeId,
                    workspace_uris = compactScope?.let { scope ->
                        listOf(scope.workspaceUri).filter { it.isNotBlank() && scope.projectId.isBlank() }
                    }.orEmpty(),
                    project_id = compactScope?.projectId.orEmpty(),
                    enable_personal = true
                )).commands
                if (compactScope != null) check(ai.antigem.data.remote.SlashCommandsCache.getCachedSync(compactScope)
                    .any { it.command == "/compact" && it.type == "command" && it.pluginName.isNullOrBlank() })
                nativeSlashItems(promptText, definitions, compactAction = compactScope != null)
            }
            client.SendUserCascadeMessage().execute(req.copy(items = items))
            Unit
        }
    }

    /**
     * Streams real-time updates for an active conversation via StreamAgentStateUpdates using typed AgyLanguageService.
     */
    fun streamAgentStateUpdates(
        cascadeId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Flow<exa.language_server_pb.StreamAgentStateUpdatesResponse> {
        val req = exa.language_server_pb.StreamAgentStateUpdatesRequest(
            conversation_id = cascadeId,
            subscriber_id = UUID.randomUUID().toString(),
            trajectory_verbosity = exa.language_server_pb.ClientTrajectoryVerbosity.CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_PROD_UI
        )
        return boundAgyHubStream(hubUrl, req, cascadeId = cascadeId) { it.StreamAgentStateUpdates() }
    }


    /**
     * Cancels / aborts running generation or commands via typed AgyLanguageService
     */
    /** Removes a queued (pending) message from a conversation's queue (the hub web UI's "Delete"). */
    suspend fun deleteAgentMessage(
        cascadeId: String,
        messageId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withAgyHubCascade(hubUrl, cascadeId) { client ->
        require(cascadeId.isNotBlank() && messageId.isNotBlank())
        client.DeleteAgentMessage().execute(DeleteAgentMessageRequest(message_id = messageId, recipient = cascadeId))
        Unit
    }

    suspend fun cancelCascadeInvocation(
        cascadeId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        withAgyHubCascade(hubUrl, cascadeId) { client ->
            client.CancelCascadeInvocation().execute(
                CancelCascadeInvocationRequest(
                cascade_id = cascadeId,
                kill_background_tasks = true
            )
            )
            Unit
        }
    }

    /**
     * Selectively cancels specific step indices without aborting the entire cascade session.
     */
    suspend fun cancelCascadeSteps(
        cascadeId: String,
        stepIndices: List<Int>,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        withAgyHubCascade(hubUrl, cascadeId) { client ->
            client.CancelCascadeSteps().execute(
                CancelCascadeStepsRequest(
                cascade_id = cascadeId,
                step_indices = stepIndices
            )
            )
            Unit
        }
    }

    /**
     * Handles interactive user approval or denial for cascade permission steps.
     */
    suspend fun handleCascadeUserInteraction(
        cascadeId: String,
        stepIndex: Int,
        trajectoryId: String = "",
        allow: Boolean = true,
        scope: String = "PERMISSION_SCOPE_ONCE",
        userDenyInstruction: String = "",
        interactionType: String = "permission",
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val permScope = when (scope.uppercase()) {
            "PERMISSION_SCOPE_CONVERSATION", "CONVERSATION" -> PermissionScope.PERMISSION_SCOPE_CONVERSATION
            "PERMISSION_SCOPE_WORKSPACE" -> PermissionScope.PERMISSION_SCOPE_WORKSPACE
            "WORKSPACE", "PERMISSION_SCOPE_PROJECT", "PROJECT" -> PermissionScope.PERMISSION_SCOPE_PROJECT
            "PERMISSION_SCOPE_GLOBAL", "GLOBAL", "PERMISSION_SCOPE_PERMANENT" -> PermissionScope.PERMISSION_SCOPE_GLOBAL
            else -> PermissionScope.PERMISSION_SCOPE_ONCE
        }

        val interaction = when (interactionType.lowercase()) {
            "mcp" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                mcp = CascadeMcpInteraction(confirm = allow)
            )
            "approvalinteraction", "approval_interaction" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                approval_interaction = ApprovalInteraction(confirm = allow)
            )
            "readurlcontent", "read_url_content" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                read_url_content = CascadeReadUrlContentInteraction(confirm = allow)
            )
            "browseraction", "browser_action" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                browser_action = CascadeBrowserActionInteraction(confirm = allow)
            )
            else -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                permission = PermissionInteraction(
                    allow = allow,
                    scope = if (allow) permScope else PermissionScope.PERMISSION_SCOPE_ONCE,
                    user_deny_instruction = if (!allow) userDenyInstruction.ifBlank { "User rejected this command." } else ""
                )
            )
        }

        val req = HandleCascadeUserInteractionRequest(
            cascade_id = cascadeId,
            interaction = interaction
        )

        // A rejected or ambiguous approval must not be replaced with a broader
        // resolve-all operation. Only the explicit targeted native request.
        withAgyHubCascade(hubUrl, cascadeId) { it.HandleCascadeUserInteraction().execute(req); Unit }
    }

    /**
     * Handles interactive ask_question tool submissions and skips with structured responses.
     */
    suspend fun handleAskQuestionInteraction(
        cascadeId: String,
        stepIndex: Int,
        trajectoryId: String = "",
        responses: List<AskQuestionResponseItemDto>,
        hubUrl: String = AuthPreferences.currentHubUrl,
        cancelled: Boolean = false
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val entries = responses.map { item ->
            AskQuestionEntry(
                question = item.question,
                options = item.options.map { opt ->
                    AskQuestionOption(
                        id = opt.id,
                        text = opt.text.ifBlank { opt.label }
                    )
                },
                is_multi_select = item.isMultiSelect ?: false,
                selected_option_ids = item.selectedOptionIds ?: emptyList(),
                write_in_response = item.writeInResponse ?: "",
                skipped = item.skipped ?: false
            )
        }

        val interaction = CascadeUserInteraction(
            trajectory_id = trajectoryId,
            step_index = stepIndex,
            ask_question = AskQuestionInteraction(
                responses = entries,
                cancelled = cancelled
            )
        )

        val req = HandleCascadeUserInteractionRequest(
            cascade_id = cascadeId,
            interaction = interaction
        )

        withAgyHubCascade(hubUrl, cascadeId) { it.HandleCascadeUserInteraction().execute(req); Unit }
    }

    /**
     * Resolves all outstanding or blocking steps in a cascade via typed AgyLanguageService
     */
    suspend fun resolveOutstandingSteps(
        cascadeId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Result<Unit> = withContext(Dispatchers.IO) {
        withAgyHubCascade(hubUrl, cascadeId) { client ->
            client.ResolveOutstandingSteps().execute(
                ResolveOutstandingStepsRequest(cascade_id = cascadeId)
            )
            Unit
        }
    }
}

