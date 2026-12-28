package com.agclio.data.remote.services

import com.agclio.data.preferences.AuthPreferences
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
    }

    /**
     * Streams real-time updates for an active conversation via StreamAgentStateUpdates over framed gRPC-Web JSON.
     */
    fun streamAgentStateUpdates(
        cascadeId: String,
        hubUrl: String = AuthPreferences.currentHubUrl
    ): Flow<JSONObject> {
        val req = JSONObject()
            .put("conversationId", cascadeId)
            .put("subscriberId", UUID.randomUUID().toString())
            .put("trajectoryVerbosity", "CLIENTTRAJECTORYVERBOSITY_CLIENT_TRAJECTORY_VERBOSITY_PROD_UI")
        return boundAgyHubJsonStream(hubUrl, "StreamAgentStateUpdates", req, cascadeId = cascadeId)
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
