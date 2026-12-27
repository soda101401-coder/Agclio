package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.session.ProviderId
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.dsh.DshSettingsPage
import ai.antigem.ui.opencode.OpenCodeSettingsPage
import ai.antigem.ui.settings.SettingsSection
import org.junit.Assert.assertNull
import ai.antigem.data.agent.AgentControlCategory
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlPlacement
import ai.antigem.data.agent.AgentControlType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedComposerControlsProjectionTest {

    @Test fun modelSettingsFollowTheOwnerAndKeepDirectDestinations() {
        fun target(agent: AgentKind) = modelPickerSettings(ChatAgentMode(null, agent))
        assertEquals(SettingsSection.CODEX, target(AgentKind.CODEX).section)
        assertEquals(SettingsSection.CLAUDE, target(AgentKind.CLAUDE).section)
        assertEquals(SettingsSection.ANTIGRAVITY, target(AgentKind.AGY).section)
        assertEquals(DshSettingsPage.ACCOUNT, target(AgentKind.DSH).dshPage)
        assertEquals(OpenCodeSettingsPage.PROVIDERS, target(AgentKind.OPENCODE).openCodePage)
        val acp = Conversation(id = "c", sessionId = "s", acpProvider = "provider")
        assertEquals(SettingsSection.AGENTS, modelPickerSettings(ChatAgentMode(acp)).section)
    }

    @Test fun wideReasoningAndIndependentThinkingRemainSelectable() {
        val ids = listOf("minimal", "low", "medium", "high", "xhigh", "max", "ultra")
        val effort = control("effort", AgentControlCategory.REASONING).copy(
            choices = ids.map { AgentControlChoice(it, it) }, selectedId = "high")
        val toggle = control("thinking", AgentControlCategory.REASONING, type = AgentControlType.TOGGLE)
            .copy(choices = listOf(AgentControlChoice("false", "Off"), AgentControlChoice("true", "On")), selectedId = "true")
        val raw = listOf(toggle, effort)
        val writes = mutableListOf<Pair<String, String>>()
        val quick = projectQuickComposerControlGroups(projectComposerControlGroups(raw, { it }) { item, id ->
            writes.add(item.id to id)
        })
        assertEquals("effort", quick.single().id)
        assertEquals("thinking", quick.single().thinkingToggle?.id)
        assertEquals(ids, quick.first().options.map { it.id })
        assertTrue(writes.isEmpty())
        quick.first().options.last().onSelect()
        quick.single().thinkingToggle!!.options.first().onSelect()
        assertEquals(listOf("effort" to "ultra", "thinking" to "false"), writes)
    }

    @Test fun thinkingAloneOccupiesReasoningAndRuntimeActionsStayOut() {
        val controls = listOf(
            control("thinking", AgentControlCategory.REASONING, type = AgentControlType.TOGGLE),
            control("busy-delivery-mode", AgentControlCategory.OTHER),
            control("execution-mode", AgentControlCategory.OTHER),
            control("serviceTier", AgentControlCategory.SPEED),
        )
        val groups = projectComposerControlGroups(controls, { it }) { _, _ -> }
        assertEquals("thinking", projectQuickComposerControlGroups(groups).single().id)
    }

    @Test fun persistentIsAnExplicitPickerActionAndNeverAnOrdinaryLevel() {
        val effort = control("effort", AgentControlCategory.REASONING).copy(
            choices = listOf(AgentControlChoice("low", "Low"), AgentControlChoice("persistent", "Persistent")))
        fun levels(id: String) = projectComposerControlGroups(listOf(effort.copy(selectedId = id)), { it }) { _, _ ->
            error("Rendering must never send a choice")
        }.withoutPersistentEffort()
        assertEquals("low", levels("low").single().options.single().id)
        assertTrue(levels("persistent").isEmpty())
    }

    @Test fun speedVariantsStayBoundToTheSelectedModelFamily() {
        val model = control("model", AgentControlCategory.MODEL).copy(
            selectedId = "a-fast", choices = listOf(AgentControlChoice("a", "A"),
                AgentControlChoice("a-fast", "A Fast", speedBase = "a"),
                AgentControlChoice("b-fast", "B Fast", speedBase = "b")))
        val writes = mutableListOf<Pair<String, String>>()
        val group = projectComposerControlGroups(listOf(model), { it }) { raw, id -> writes.add(raw.id to id) }.single()
        val speed = checkNotNull(modelSpeedGroup(group))
        assertEquals(listOf("a", "a-fast"), speed.options.map { it.id })
        speed.options.first().onSelect()
        assertEquals(listOf("model" to "a"), writes)
    }

    @Test fun permissionProfilesRemainVisibleAlongsideReviewerMetadata() {
        val controls = listOf(control("approvalsReviewer", AgentControlCategory.REVIEW),
            control("permissionProfile", AgentControlCategory.PERMISSION))
        val groups = projectComposerControlGroups(controls, { it }) { _, _ -> }
        assertEquals("permissionProfile", projectQuickComposerControlGroups(groups).single().id)
    }

    @Test fun modelTiersSelectTheOriginalModelControl() {
        val choices = listOf("High", "Low").map { tier ->
            val model = AiModel("id-$tier", "Neon ($tier)", baseName = "Neon", tier = tier)
            AgentControlChoice(model.id, model.displayName, modelVariant = model)
        }
        val model = AgentControl("model", "Model", "id-High", choices, category = "model")
        val writes = mutableListOf<Pair<AgentControl, String>>()
        val group = projectQuickComposerControlGroups(projectComposerControlGroups(listOf(model), { it }) { item, id ->
            writes.add(item to id)
        }).single()
        assertEquals(AgentControlCategory.REASONING, group.category)
        assertEquals(listOf("Low", "High"), group.options.map { it.label })
        assertTrue(group.options.last().selected)
        group.options.first().onSelect()
        assertEquals(listOf(model to "id-Low"), writes)
    }

    private fun control(
        id: String,
        category: AgentControlCategory,
        placement: AgentControlPlacement = AgentControlPlacement.QUICK,
        type: AgentControlType = AgentControlType.SELECT,
    ) = AgentControl(
        id = id,
        label = id,
        selectedId = "a",
        choices = listOf(AgentControlChoice("a", "A"), AgentControlChoice("b", "B")),
        category = category.name.lowercase().let { if (it == "reasoning") "thought_level" else it },
        type = type,
        placement = placement,
    )

    @Test
    fun `orders controls while preserving generic overflow and explicit native quick placement`() {
        val raw = listOf(
            control("extra", AgentControlCategory.OTHER, AgentControlPlacement.MORE),
            control("thinking", AgentControlCategory.REASONING),
            control("temp", AgentControlCategory.MODEL_CONFIG, AgentControlPlacement.MORE),
            control("persistent", AgentControlCategory.MODEL_CONFIG, AgentControlPlacement.QUICK, AgentControlType.TOGGLE),
            control("fast", AgentControlCategory.SPEED, type = AgentControlType.TOGGLE),
            control("perm", AgentControlCategory.PERMISSION),
            control("mode", AgentControlCategory.MODE),
            control("model", AgentControlCategory.MODEL),
        )

        val groups = projectComposerControlGroups(
            controls = raw,
            localize = { it },
            onSelect = { _, _ -> },
        )

        assertEquals(
            listOf("mode", "fast", "model", "thinking", "perm", "temp", "persistent", "extra"),
            groups.map { it.id },
        )
        assertFalse(groups.first { it.id == "mode" }.advanced)
        assertFalse(groups.first { it.id == "fast" }.advanced)
        assertTrue(groups.first { it.id == "temp" }.advanced)
        assertTrue(groups.first { it.id == "extra" }.advanced)
        assertFalse(groups.first { it.id == "persistent" }.advanced)
        assertEquals(
            listOf("mode", "thinking", "perm"),
            projectQuickComposerControlGroups(groups).map { it.id },
        )
        assertEquals(
            listOf("fast", "temp", "persistent", "model", "extra"),
            projectMoreComposerControlGroups(groups).map { it.id },
        )
        val temperature = groups.single { it.id == "temp" }
        assertEquals(listOf("a", "b"), temperature.options.map { it.id })
    }
    @Test
    fun `all seven providers route same conversation id only to selected backend`() {
        val catalogs = ProviderId.entries.associateWith { provider ->
            AgentChatControls("same", connection = AgentConnection.READY, modelId = provider.wire, options = listOf(control(provider.wire, AgentControlCategory.MODE)))
        }
        ProviderId.entries.forEach { provider ->
            assertEquals(provider.wire, selectUnifiedComposerControls(ComposerControlRoute(provider, "same"), catalogs)?.modelId)
        }
        assertNull(selectUnifiedComposerControls(null, catalogs))
        assertNull(selectUnifiedComposerControls(ComposerControlRoute(ProviderId.DSH, "different"), catalogs))
        assertEquals(ComposerControlSource.UNAVAILABLE, composerControlSource(null, true, true, false, true))
        assertEquals(ComposerControlSource.NATIVE_OPTIONS, composerControlSource(null, false, true, false, true))
        assertEquals(ComposerControlSource.ROUTED, composerControlSource(catalogs[ProviderId.OPENCODE], true, true, false, true))
    }

    @Test
    fun `wakeable session does not expose old facade options in place of a ready Rust owner`() {
        val disconnected = AgentChatControls(conversationId = "focused", connection = AgentConnection.DISCONNECTED)
        assertEquals(
            ComposerControlSource.UNAVAILABLE,
            composerControlSource(disconnected, true, true, false, true),
        )
    }

    @Test
    fun `wakeable known owner retains the same cached control groups while disconnected`() {
        val pending = AgentChatControls(conversationId = "focused", connection = AgentConnection.DISCONNECTED,
            options = listOf(control("mode", AgentControlCategory.MODE), control("perm", AgentControlCategory.PERMISSION)))
        assertEquals(ComposerControlSource.ROUTED, composerControlSource(pending, true, true, false, true))
        assertEquals(ComposerControlSource.UNAVAILABLE, composerControlSource(pending, true, false, false, true))
        val before = projectComposerControlGroups(pending.options, { it }) { _, _ -> }
        val after = projectComposerControlGroups(pending.copy(connection = AgentConnection.READY).options, { it }) { _, _ -> }
        assertEquals(before.map { it.id to it.options.map { choice -> choice.id } },
            after.map { it.id to it.options.map { choice -> choice.id } })
    }

    @Test
    fun `selectUnifiedComposerControls preserves controls with commands or busy queue capabilities even without options`() {
        val commandOnly = AgentChatControls(
            conversationId = "c1",
            commands = listOf(AgentControlChoice("compact", "Compact")),
        )
        val queueOnly = AgentChatControls(
            conversationId = "c2",
            canQueue = true,
            queuedCount = 2,
        )
        val empty = AgentChatControls(conversationId = "c3")
        assertEquals(commandOnly, selectUnifiedComposerControls(ComposerControlRoute(ProviderId.CLAUDE, "c1"), mapOf(ProviderId.CLAUDE to commandOnly)))
        assertEquals(queueOnly, selectUnifiedComposerControls(ComposerControlRoute(ProviderId.CODEX, "c2"), mapOf(ProviderId.CODEX to queueOnly)))
        assertNull(selectUnifiedComposerControls(ComposerControlRoute(ProviderId.CODEX, "c3"), mapOf(ProviderId.CODEX to empty)))
    }


    @Test
    fun `same static groups render checked draft and native values without a different UI`() {
        val choices = listOf(
            control("model", AgentControlCategory.MODEL),
            control("reasoning", AgentControlCategory.REASONING),
            control("permission", AgentControlCategory.PERMISSION),
            control("mode", AgentControlCategory.MODE),
            control("speed", AgentControlCategory.SPEED),
        )
        val staged = choices.map { it.copy(selectedId = "b") }
        var tapped: Pair<String, String>? = null
        val before = projectComposerControlGroups(staged, { it }) { control, choice -> tapped = control.id to choice }
        val after = projectComposerControlGroups(choices.map { it.copy(selectedId = "b") }, { it }) { _, _ -> }
        fun visible(groups: List<ComposerOptionGroup>) = groups.map { group ->
            group.id to group.options.map { Triple(it.id, it.label, it.selected) }
        }
        assertEquals(visible(before), visible(after))
        val quickBefore = projectQuickComposerControlGroups(before)
        val quickAfter = projectQuickComposerControlGroups(after)
        assertEquals(listOf("mode", "reasoning", "permission"), quickBefore.map { it.id })
        assertEquals(listOf("speed", "model"), projectMoreComposerControlGroups(before).map { it.id })
        assertEquals(visible(quickBefore), visible(quickAfter))
        quickBefore.single { it.id == "permission" }.options.single { it.id == "b" }.onSelect()
        assertEquals("permission" to "b", tapped)
    }

    @Test
    fun `wide primary controls remain visible and sandbox stays secondary`() {
        val wideChoices = (1..7).map { AgentControlChoice("m$it", "M$it") }
        val raw = listOf(
            control("approvalPolicy", AgentControlCategory.PERMISSION).copy(choices = wideChoices),
            control("sandboxMode", AgentControlCategory.PERMISSION),
            control("reasoning", AgentControlCategory.REASONING),
            AgentControl(
                id = "wide_mode",
                label = "Mode",
                selectedId = "m1",
                choices = wideChoices,
                category = "mode",
                placement = AgentControlPlacement.QUICK,
            ),
            control("speed", AgentControlCategory.SPEED, AgentControlPlacement.MORE),
        )
        val groups = projectComposerControlGroups(raw, { it }) { _, _ -> }
        assertEquals(
            listOf("wide_mode", "reasoning", "approvalPolicy"),
            projectQuickComposerControlGroups(groups).map { it.id },
        )
        assertEquals(
            listOf("sandboxMode", "speed"),
            projectMoreComposerControlGroups(groups).map { it.id },
        )
    }

    @Test
    fun `dsh keeps agentPreset alongside execute-plan mode on quick card`() {
        val raw = listOf(
            control("agentPreset", AgentControlCategory.MODE),
            control("mode", AgentControlCategory.MODE),
            control("reasoningEffort", AgentControlCategory.REASONING),
            control("permissionPreset", AgentControlCategory.PERMISSION),
        )
        val groups = projectComposerControlGroups(raw, { it }) { _, _ -> }
        assertEquals(
            listOf("mode", "reasoningEffort", "permissionPreset", "agentPreset"),
            projectQuickComposerControlGroups(groups).map { it.id },
        )
    }

}
