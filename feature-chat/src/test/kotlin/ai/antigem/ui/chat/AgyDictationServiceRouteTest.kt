package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import org.junit.Assert.*
import org.junit.Test

class AgyDictationServiceRouteTest {
    @Test fun foreignNativeThreadNeverBecomesAnAgyCascade() {
        for (kind in AgentKind.entries.filter { it != AgentKind.AGY }) {
            val chat = Conversation(id = "foreign-thread", agent = kind)
            assertNull(nativeAgyDictationCascade(chat, chat.id))
            val route = agyDictationServiceRoute(null, false, true, "agy-service-runtime", "foreign-thread-runtime")
            assertEquals("agy-service-runtime", route.runtimeId)
            assertNull(route.cascadeId)
        }
        val agy = Conversation(id = "cascade", agent = AgentKind.AGY)
        assertNull(nativeAgyDictationCascade(agy, "newer-chat"))
        assertNull(nativeAgyDictationCascade(agy.copy(acpProvider = "acp"), agy.id))
        assertNull(nativeAgyDictationCascade(agy.copy(cloudProjectId = "cloud"), agy.id))
        assertEquals("cascade", nativeAgyDictationCascade(agy, agy.id))
    }

    @Test fun actualNativeContextStaysOnItsConfirmedOwnerWhileServiceAndDraftDoNotNeedOne() {
        assertEquals(AgyDictationServiceRoute("original-runtime", "cascade"),
            agyDictationServiceRoute("cascade", false, true, "new-default", "original-runtime"))
        assertEquals(AgyDictationServiceRoute("new-default", null),
            agyDictationServiceRoute("agy-new-draft", true, true, "new-default", null))
        assertEquals(AgyDictationServiceRoute("new-default", null),
            agyDictationServiceRoute("unconfirmed-cascade", false, true, "new-default", null))
        assertEquals(AgyDictationServiceRoute(null, null),
            agyDictationServiceRoute(null, false, false, "new-default", null))
    }
}
