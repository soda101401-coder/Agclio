package com.agclio.ui.chat

import com.agclio.data.agent.AgentControlChoice
import com.agclio.data.agent.AgentChatControls
import com.agclio.data.remote.SlashCommandItem
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedSlashAndMentionCoordinatorTest {

    @Test
    fun fromFocusedControls_commandsRemainAvailableWithoutOptions() {
        val native = AgentControlChoice(id = "compact", label = "compact")
        val controls = AgentChatControls(conversationId = "thread", options = emptyList(), commands = listOf(native))
        assertEquals(listOf(native), UnifiedSlashCommands.fromFocusedControls("thread", controls))
        assertTrue(UnifiedSlashCommands.fromFocusedControls("other", controls).isEmpty())
        assertTrue(UnifiedSlashCommands.fromFocusedControls("thread", null).isEmpty())
    }


    @Test
    fun confirmedAgyDirectoryDoesNotReviveRetiredSnapshotCommands() {
        val old = listOf(AgentControlChoice("retired", "Retired"))
        val current = listOf(SlashCommandItem("skill", "/skill", "native detail",
            type = "skill", pluginName = "plugin", argumentHint = "<topic>"))
        assertEquals(listOf("/retired"), UnifiedSlashCommands.ownedAgyCommands(old, null).map { it.command })
        assertTrue(UnifiedSlashCommands.ownedAgyCommands(old, emptyList()).isEmpty())
        assertEquals(current, UnifiedSlashCommands.ownedAgyCommands(old, current))
    }

    @Test
    fun mergeBackendCommands_mergesRustAndLegacyWithoutDuplicates() {
        val legacy = listOf(
            SlashCommandItem(
                name = "compact",
                command = "/compact",
                description = "Compact conversation context",
                type = "command",
            ),
            SlashCommandItem(
                name = "review",
                command = "/review",
                description = "",
                type = "command",
            ),
        )
        val rust = listOf(
            AgentControlChoice(
                id = "review",
                label = "review",
                description = "Review current diff",
                argumentHint = "[branch]",
            ),
            AgentControlChoice(
                id = "/plan",
                label = "plan",
                description = "Switch to plan mode",
            ),
        )

        val merged = UnifiedSlashCommands.mergeBackendCommands(rust, legacy)
        assertEquals(listOf("/compact", "/review", "/plan"), merged.map { it.command })
        val review = merged.first { it.command == "/review" }
        assertEquals("Review current diff", review.description)
        assertEquals("[branch]", review.argumentHint)
    }

    @Test
    fun nativeNameOnlyUsesLeadingAdvertisedCommand() {
        val items = listOf(SlashCommandItem("review", "/review", "", type = "command"),
            SlashCommandItem("backup", "/backup", "", type = "app"),
            SlashCommandItem("custom", "/custom", "", type = "custom"))
        assertEquals("review", UnifiedSlashCommands.nativeName("  /REVIEW  file.kt\nsecond line  ", items))
        assertNull(UnifiedSlashCommands.nativeName("please /review file.kt", items))
        assertNull(UnifiedSlashCommands.nativeName("/review/file.kt", items))
        assertNull(UnifiedSlashCommands.nativeName("/backup", items))
        assertNull(UnifiedSlashCommands.nativeName("/custom", items))
    }

    @Test
    fun canRunOnTap_respectsArgumentsRunningAttachmentsAndItemType() {
        val noArgCmd = SlashCommandItem(name = "compact", command = "/compact", description = "", type = "command")
        val withArgCmd = SlashCommandItem(name = "model", command = "/model", description = "", type = "command", argumentHint = "<name>")
        val customCmd = SlashCommandItem(name = "fix", command = "/fix", description = "", type = "custom")

        assertTrue(
            UnifiedSlashCommands.canRunOnTap(
                item = noArgCmd,
                supportsImmediateCommand = true,
                isClaudeChat = false,
                nothingBefore = true,
                isActivelyRunning = false,
                hasAttachments = false,
            )
        )
        assertFalse(
            UnifiedSlashCommands.canRunOnTap(
                item = withArgCmd,
                supportsImmediateCommand = true,
                isClaudeChat = true,
                nothingBefore = true,
                isActivelyRunning = false,
                hasAttachments = false,
            )
        )
        assertFalse(
            UnifiedSlashCommands.canRunOnTap(
                item = noArgCmd,
                supportsImmediateCommand = true,
                isClaudeChat = true,
                nothingBefore = true,
                isActivelyRunning = true,
                hasAttachments = false,
            )
        )
        assertFalse(
            UnifiedSlashCommands.canRunOnTap(
                item = customCmd,
                supportsImmediateCommand = true,
                isClaudeChat = true,
                nothingBefore = true,
                isActivelyRunning = false,
                hasAttachments = false,
            )
        )
    }

    @Test
    fun resolveWorkspaceRoot_fallsBackFromIdeProjectToConversationPaths() {
        val conv = Conversation(
            id = "c1",
            title = "Test",
            agent = AgentKind.CODEX,
            workingDirectory = "/repo/workdir",
            workspaceUri = "file:///repo/uri",
        )
        assertEquals("/ide/active", UnifiedMentionSource.resolveWorkspaceRoot("/ide/active", conv))
        assertEquals("/repo/workdir", UnifiedMentionSource.resolveWorkspaceRoot(null, conv))
        assertEquals(
            "/repo/uri",
            UnifiedMentionSource.resolveWorkspaceRoot(" ", conv.copy(workingDirectory = "")),
        )
        assertNull(UnifiedMentionSource.resolveWorkspaceRoot(null, conv.copy(workingDirectory = "", workspaceUri = "")))
    }

    @Test
    fun mentionTokenHelpers_replaceAndStripSafely() {
        assertEquals("check @src/App.kt ", UnifiedMentionSource.insertMentionToken("check @app", 6, "@src/App.kt"))
        assertEquals("hello ", UnifiedMentionSource.stripMentionTrigger("hello @thread", 6))
        assertEquals("", UnifiedMentionSource.stripMentionTrigger("@thread", 0))
    }
}
