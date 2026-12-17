package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.claude.ClaudeSettingsPage
import ai.antigem.ui.codex.CodexSettingsPage
import ai.antigem.ui.dsh.DshSettingsPage
import ai.antigem.ui.opencode.OpenCodeSettingsPage
import ai.antigem.ui.settings.SettingsSection
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.mapSaver

/** Save the opening route so SettingsDialog can restore its own current page and back stack. */
internal fun chatSettingsRequestSaver(findConversation: (String) -> Conversation?): Saver<ChatSettingsRequest?, Any> =
    mapSaver(
        save = { request ->
            if (request == null) emptyMap()
            else mapOf(
                "open" to true,
                "section" to request.section?.name,
                "agyAcp" to request.agyUseAcp,
                "runtime" to request.agyConfigRuntimeId,
                "workspace" to request.agyConfigWorkspace,
                "claudePage" to request.claudePage?.name,
                "openCodePage" to request.openCodePage?.name,
                "codexPage" to request.codexPage?.name,
                "dshPage" to request.dshPage?.name,
                "codexThread" to request.codexMcpThreadId,
                "claudeThread" to request.claudeMcpConversation?.id,
                "openCodeThread" to request.openCodeMcpConversation?.id,
                "returnToChat" to request.returnToChat,
            )
        },
        restore = { saved ->
            if (saved["open"] != true) return@mapSaver null
            val claude = (saved["claudeThread"] as? String)?.let { id ->
                findConversation(id)?.takeIf { it.agent == AgentKind.CLAUDE && it.acpProvider == null && !it.paseo }
                    ?: return@mapSaver null
            }
            val openCode = (saved["openCodeThread"] as? String)?.let { id ->
                findConversation(id)?.takeIf { it.agent == AgentKind.OPENCODE && it.acpProvider == null && !it.paseo }
                    ?: return@mapSaver null
            }
            ChatSettingsRequest(
                section = saved.routeEntry<SettingsSection>("section"),
                agyUseAcp = saved["agyAcp"] as? Boolean,
                agyConfigRuntimeId = saved["runtime"] as? String,
                agyConfigWorkspace = saved["workspace"] as? String,
                claudePage = saved.routeEntry<ClaudeSettingsPage>("claudePage"),
                openCodePage = saved.routeEntry<OpenCodeSettingsPage>("openCodePage"),
                codexPage = saved.routeEntry<CodexSettingsPage>("codexPage"),
                dshPage = saved.routeEntry<DshSettingsPage>("dshPage"),
                codexMcpThreadId = saved["codexThread"] as? String,
                claudeMcpConversation = claude,
                openCodeMcpConversation = openCode,
                returnToChat = saved["returnToChat"] == true,
            )
        },
    )

private inline fun <reified T : Enum<T>> Map<String, Any?>.routeEntry(key: String): T? =
    enumValues<T>().firstOrNull { it.name == this[key] }
