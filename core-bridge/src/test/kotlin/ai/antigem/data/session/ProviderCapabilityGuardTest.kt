package ai.antigem.data.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ProviderCapabilityGuardTest {

    @Test
    fun unobservedCapabilitiesFailOpenForAllOperationsAndNativeActions() {
        for (op in ProviderCapabilityGuard.LifecycleOperation.entries) {
            assertNull(ProviderCapabilityGuard.unsupportedReason(ProviderId.ACP, null, op))
        }
        assertNull(ProviderCapabilityGuard.unsupportedNativeActionReason(ProviderId.ACP, null, "session_options"))
    }

    @Test
    fun acpCapabilitiesAllowForkAndSessionOptionsButBlockCompactAndRevert() {
        val acpCaps = ProviderCapabilities(
            provider = ProviderId.ACP,
            protocol = "acp",
            permissionModel = "acp_permission_options",
            supportsDelete = true,
            supportsRename = true,
            supportsArchive = true,
            supportsFork = true,
            supportsCompact = false,
            supportsRevert = false,
            supportsSteer = false,
            supportsQueue = false,
            supportsSlashCommands = true,
            supportsMcp = true,
            nativeActions = listOf("session_options", "authenticate"),
        )
        assertNull(
            ProviderCapabilityGuard.unsupportedReason(
                ProviderId.ACP,
                acpCaps,
                ProviderCapabilityGuard.LifecycleOperation.FORK,
            ),
        )
        assertEquals(
            "acp does not support compact",
            ProviderCapabilityGuard.unsupportedReason(
                ProviderId.ACP,
                acpCaps,
                ProviderCapabilityGuard.LifecycleOperation.COMPACT,
            ),
        )
        assertEquals(
            "acp does not support revert",
            ProviderCapabilityGuard.unsupportedReason(
                ProviderId.ACP,
                acpCaps,
                ProviderCapabilityGuard.LifecycleOperation.REVERT,
            ),
        )
        assertNull(ProviderCapabilityGuard.unsupportedNativeActionReason(ProviderId.ACP, acpCaps, "session_options"))
        assertNull(ProviderCapabilityGuard.unsupportedNativeActionReason(ProviderId.ACP, acpCaps, "turn/steer"))
    }

    @Test
    fun codexCapabilitiesAllowSteerAndDeclaredNativeActions() {
        val codexCaps = ProviderCapabilities(
            provider = ProviderId.CODEX,
            protocol = "app-server",
            permissionModel = "codex_sandbox_and_policy",
            supportsDelete = true,
            supportsRename = true,
            supportsArchive = true,
            supportsFork = true,
            supportsCompact = true,
            supportsRevert = true,
            supportsSteer = true,
            supportsQueue = true,
            supportsSlashCommands = true,
            supportsMcp = true,
            nativeActions = listOf("turn/steer", "review/start"),
            nativeActionsComplete = true,
        )
        assertNull(
            ProviderCapabilityGuard.unsupportedReason(
                ProviderId.CODEX,
                codexCaps,
                ProviderCapabilityGuard.LifecycleOperation.STEER,
            ),
        )
        assertNull(ProviderCapabilityGuard.unsupportedNativeActionReason(ProviderId.CODEX, codexCaps, "turn/steer"))
        assertNotNull(ProviderCapabilityGuard.unsupportedNativeActionReason(ProviderId.CODEX, codexCaps, "nonexistent"))
    }

    @Test
    fun partialAndWrongProviderCatalogsDoNotRejectNativeActions() {
        val partial = ProviderCapabilities(
            provider = ProviderId.DSH,
            protocol = "session-stdio",
            permissionModel = "dsh_permission_presets",
            nativeActions = listOf("list_models"),
        )
        assertNull(ProviderCapabilityGuard.unsupportedNativeActionReason(ProviderId.DSH, partial, "plugin_install"))
        assertNull(ProviderCapabilityGuard.unsupportedNativeActionReason(
            ProviderId.OPENCODE, partial.copy(nativeActionsComplete = true), "share",
        ))
        assertNotNull(ProviderCapabilityGuard.unsupportedNativeActionReason(ProviderId.DSH, partial, "   "))
    }
}
