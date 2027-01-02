package com.agclio.ui.chat

import com.agclio.data.session.AuthPhase
import com.agclio.data.agent.claude.ClaudeStatus
import com.agclio.data.session.ProviderAuthStatus
import androidx.compose.ui.graphics.Color
import com.agclio.data.session.ProviderId
import com.agclio.domain.model.AgentKind
import com.agclio.ui.agents.AgentStatusEntry
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatVisibleProviderAuthTest {
    private val signedIn = ProviderAuthStatus(ProviderId.AGY, "profile-a", AuthPhase.SIGNED_IN)

    @Test fun onlyCurrentLocalProfileAndRuntimeCatalogIsEligible() {
        val exact = signedIn.copy(runtimeId = "runtime-a")
        assertEquals(exact, localChatAuthStatus(exact, "profile-a", true, "runtime-a"))
        assertEquals(exact, localChatAuthStatus(exact, "shared:profile-a", true, "runtime-a"))
        assertNull(localChatAuthStatus(exact, "profile-b", true, "runtime-a"))
        assertNull(localChatAuthStatus(exact, null, true, "runtime-a"))
        assertNull(localChatAuthStatus(exact, "profile-a", false, "runtime-a"))
        assertNull(localChatAuthStatus(exact, "profile-a", true, "another-runtime"))
        assertNull(localChatAuthStatus(signedIn, "profile-a", true, "runtime-a"))
        assertEquals(signedIn, localChatAuthStatus(signedIn, "profile-a", true, null))
    }

    @Test fun onlyExplicitCredentialFailuresPreventRetryBySending() {
        assertEquals(ChatAuthBlock.SIGN_IN, signedIn.copy(phase = AuthPhase.SIGNED_OUT).authBlock())
        assertEquals(ChatAuthBlock.SIGN_IN, signedIn.copy(phase = AuthPhase.EXPIRED).authBlock())
        assertEquals(ChatAuthBlock.SIGNING_IN, signedIn.copy(phase = AuthPhase.SIGNING_IN).authBlock())
        assertEquals(ChatAuthBlock.SIGN_IN, signedIn.copy(
            phase = AuthPhase.ERROR,
            nativeExt = buildJsonObject { put("retryable", JsonPrimitive(false)) },
        ).authBlock())
        assertNull(signedIn.copy(phase = AuthPhase.ERROR).authBlock())
        assertNull(signedIn.copy(phase = AuthPhase.UNKNOWN, email = "old@example.com").authBlock())
        assertNull(signedIn.authBlock())
    }

    @Test fun installedOrCachedIdentityNeverManufacturesAnOnlineClaudeService() {
        assertEquals(ClaudeStatus.BRIDGE_OFFLINE, projectClaudeOwnerState(ClaudeStatus.BRIDGE_OFFLINE,null,false))
        assertEquals(ClaudeStatus.ERROR, projectClaudeOwnerState(ClaudeStatus.ERROR,signedIn,false))
        assertEquals(ClaudeStatus.SIGNED_OUT, projectClaudeOwnerState(ClaudeStatus.READY,signedIn.copy(phase=AuthPhase.EXPIRED),false))
        assertEquals(ClaudeStatus.READY, projectClaudeOwnerState(ClaudeStatus.SIGNED_OUT,signedIn,false))
    }

    @Test fun rustBinaryPreflightIsAuthoritativeOverStaleInstallFlags() {
        val staleNotInstalled = AgentStatusEntry(
            agent = AgentKind.DSH,
            label = "Not installed",
            color = Color.Unspecified,
            needsInstall = true,
        )
        val offline = AgentStatusEntry(
            agent = AgentKind.DSH,
            label = "Offline",
            color = Color.Unspecified,
        )
        val installing = AgentStatusEntry(
            agent = AgentKind.DSH,
            label = "Installing",
            color = Color.Unspecified,
            pending = true,
        )
        val rustFallback = AgentStatusEntry(
            agent = AgentKind.DSH,
            label = "Not installed (Rust)",
            color = Color.Unspecified,
            needsInstall = true,
        )

        // Rust confirms binary is installed -> stale needsInstall is suppressed
        assertNull(staleNotInstalled.applyRustBinaryPreflight(true, rustFallback))
        assertEquals(offline, offline.applyRustBinaryPreflight(true, rustFallback))

        // Rust confirms binary is missing -> surface rustFallback unless actively installing
        assertEquals(rustFallback, offline.applyRustBinaryPreflight(false, rustFallback))
        assertEquals(rustFallback, null.applyRustBinaryPreflight(false, rustFallback))
        assertEquals(installing, installing.applyRustBinaryPreflight(false, rustFallback))

        // Preflight unknown (null) -> keep existing entry untouched
        assertEquals(offline, offline.applyRustBinaryPreflight(null, rustFallback))
    }
}
