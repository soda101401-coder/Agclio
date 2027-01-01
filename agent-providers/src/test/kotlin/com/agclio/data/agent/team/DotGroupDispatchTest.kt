package com.agclio.data.agent.team

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DotGroupDispatchTest {
    @Test
    fun nativeReasoningChoiceIsNotRestrictedToProviderOrThreeBuiltInTiers() {
        for (effort in listOf("low", "medium", "high", "xhigh", "max", "ultracode", "native-depth", "default")) {
            assertEquals(effort, nativeTeamReasoningEffort(effort))
        }
        assertNull(nativeTeamReasoningEffort(""))
        assertNull(nativeTeamReasoningEffort(null))
    }

    @Test
    fun selectedAcpIdentityDoesNotCollapseIntoNativeProvider() {
        assertNull(dotAcpProviderId("", "agy"))
        assertEquals("agy", dotAcpProviderId("acp", "agy"))
        assertEquals("custom-provider", dotAcpProviderId("custom-provider", "agy"))
    }

    @Test
    fun nativeAgyExplicitModelNeverFallsBackToAnotherModelOrDefault() {
        val director = TeamMemberProfile("agy:first", "Director", com.agclio.domain.model.AgentKind.AGY, "MODEL_PLACEHOLDER_M401")
        val reviewer = director.copy(id = "agy:second", modelId = "MODEL_PLACEHOLDER_M556")
        val default = director.copy(id = "agy", modelId = "")
        assertEquals(reviewer, resolveExplicitNativeAgyGroupProfile(listOf(default, director, reviewer), reviewer.modelId))
        assertNull(resolveExplicitNativeAgyGroupProfile(listOf(default, director), reviewer.modelId))
        assertNull(resolveExplicitNativeAgyGroupProfile(listOf(reviewer.copy(available = false)), reviewer.modelId))
    }

    @Test
    fun serialSecondTurnUsesNativePromptWhenQueueUnsupported() = runBlocking {
        val child = RecordingChild(supportsQueue = false)
        val observed = mutableListOf<String>()
        val outcome = child.runSerializedDotTurn("follow-up", emptyList(), TeamProviderCapabilities(supportsQueue = true)) { observed += it }
        assertEquals(listOf("answer"), observed)
        assertEquals(NativeTeamOutcome(TeamSessionStatus.COMPLETED, "answer"), outcome)
        assertEquals(listOf("prompt:follow-up"), child.sent)
    }

    @Test
    fun queueCapableChildUsesQueueOnce() = runBlocking {
        val child = RecordingChild(supportsQueue = true)
        val observed = mutableListOf<String>()
        val outcome = child.runSerializedDotTurn("follow-up", emptyList(), TeamProviderCapabilities(supportsQueue = false)) { observed += it }
        assertEquals(listOf("answer"), observed)
        assertEquals(NativeTeamOutcome(TeamSessionStatus.COMPLETED, "answer"), outcome)
        assertEquals(listOf("queue:follow-up"), child.sent)
    }

    private class RecordingChild(supportsQueue: Boolean) : NativeTeamChild {
        override val id = "child"
        override val nativeCapabilities = TeamProviderCapabilities(supportsQueue = supportsQueue)
        val sent = mutableListOf<String>()
        override suspend fun run(prompt: String, update: suspend (TeamSessionStatus) -> Unit, onText: suspend (String) -> Unit): NativeTeamOutcome {
            sent += "prompt:$prompt"
            onText("answer")
            return NativeTeamOutcome(TeamSessionStatus.COMPLETED, "answer")
        }
        override suspend fun queueAndObserveTurn(text: String, onText: suspend (String) -> Unit): NativeTeamOutcome {
            sent += "queue:$text"
            onText("answer")
            return NativeTeamOutcome(TeamSessionStatus.COMPLETED, "answer")
        }
        override suspend fun message(text: String, mode: TeamDeliveryMode): Boolean = error("Unexpected extra delivery")
        override suspend fun cancel(): Boolean = false
    }
}
