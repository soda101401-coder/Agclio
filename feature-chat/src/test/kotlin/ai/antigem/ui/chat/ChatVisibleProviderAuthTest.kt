package ai.antigem.ui.chat

import ai.antigem.data.session.AuthPhase
import ai.antigem.data.session.ProviderAuthStatus
import ai.antigem.data.session.ProviderId
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatVisibleProviderAuthTest {
    private val signedIn = ProviderAuthStatus(ProviderId.AGY, "profile-a", AuthPhase.SIGNED_IN)

    @Test fun onlyCurrentLocalProfileLevelCatalogIsEligible() {
        assertEquals(signedIn, localChatAuthStatus(signedIn, "profile-a", true))
        assertNull(localChatAuthStatus(signedIn, "profile-b", true))
        assertNull(localChatAuthStatus(signedIn, null, true))
        assertNull(localChatAuthStatus(signedIn, "profile-a", false))
        assertNull(localChatAuthStatus(signedIn.copy(runtimeId = "another-runtime"), "profile-a", true))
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
}
