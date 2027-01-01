package com.agclio.ui.chat

import com.agclio.data.agent.AgentControlChoice
import com.agclio.data.agent.AgentChatControls
import com.agclio.data.files.ExplorerEntry
import com.agclio.data.history.UnifiedConversationStore
import com.agclio.data.remote.SlashCommandItem
import com.agclio.domain.model.Conversation
import com.agclio.protocol.dsh.DshSessionRefCandidate

/**
 * Provider-agnostic slash-command (`/`) and mention (`@`) unification across all 7 Rust CLIs.
 * Preserves existing overlay UI/animations verbatim while eliminating per-CLI data/workspace gaps.
 */
object UnifiedSlashCommands {
    /** Pass just the owning command identity; preserve the actual composed text. */
    fun nativeName(text: String, commands: List<SlashCommandItem>): String? {
        val token = text.trimStart().takeWhile { !it.isWhitespace() }
        if (token.length < 2 || !token.startsWith('/')) return null
        return commands.firstOrNull { (it.type == "command" || it.type == "skill") &&
            it.command.equals(token, ignoreCase = true) }?.command?.removePrefix("/")
    }

    /** Slash availability is independent of the composer option panel. */
    fun fromFocusedControls(conversationId: String, controls: AgentChatControls?): List<AgentControlChoice> =
        controls?.takeIf { it.conversationId == conversationId }?.commands.orEmpty()


    fun fromRustChoices(choices: List<AgentControlChoice>): List<SlashCommandItem> =
        choices.mapNotNull { choice ->
            val rawId = choice.id.trim().removePrefix("/")
            if (rawId.isEmpty()) return@mapNotNull null
            val command = "/$rawId"
            SlashCommandItem(
                name = choice.label.trim().removePrefix("/").ifEmpty { rawId },
                command = command,
                description = choice.description.trim(),
                type = "command",
                argumentHint = choice.argumentHint.trim(),
            )
        }

    /** GetSlashCommands already resolves ambiguity under the exact AGY owner.
     * An observed empty catalog must not revive stale snapshot commands. */
    fun ownedAgyCommands(
        snapshotCommands: List<AgentControlChoice>,
        confirmedCatalog: List<SlashCommandItem>?,
    ): List<SlashCommandItem> = confirmedCatalog ?: mergeBackendCommands(snapshotCommands, emptyList())

    /**
     * Merges Rust `/api/v2/...` snapshot commands with legacy backend commands, deduplicating
     * case-insensitively by `command` while preserving richer descriptions and argument hints.
     */
    fun mergeBackendCommands(
        rustCommands: List<AgentControlChoice>,
        legacyCommands: List<SlashCommandItem>,
    ): List<SlashCommandItem> {
        val normalizedRust = fromRustChoices(rustCommands)

        val byCommand = LinkedHashMap<String, SlashCommandItem>(legacyCommands.size + normalizedRust.size)
        for (item in legacyCommands) {
            val key = item.command.trim().lowercase()
            if (key.isNotEmpty()) byCommand[key] = item
        }
        for (rustItem in normalizedRust) {
            val key = rustItem.command.trim().lowercase()
            if (key.isEmpty()) continue
            val existing = byCommand[key]
            byCommand[key] = if (existing == null) {
                rustItem
            } else {
                rustItem.copy(
                    description = rustItem.description.ifBlank { existing.description },
                    pluginName = existing.pluginName,
                    path = existing.path,
                )
            }
        }
        return byCommand.values.toList()
    }

    /**
     * Merges custom user slash commands with provider commands, letting native provider
     * commands take precedence on exact command-name collisions.
     */
    fun mergeWithCustomCommands(
        customCommands: List<SlashCommandItem>,
        effectiveCommands: List<SlashCommandItem>,
        preferNativeOnCollision: Boolean,
    ): List<SlashCommandItem> {
        val filteredCustom = if (preferNativeOnCollision) {
            val nativeKeys = effectiveCommands.mapTo(HashSet()) { it.command.trim().lowercase() }
            customCommands.filterNot { it.command.trim().lowercase() in nativeKeys }
        } else {
            customCommands
        }
        return filteredCustom + effectiveCommands
    }

    /**
     * Unified rule for whether tapping a slash command executes immediately instead of inserting text.
     */
    fun canRunOnTap(
        item: SlashCommandItem,
        supportsImmediateCommand: Boolean,
        isClaudeChat: Boolean,
        nothingBefore: Boolean,
        isActivelyRunning: Boolean,
        hasAttachments: Boolean,
    ): Boolean {
        if (isActivelyRunning || hasAttachments || !nothingBefore) return false
        if (item.type == "app" || item.type == "plugin" || item.type == "custom") return false
        if (item.argumentHint.isNotBlank()) return false
        return isClaudeChat || (supportsImmediateCommand && item.type == "command")
    }
}

data class UnifiedMentionResults(
    val dshCandidates: List<DshSessionRefCandidate> = emptyList(),
    val threadSuggestions: List<UnifiedConversationStore.UnifiedThreadSummary> = emptyList(),
    val fileSuggestions: List<ExplorerEntry> = emptyList(),
) {
    val hasAny: Boolean
        get() = dshCandidates.isNotEmpty() || threadSuggestions.isNotEmpty() || fileSuggestions.isNotEmpty()
}

object UnifiedMentionSource {

    /**
     * Resolves the workspace root for `@file` autocomplete across all 7 CLIs:
     * active IDE project path -> conversation working directory -> conversation workspace URI.
     */
    fun resolveWorkspaceRoot(activeProjectPath: String?, conversation: Conversation?): String? {
        activeProjectPath?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        conversation?.workingDirectory?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val uri = conversation?.workspaceUri?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (uri.startsWith("file://", ignoreCase = true)) {
            uri.removePrefix("file://").takeIf { it.isNotBlank() }
        } else {
            uri
        }
    }

    /**
     * Bounds-safe replacement of the active `@query` span with [token] followed by a trailing space.
     */
    fun insertMentionToken(rawText: String, atIndex: Int, token: String): String {
        val prefix = if (atIndex in 0..rawText.length) rawText.substring(0, atIndex) else rawText
        return "$prefix$token "
    }

    /**
     * Removes the active `@query` span after attaching a thread reference chip.
     */
    fun stripMentionTrigger(rawText: String, atIndex: Int): String {
        val before = if (atIndex in 0..rawText.length) rawText.substring(0, atIndex).trimEnd() else rawText.trimEnd()
        return if (before.isEmpty()) "" else "$before "
    }
}
