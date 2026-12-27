package ai.antigem.data.remote.services

import ai.antigem.data.preferences.AuthPreferences
import exa.language_server_pb.ContextScopeItem
import exa.language_server_pb.SlashCommandDefinition
import exa.language_server_pb.SlashCommandScopeItem
import exa.language_server_pb.SlashCommandType
import exa.language_server_pb.TextOrScopeItem
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.json.JSONObject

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
        deployTarget: String? = null,
        deploySubdomain: String = "",
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val permScope = when (scope.uppercase()) {
            "PERMISSION_SCOPE_CONVERSATION", "CONVERSATION" -> "PERMISSION_SCOPE_CONVERSATION"
            "PERMISSION_SCOPE_WORKSPACE" -> "PERMISSION_SCOPE_WORKSPACE"
            "WORKSPACE", "PERMISSION_SCOPE_PROJECT", "PROJECT" -> "PERMISSION_SCOPE_PROJECT"
            "PERMISSION_SCOPE_GLOBAL", "GLOBAL", "PERMISSION_SCOPE_PERMANENT" -> "PERMISSION_SCOPE_GLOBAL"
            else -> "PERMISSION_SCOPE_ONCE"
        }

        val interaction = JSONObject()
            .put("trajectoryId", trajectoryId)
            .put("stepIndex", stepIndex)

        when (interactionType.lowercase()) {
            "mcp" -> interaction.put("mcp", JSONObject().put("confirm", allow))
            "approvalinteraction", "approval_interaction" ->
                interaction.put("approvalInteraction", JSONObject().put("confirm", allow))
            "readurlcontent", "read_url_content" ->
                interaction.put("readUrlContent", JSONObject().put("confirm", allow))
            "browseraction", "browser_action" ->
                interaction.put("browserAction", JSONObject().put("confirm", allow))
            "openbrowserurl", "open_browser_url" ->
                interaction.put("openBrowserUrl", JSONObject().put("confirm", allow))
            "executebrowserjavascript", "execute_browser_javascript" ->
                interaction.put("executeBrowserJavascript", JSONObject().put("confirm", allow))
            "capturebrowserscreenshot", "capture_browser_screenshot" ->
                interaction.put("captureBrowserScreenshot", JSONObject().put("confirm", allow))
            "clickbrowserpixel", "click_browser_pixel" ->
                interaction.put("clickBrowserPixel", JSONObject().put("confirm", allow))
            "openbrowsersetup", "open_browser_setup" ->
                interaction.put("openBrowserSetup", JSONObject().put("confirm", allow))
            "confirmbrowsersetup", "confirm_browser_setup" ->
                interaction.put("confirmBrowserSetup", JSONObject().put("confirm", allow))
            "filepermission", "file_permission" -> interaction.put(
                "filePermission",
                JSONObject()
                    .put("allow", allow)
                    .put("scope", if (allow) permScope else "PERMISSION_SCOPE_ONCE")
                    .put("absolutePathUri", absolutePathUri),
            )
            "elicitation" -> interaction.put(
                "elicitation",
                JSONObject()
                    .put("action", elicitationAction.ifBlank { if (allow) "accept" else "decline" })
                    .put("contentJson", elicitationContentJson),
            )
            "runcommand", "run_command" -> interaction.put(
                "runCommand",
                JSONObject()
                    .put("confirm", allow)
                    .put("proposedCommandLine", proposedCommandLine)
                    .put("submittedCommandLine", submittedCommandLine.ifBlank { proposedCommandLine })
                    .put("sandboxOverride", sandboxOverride),
            )
            "sendcommandinput", "send_command_input" ->
                interaction.put("sendCommandInput", JSONObject().put("confirm", allow))
            "deploy" -> interaction.put(
                "deploy",
                JSONObject()
                    .put("cancel", !allow)
                    .apply { deployTarget?.takeIf { it.isNotBlank() }?.let { put("deployTarget", it) } }
                    .put("subdomain", deploySubdomain),
            )
            else -> interaction.put(
                "permission",
                JSONObject()
                    .put("allow", allow)
                    .put("scope", if (allow) permScope else "PERMISSION_SCOPE_ONCE")
                    .put(
                        "userDenyInstruction",
                        if (!allow) userDenyInstruction.ifBlank { "User rejected this command." } else "",
                    ),
            )
        }

        val req = JSONObject()
            .put("cascadeId", cascadeId)
            .put("interaction", interaction)

        // A rejected or ambiguous approval must not be replaced with a broader
        // resolve-all operation. Only the explicit targeted native request.
        withAgyHubJsonCascade(hubUrl, cascadeId) { it.unary("HandleCascadeUserInteraction", req); Unit }
    }

}
