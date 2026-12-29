package com.agclio.data.agent.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class CodexSkillInstallReceiptTest {
    private val receiptId = "a".repeat(64)
    private val sourceSha = "b".repeat(64)
    private val owner = CodexExtensionReceiptOwner("profile-a", "linux:a", "thread-a", "/workspace/a", 5)
    private fun ext(action: String = "install", availability: String = "native-discovered", confirmed: Boolean = true): JsonObject =
        Json.parseToJsonElement("""{
           "codexOwner":{"runtimeId":"linux:a","generation":5},
           "extensionReceipt":{
              "receiptId":"$receiptId","action":"$action","success":true,
              "installed":["test-skill"],"authoredSource":{"kind":"authored-text","version":"$sourceSha"},
              "scope":{"profile":"profile-a","runtimeId":"linux:a","conversationId":"thread-a","cwd":"/workspace/a","generation":5},
              "nativeInventoryConfirmed":$confirmed,"availability":"$availability","currentTurnRead":true
           }
        }""") as JsonObject

    @Test fun onlyNativeSkillsChangedInvalidatesWithoutAThread() {
        fun frame(text: String) = Json.parseToJsonElement(text) as JsonObject
        assertTrue(isCodexSkillInventoryInvalidation(frame(
            """{"type":"bridge_line","data":{"method":"skills/changed","params":{}}}""")))
        assertFalse(isCodexSkillInventoryInvalidation(frame(
            """{"type":"bridge_line","data":{"method":"account/rateLimits/updated","params":{}}}""")))
        assertFalse(isCodexSkillInventoryInvalidation(frame(
            """{"type":"bridge_state","data":{"method":"skills/changed"}}""")))
    }

    @Test fun exactNewReceiptRefreshesOnlyOnce() {
        val receipt = requireNotNull(decodeCodexSkillInstallReceipt(ext(), owner))
        val seen = CodexExtensionReceiptCursor()
        assertTrue(seen.needsRead(receipt))
        assertTrue(seen.consume(receipt))
        assertFalse(seen.needsRead(receipt))
        assertFalse(seen.consume(receipt))
        assertEquals(receiptId, receipt.receiptId)
    }

    @Test fun existingReceiptDoesNotDuplicateEntryRead() {
        val receipt = requireNotNull(decodeCodexSkillInstallReceipt(ext(), owner))
        assertFalse(CodexExtensionReceiptCursor(receiptId).consume(receipt))
        val inFlightEntry = CodexExtensionReceiptCursor()
        assertTrue(inFlightEntry.consumeId(receiptId))
        assertFalse(inFlightEntry.needsRead(receipt))
    }

    @Test fun differentWorkspaceProfileConversationRuntimeOrGenerationIsRejected() {
        for (other in listOf(owner.copy(cwd = "/workspace/b"), owner.copy(profile = "profile-b"),
            owner.copy(conversationId = "thread-b"), owner.copy(runtimeId = "linux:b"), owner.copy(generation = 6))) {
            assertNull(decodeCodexSkillInstallReceipt(ext(), other))
        }
    }

    @Test fun previewIsNotInstallAndNextSessionIsNotNativeAvailability() {
        assertNull(decodeCodexSkillInstallReceipt(ext(action = "plugin_preview"), owner))
        assertNull(decodeCodexSkillInstallReceipt(ext(availability = "native-discovered", confirmed = false), owner))
        val pending = requireNotNull(decodeCodexSkillInstallReceipt(ext(availability = "next-session", confirmed = false), owner))
        assertTrue(pending.needsDiscovery)
        assertEquals(listOf("/workspace/a/.agents/skills/test-skill/SKILL.md"), pending.skillPaths())
    }
}
