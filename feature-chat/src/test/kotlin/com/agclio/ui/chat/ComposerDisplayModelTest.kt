package com.agclio.ui.chat

import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ModelFamily
import org.junit.Assert.*
import org.junit.Test

class ComposerDisplayModelTest {
    private val agents = listOf(AgentKind.CODEX, AgentKind.CLAUDE, AgentKind.OPENCODE, AgentKind.DSH, AgentKind.AGY, null)
    private fun model(id: String, default: Boolean = false) = AiModel(id, "Name of $id", isDefault = default)

    @Test fun allProvidersWithoutCacheExposeDefaultWithoutInventingAModel() {
        for (agent in agents) {
            val display = resolveComposerDisplayModel(agent, "", null, emptyList(), "默认模型")
            assertEquals("", display.id)
            assertEquals("默认模型", display.displayName)
            assertEquals(ModelFamily.OTHER, display.family)
        }
    }

    @Test fun onlyOneExplicitNativeDefaultMayStandInForAnUnselectedDraft() {
        for (agent in agents) {
            val unknownDirectory = listOf(model("a"), model("b"))
            assertEquals("", resolveComposerDisplayModel(agent, "", null, unknownDirectory, "Default model").id)
            assertEquals("", resolveComposerDisplayModel(agent, "", null, unknownDirectory.map { it.copy(isDefault = true) }, "Default model").id)
            val nativeDefault = listOf(model("a"), model("b", true))
            assertEquals("b", resolveComposerDisplayModel(agent, "", null, nativeDefault, "Default model").id)
            assertEquals("a", resolveComposerDisplayModel(agent, "a", null, nativeDefault, "Default model").id)
        }
    }

    @Test fun confirmedHistoricalIdentitySurvivesMissingOrUnrelatedDirectory() {
        for (agent in agents) {
            val unknownDirectory = listOf(model("unrelated", true))
            val noDirectory = resolveComposerDisplayModel(agent, "", "known-model", emptyList(), "Default model")
            val withDirectory = resolveComposerDisplayModel(agent, "", "known-model", unknownDirectory, "Default model")
            assertEquals("known-model", noDirectory.id)
            assertEquals("known-model", noDirectory.displayName)
            assertEquals(noDirectory, withDirectory)
            val named = resolveComposerDisplayModel(agent, "", "known-model", emptyList(), "Default model",
                mapOf("known-model" to "Historical name", "unrelated" to "Other name"))
            assertEquals("Historical name", named.displayName)
        }
    }

    @Test fun dshAndHubAliasesRequireUniqueAdvertisedIdentity() {
        val dsh = listOf(model("p:m"), model("other:m"))
        assertEquals("m", resolveComposerDisplayModel(AgentKind.DSH, "m", null, dsh, "Default").id)
        assertEquals("p:m", resolveComposerDisplayModel(AgentKind.DSH, "m", null, dsh.take(1), "Default").id)
        val agy = listOf(model("tier-a").copy(key = "MODEL_A"), model("tier-b").copy(key = "MODEL_A"))
        assertEquals("MODEL_A", resolveComposerDisplayModel(AgentKind.AGY, "MODEL_A", null, agy, "Default").id)
        assertEquals("tier-a", resolveComposerDisplayModel(AgentKind.AGY, "MODEL_A", null, agy.take(1), "Default").id)
    }

    @Test fun agyPlaceholderIdsResolveWhenDirectoryOrKnownNameProvidesReadableLabel() {
        val neon = AiModel("MODEL_PLACEHOLDER_M37", "Gemini Neon (XHigh)", key = "gemini-4-neon-xhigh")
        val fromDir = resolveComposerDisplayModel(AgentKind.AGY, "MODEL_PLACEHOLDER_M37", null, listOf(neon), "默认模型")
        assertEquals("MODEL_PLACEHOLDER_M37", fromDir.id)
        assertEquals("Gemini Neon (XHigh)", fromDir.displayName)

        val fromKnown = resolveComposerDisplayModel(
            AgentKind.AGY, "", "MODEL_PLACEHOLDER_M37", emptyList(), "默认模型",
            mapOf("MODEL_PLACEHOLDER_M37" to "Gemini Neon"),
        )
        assertEquals("MODEL_PLACEHOLDER_M37", fromKnown.id)
        assertEquals("Gemini Neon", fromKnown.displayName)

        val unlabeled = resolveComposerDisplayModel(AgentKind.AGY, "MODEL_PLACEHOLDER_M37", null, emptyList(), "默认模型")
        assertEquals("", unlabeled.id)
        assertEquals("默认模型", unlabeled.displayName)
    }
}
