package com.agclio.ui.chat

import com.agclio.domain.model.Conversation
import com.agclio.ui.claude.ClaudeSettingsPage
import com.agclio.ui.codex.CodexSettingsPage
import com.agclio.ui.dsh.DshSettingsPage
import com.agclio.ui.opencode.OpenCodeSettingsPage
import com.agclio.ui.settings.SettingsSection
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
                "returnToChat" to request.returnToChat,
            )
        },
        restore = { saved ->
            if (saved["open"] != true) return@mapSaver null
            ChatSettingsRequest(
                section = saved.routeEntry<SettingsSection>("section"),
                agyUseAcp = saved["agyAcp"] as? Boolean,
                agyConfigRuntimeId = saved["runtime"] as? String,
                agyConfigWorkspace = saved["workspace"] as? String,
                claudePage = saved.routeEntry<ClaudeSettingsPage>("claudePage"),
                openCodePage = saved.routeEntry<OpenCodeSettingsPage>("openCodePage"),
                codexPage = saved.routeEntry<CodexSettingsPage>("codexPage"),
                dshPage = saved.routeEntry<DshSettingsPage>("dshPage"),
                returnToChat = saved["returnToChat"] == true,
            )
        },
    )

private inline fun <reified T : Enum<T>> Map<String, Any?>.routeEntry(key: String): T? =
    enumValues<T>().firstOrNull { it.name == this[key] }
