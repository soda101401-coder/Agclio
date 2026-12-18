package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentControlBinding
import ai.antigem.data.agent.AgentControlRequest
import ai.antigem.data.agent.AgentControlMutation
import ai.antigem.data.agent.AgentControlTransition
import ai.antigem.data.agent.AgentControlWriteState
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerPresentationResolverTest {
    @Test
    fun preservesExactBackendSelectedIdAndPendingConfirmation() {
        val selectedCalls = mutableListOf<Pair<String, String>>()
        val permission = AgentControl(
            id = "permission",
            label = "权限",
            selectedId = "manual",
            choices = listOf(
                AgentControlChoice("manual", "手动"),
                AgentControlChoice("auto", "完全"),
            ),
            category = "permission",
            confirmedWrite = true,
            placement = AgentControlPlacement.QUICK,
        )
        val target = AgentControlBinding("owner", permission.scope, "chat", "native", "/work", "model")
        val pending = AgentControlMutation.begin(AgentControlRequest(target, permission.id, "auto", permission.semantic))
        val groups = projectComposerControlGroups(
            controls = listOf(permission),
            localize = { it },
            pendingOf = { pending },
            onSelect = { control, choiceId -> selectedCalls += control.id to choiceId },
        )

        assertEquals(1, groups.size)
        val group = groups.single()
        assertFalse(group.advanced)
        assertEquals(AgentControlCategory.PERMISSION, group.category)
        // Confirmed backend state remains "manual" while "auto" is only requested/confirming.
        val manual = group.options.first { it.id == "manual" }
        val auto = group.options.first { it.id == "auto" }
        assertTrue(manual.selected)
        assertFalse(manual.requested)
        assertFalse(auto.selected)
        assertTrue(auto.requested)
        assertTrue(auto.confirming)
        assertTrue(auto.confirmedWrite)

        auto.onSelect()
        assertEquals(listOf("permission" to "auto"), selectedCalls)
    }

    @Test
    fun unknownSpeedDoesNotSelectStandardOrInventAnInheritChoice() {
        val speed = AgentControl(
            id = "speed", label = "Next turn speed", selectedId = null,
            choices = listOf(AgentControlChoice("default", "Standard"), AgentControlChoice("priority", "Fast")),
            category = "speed",
        )
        val calls = mutableListOf<String>()
        val group = projectComposerControlGroups(
            controls = listOf(speed), localize = { it },
            onSelect = { _, id -> calls += id },
        ).single()
        assertEquals(listOf("default", "priority"), group.options.map { it.id })
        assertTrue(group.options.none { it.selected })
        group.options.last().onSelect()
        assertEquals(listOf("priority"), calls)
    }

    @Test
    fun explicitQuickPlacementKeepsModelVariantsVisible() {
        val variant = AgentControl("reasoning", "Model variant", "low",
            listOf(AgentControlChoice("low", "Low"), AgentControlChoice("high", "High")),
            category = "model_config", placement = AgentControlPlacement.QUICK)
        val group = projectComposerControlGroups(listOf(variant), { it }, onSelect = { _, _ -> }).single()
        assertFalse(group.advanced)
        assertEquals("low", group.options.single { it.selected }.id)
    }

    @Test
    fun partitionsCoreAndAdvancedConsistentlyAndDropsSettingsPlacement() {
        val controls = listOf(
            AgentControl("reasoning", "推理", "medium", listOf(AgentControlChoice("medium", "中"), AgentControlChoice("high", "高")), category = "reasoning"),
            AgentControl("review", "成果审阅", "auto", listOf(AgentControlChoice("auto", "自动")), category = "review", placement = AgentControlPlacement.MORE),
            AgentControl("hidden", "仅设置", "a", listOf(AgentControlChoice("a", "A")), category = "other", placement = AgentControlPlacement.SETTINGS),
            AgentControl("empty", "空选项", null, emptyList(), category = "mode"),
        )
        val groups = projectComposerControlGroups(
            controls = controls,
            localize = { it },
            onSelect = { _, _ -> },
        )

        assertEquals(listOf("reasoning", "review"), groups.map { it.id })
        assertFalse(groups[0].advanced)
        assertTrue(groups[1].advanced)
        assertEquals("medium", groups[0].options.single { it.selected }.id)
    }

    @Test fun stagedAndRejectedChoicesDoNotReplaceTheObservedValue() {
        val control = AgentControl("speed", "Speed", "standard",
            listOf(AgentControlChoice("standard", "Standard"), AgentControlChoice("fast", "Fast")), category = "speed")
        val staged = control.copy(transition = AgentControlTransition("fast", AgentControlWriteState.PreparedForNextTurn))
        val group = projectComposerControlGroups(listOf(staged), { it }, onSelect = { _, _ -> }).single()
        assertEquals("standard", group.options.single { it.selected }.id)
        assertEquals("fast", group.options.single { it.requested && it.prepared }.id)
        assertFalse(group.options.single { it.selected }.prepared)
        assertFalse(group.options.any { it.confirming })
        val binding = AgentControlBinding("owner", control.scope, "a", "native", "/work/a", "model")
        val request = AgentControlRequest(binding, control.id, "fast", control.semantic)
        val rejected = AgentControlMutation.begin(request).complete(request, AgentControlWriteState.Rejected())
        val rejectedGroup = projectComposerControlGroups(listOf(control), { it }, pendingOf = { rejected },
            onSelect = { _, _ -> }).single()
        assertEquals("standard", rejectedGroup.options.single { it.selected }.id)
        assertTrue(rejectedGroup.transition?.state is AgentControlWriteState.Rejected)
    }

    @Test fun anUnregisteredNativeOptionUsesTheSameViewerWriterAndReadback() {
        val future = AgentControl("vendor/future-option", "Platform project mode", "base",
            listOf(AgentControlChoice("base", "Base"), AgentControlChoice("native-extended", "Extended")), category = "new-native-category")
        val server = object : AgentChatControlBackend {
            var latest = future
            override fun controls(conversationId: String) = AgentChatControls(conversationId, AgentConnection.READY,
                modelId = "m", options = listOf(latest))
            override fun connect(conversationId: String) = Unit
            override fun sendPrompt(conversationId: String, content: String, attachments: List<ChatAttachment>) = false
            override fun selectModel(conversationId: String, modelId: String) = Unit
            override fun selectOption(conversationId: String, optionId: String, choiceId: String) {
                assertEquals("vendor/future-option", optionId)
                latest = latest.copy(selectedId = choiceId)
            }
            override fun answerApproval(conversationId: String, requestId: String, choiceId: String?) = Unit
        }
        val binding = AgentControlBinding(server, future.scope, "a", "native", "/work/a", "m")
        val first = projectComposerControlGroups(server.controls("a").options, { it }) { option, choice ->
            server.selectOption(AgentControlRequest(binding, option.id, choice, option.semantic))
        }.single()
        assertEquals(AgentControlCategory.OTHER, first.category)
        assertTrue(first.advanced)
        assertEquals("base", first.options.single { it.selected }.id)
        first.options.single { it.id == "native-extended" }.onSelect()
        val after = projectComposerControlGroups(server.controls("a").options, { it }, onSelect = { _, _ -> }).single()
        assertEquals("native-extended", after.options.single { it.selected }.id)
    }

    @Test fun onlyAnObservedValueOutsideTheOfferedChoicesIsUnmatched() {
        val raw = AgentControl("permission", "Permission", null,
            listOf(AgentControlChoice("inherit", "Default"), AgentControlChoice("auto", "Auto")), category = "permission")
        val controls = listOf(raw, raw.copy(selectedId = "native-custom"), raw.copy(selectedId = "auto"),
            raw.copy(transition = AgentControlTransition("inherit", AgentControlWriteState.PreparedForNextTurn)))
        val groups = projectComposerControlGroups(controls, { it }, onSelect = { _, _ -> })
        assertEquals(listOf(false, true, false, false), groups.map { it.unmatchedSelection })
        assertTrue(groups[0].options.none { it.selected || it.prepared })
        assertTrue(groups[1].options.none { it.selected })
        assertEquals("auto", groups[2].options.single { it.selected }.id)
        assertEquals("inherit", groups[3].options.single { it.prepared && !it.selected }.id)
    }
}
