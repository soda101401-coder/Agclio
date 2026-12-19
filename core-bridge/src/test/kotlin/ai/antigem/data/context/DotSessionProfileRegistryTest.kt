package ai.antigem.data.context

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DotSessionProfileRegistryTest {
    @Test
    fun blankDshDraftCannotTransferItsProfileToAnotherDraft() {
        val dot = Conversation(id = "", agent = AgentKind.DSH)
        val workspace = Conversation(id = "", agent = AgentKind.DSH)
        val profile = DotSessionProfile(systemPrompt = "Dot")
        val native = dot.copy(id = dot.sessionId)

        try {
            DotSessionProfileRegistry.set(dot, profile)
            assertEquals(profile, DotSessionProfileRegistry.resolve(dot.copy(title = "Renamed")))
            assertNull(DotSessionProfileRegistry.resolve(workspace))
            assertNull(DotSessionProfileRegistry.resolve(native))

            DotSessionProfileRegistry.bind(dot, native.id, profile)
            assertNull(DotSessionProfileRegistry.resolve(dot))
            assertNull(DotSessionProfileRegistry.resolve(workspace))
            assertEquals(profile, DotSessionProfileRegistry.resolve(native))
        } finally {
            DotSessionProfileRegistry.set(dot, null)
            DotSessionProfileRegistry.set(native, null)
        }
    }

    @Test
    fun staleLaunchCannotMoveAReplacedProfile() {
        val draft = Conversation(agent = AgentKind.CODEX)
        val native = Conversation(agent = AgentKind.CODEX)
        val first = DotSessionProfile(systemPrompt = "First")
        val replacement = DotSessionProfile(systemPrompt = "Replacement")

        try {
            DotSessionProfileRegistry.set(draft, first)
            DotSessionProfileRegistry.set(draft, replacement)
            DotSessionProfileRegistry.bind(draft, native.id, first)

            assertNull(DotSessionProfileRegistry.resolve(native))
            assertEquals(replacement, DotSessionProfileRegistry.resolve(draft))
            assertNull(DotSessionProfileRegistry.resolve(draft.copy(agent = AgentKind.CLAUDE)))
        } finally {
            DotSessionProfileRegistry.set(draft, null)
            DotSessionProfileRegistry.set(native, null)
        }
    }
}
