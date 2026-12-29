package com.agclio.data.agent.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class CodexPluginInstallReceiptTest {
    private val owner = CodexExtensionReceiptOwner("profile-a", "linux:a", "thread-a", "/workspace/a", 5)
    private fun ext(
        action: String = "plugin_install",
        availability: String = "native-installed",
        success: Boolean = true,
        config: Boolean = true,
        inventory: Boolean = true,
        refreshed: Boolean = true,
        registered: Boolean = config,
    ): JsonObject = Json.parseToJsonElement("""{
        "codexOwner":{"runtimeId":"linux:a","generation":5},
        "extensionReceipt":{
            "receiptId":"${"a".repeat(64)}","action":"$action","success":$success,
            "stageConfirmed":true,"marketplaceRegistered":$registered,"projectConfigEnabled":$config,
            "nativeInventoryConfirmed":$inventory,"nativeRefreshConfirmed":$refreshed,
            "projectTrustConfirmed":$config,"availability":"$availability",
            "scope":{"profile":"profile-a","runtimeId":"linux:a","conversationId":"thread-a","cwd":"/workspace/a","generation":5},
            "plugin":{"id":"test@local","name":"test","marketplacePath":"/workspace/a/.agents/plugins/marketplace.json",
                "sourcePath":"plugins/test","sourceVersion":"${"b".repeat(64)}","version":"1.0.0","installed":$inventory,"enabled":$inventory,"localVersion":"1.0.0"},
            "currentTurnActivation":"not-confirmed"
        }
    }""") as JsonObject

    @Test fun successfulNativeInstallIsDistinctFromPreviewAndWrongOwner() {
        val actual = requireNotNull(decodeCodexPluginInstallReceipt(ext(), owner))
        assertEquals(CodexPluginReceiptAvailability.NATIVE_INSTALLED, actual.availability)
        assertEquals("test@local", actual.pluginId)
        val cursor = CodexExtensionReceiptCursor()
        assertTrue(cursor.needsReadId(actual.receiptId))
        cursor.consumeId(actual.receiptId)
        assertFalse(cursor.needsReadId(actual.receiptId))
        assertNull(decodeCodexPluginInstallReceipt(ext(action = "plugin_preview"), owner))
        assertNull(decodeCodexPluginInstallReceipt(ext(), owner.copy(cwd = "/workspace/b")))
        assertNull(decodeCodexPluginInstallReceipt(ext(), owner.copy(profile = "profile-b")))
        assertNull(decodeCodexPluginInstallReceipt(ext(), owner.copy(generation = 6)))
    }

    @Test fun confirmedStagesAreNotNativeInstallClaims() {
        val staged = requireNotNull(decodeCodexPluginInstallReceipt(ext(availability = "staged", success = false,
            config = false, inventory = false, refreshed = false), owner))
        assertEquals(CodexPluginReceiptAvailability.STAGED, staged.availability)
        assertFalse(staged.marketplaceRegistered)
        val registered = requireNotNull(decodeCodexPluginInstallReceipt(ext(availability = "staged", success = false,
            config = false, inventory = false, refreshed = false, registered = true), owner))
        assertTrue(registered.marketplaceRegistered)
        val configured = requireNotNull(decodeCodexPluginInstallReceipt(ext(availability = "project-enabled-unconfirmed",
            success = false, inventory = false, refreshed = false), owner))
        assertEquals(CodexPluginReceiptAvailability.PROJECT_ENABLED_UNCONFIRMED, configured.availability)
        val source = requireNotNull(decodeCodexPluginInstallReceipt(ext(availability = "native-installed-source-unconfirmed",
            success = false, refreshed = false), owner))
        assertEquals(CodexPluginReceiptAvailability.NATIVE_INSTALLED_SOURCE_UNCONFIRMED, source.availability)
        assertNull(decodeCodexPluginInstallReceipt(ext(success = false), owner))
        assertNull(decodeCodexPluginInstallReceipt(ext(refreshed = false), owner))
    }
}
