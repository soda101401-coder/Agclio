package ai.antigem.data.remote.services

import ai.antigem.data.preferences.AuthPreferences
import exa.language_server_pb.ApprovalInteraction
import exa.language_server_pb.CascadeBrowserActionInteraction
import exa.language_server_pb.CascadeCaptureBrowserScreenshotInteraction
import exa.language_server_pb.CascadeClickBrowserPixelInteraction
import exa.language_server_pb.CascadeConfirmBrowserSetupInteraction
import exa.language_server_pb.CascadeDeployInteraction
import exa.language_server_pb.CascadeExecuteBrowserJavaScriptInteraction
import exa.language_server_pb.CascadeMcpInteraction
import exa.language_server_pb.CascadeOpenBrowserSetupInteraction
import exa.language_server_pb.CascadeOpenBrowserUrlInteraction
import exa.language_server_pb.CascadeReadUrlContentInteraction
import exa.language_server_pb.CascadeRunCommandInteraction
import exa.language_server_pb.CascadeSendCommandInputInteraction
import exa.language_server_pb.CascadeUserInteraction
import exa.language_server_pb.ContextScopeItem
import exa.language_server_pb.DeployTarget
import exa.language_server_pb.ElicitationInteraction
import exa.language_server_pb.FilePermissionInteraction
import exa.language_server_pb.HandleCascadeUserInteractionRequest
import exa.language_server_pb.PermissionInteraction
import exa.language_server_pb.PermissionScope
import exa.language_server_pb.SlashCommandDefinition
import exa.language_server_pb.SlashCommandScopeItem
import exa.language_server_pb.SlashCommandType
import exa.language_server_pb.TextOrScopeItem
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Dedicated RPC service for chat sessions: streaming state frames and handling interactive approvals.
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
     * Handles interactive user approval or denial for cascade permission and tool interaction steps.
     */
    suspend fun handleCascadeUserInteraction(
        cascadeId: String,
        stepIndex: Int,
        trajectoryId: String = "",
        allow: Boolean = true,
        scope: String = "PERMISSION_SCOPE_ONCE",
        userDenyInstruction: String = "",
        interactionType: String = "permission",
        hubUrl: String = AuthPreferences.currentHubUrl,
        absolutePathUri: String = "",
        proposedCommandLine: String = "",
        submittedCommandLine: String = "",
        sandboxOverride: Boolean = false,
        elicitationAction: String = "",
        elicitationContentJson: String = "",
        deployTarget: DeployTarget? = null,
        deploySubdomain: String = "",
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
            "openbrowserurl", "open_browser_url" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                open_browser_url = CascadeOpenBrowserUrlInteraction(confirm = allow)
            )
            "executebrowserjavascript", "execute_browser_javascript" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                execute_browser_javascript = CascadeExecuteBrowserJavaScriptInteraction(confirm = allow)
            )
            "capturebrowserscreenshot", "capture_browser_screenshot" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                capture_browser_screenshot = CascadeCaptureBrowserScreenshotInteraction(confirm = allow)
            )
            "clickbrowserpixel", "click_browser_pixel" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                click_browser_pixel = CascadeClickBrowserPixelInteraction(confirm = allow)
            )
            "openbrowsersetup", "open_browser_setup" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                open_browser_setup = CascadeOpenBrowserSetupInteraction(confirm = allow)
            )
            "confirmbrowsersetup", "confirm_browser_setup" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                confirm_browser_setup = CascadeConfirmBrowserSetupInteraction(confirm = allow)
            )
            "filepermission", "file_permission" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                file_permission = FilePermissionInteraction(
                    allow = allow,
                    scope = if (allow) permScope else PermissionScope.PERMISSION_SCOPE_ONCE,
                    absolute_path_uri = absolutePathUri
                )
            )
            "elicitation" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                elicitation = ElicitationInteraction(
                    action = elicitationAction.ifBlank { if (allow) "accept" else "decline" },
                    content_json = elicitationContentJson
                )
            )
            "runcommand", "run_command" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                run_command = CascadeRunCommandInteraction(
                    confirm = allow,
                    proposed_command_line = proposedCommandLine,
                    submitted_command_line = submittedCommandLine.ifBlank { proposedCommandLine },
                    sandbox_override = sandboxOverride
                )
            )
            "sendcommandinput", "send_command_input" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                send_command_input = CascadeSendCommandInputInteraction(confirm = allow)
            )
            "deploy" -> CascadeUserInteraction(
                trajectory_id = trajectoryId,
                step_index = stepIndex,
                deploy = CascadeDeployInteraction(
                    cancel = !allow,
                    deploy_target = deployTarget,
                    subdomain = deploySubdomain
                )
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

}
