package ai.antigem.ui.chat

import ai.antigem.data.agent.AgentChatOptionsBackend
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentMessageActionsBackend
import ai.antigem.data.remote.SlashCommandItem
import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ChatNativeProviderRegistryTest {

    private class FakeOptionsBackend : AgentChatOptionsBackend {
        override fun observeChatOptions(modelId: String): Flow<List<AgentControl>> = flowOf(emptyList())
        override fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String) = Unit
    }

    private class FakeActionsBackend : AgentMessageActionsBackend

    @Test
    fun lookupByKindAndOptionsBackendIdentityWorks() {
        val claudeOptions = FakeOptionsBackend()
        val codexOptions = FakeOptionsBackend()
        val claudeActions = FakeActionsBackend()
        val slashFlow = MutableStateFlow(listOf(SlashCommandItem(name = "help", command = "/help", description = "help")))
        val pendingFlow = MutableStateFlow(true)

        val registry = ChatNativeProviderRegistry(
            listOf(
                ChatNativeProviderAdapter(
                    kind = AgentKind.CLAUDE,
                    optionsBackend = claudeOptions,
                    actionsBackend = claudeActions,
                    slashCommands = slashFlow,
                ),
                ChatNativeProviderAdapter(
                    kind = AgentKind.CODEX,
                    optionsBackend = codexOptions,
                    extraPendingApproval = pendingFlow,
                ),
            ),
        )

        assertSame(claudeOptions, registry[AgentKind.CLAUDE]?.optionsBackend)
        assertNull(registry[AgentKind.DSH])
        assertNull(registry[null])
        assertEquals(AgentKind.CODEX, registry.byOptionsBackend(codexOptions)?.kind)
        assertNull(registry.byOptionsBackend(FakeOptionsBackend()))
        assertEquals(mapOf(AgentKind.CLAUDE to claudeActions), registry.actionsBackends())
        assertEquals(listOf(slashFlow), registry.slashCommandFlows())
        assertEquals(listOf(pendingFlow), registry.extraPendingApprovalFlows())
    }

    @Test
    fun legacyMessageOwnerPreservesDeterministicRegistrationOrder() {
        val registry = ChatNativeProviderRegistry(
            listOf(
                ChatNativeProviderAdapter(kind = AgentKind.AGY),
                ChatNativeProviderAdapter(kind = AgentKind.CLAUDE),
                ChatNativeProviderAdapter(
                    kind = AgentKind.OPENCODE,
                    hasLegacyConversation = { it == "shared" || it == "oc-1" },
                ),
                ChatNativeProviderAdapter(
                    kind = AgentKind.CODEX,
                    hasLegacyConversation = { it == "shared" || it == "cx-1" },
                ),
                ChatNativeProviderAdapter(
                    kind = AgentKind.DSH,
                    hasLegacyConversation = { it == "dsh-1" },
                ),
            ),
        )

        assertEquals(AgentKind.OPENCODE, registry.legacyMessageOwner("shared"))
        assertEquals(AgentKind.OPENCODE, registry.legacyMessageOwner("oc-1"))
        assertEquals(AgentKind.CODEX, registry.legacyMessageOwner("cx-1"))
        assertEquals(AgentKind.DSH, registry.legacyMessageOwner("dsh-1"))
        assertNull(registry.legacyMessageOwner("unknown"))
    }

    @Test
    fun selectionAndStartupHooksDispatchExactEnabledTransitions() {
        val events = mutableListOf<String>()
        val registry = ChatNativeProviderRegistry(
            listOf(
                ChatNativeProviderAdapter(
                    kind = AgentKind.AGY,
                    startInitial = { events += "start:AGY" },
                    onSelectionChanged = { en, was -> events += "sel:AGY:$en:$was" },
                ),
                ChatNativeProviderAdapter(
                    kind = AgentKind.CODEX,
                    startInitial = { events += "start:CODEX" },
                    onSelectionChanged = { en, was -> events += "sel:CODEX:$en:$was" },
                ),
            ),
        )

        registry.startEnabled(setOf(AgentKind.CODEX))
        registry.applySelection(enabled = setOf(AgentKind.AGY), previous = setOf(AgentKind.CODEX))

        assertEquals(
            listOf("start:CODEX", "sel:AGY:true:false", "sel:CODEX:false:true"),
            events,
        )
    }

    @Test
    fun retryConnectionsHonorsAlwaysRemoteAndFocusedRules() {
        val retried = mutableListOf<AgentKind>()
        val registry = ChatNativeProviderRegistry(
            listOf(
                ChatNativeProviderAdapter(
                    kind = AgentKind.AGY,
                    retryAlwaysWhenEnabled = true,
                    retryConnections = { retried += AgentKind.AGY },
                ),
                ChatNativeProviderAdapter(
                    kind = AgentKind.CLAUDE,
                    retryConnections = { retried += AgentKind.CLAUDE },
                ),
                ChatNativeProviderAdapter(
                    kind = AgentKind.OPENCODE,
                    retryWhenRemoteEvenIfUnfocused = true,
                    retryConnections = { retried += AgentKind.OPENCODE },
                ),
                ChatNativeProviderAdapter(
                    kind = AgentKind.CODEX,
                    retryWhenRemoteEvenIfUnfocused = true,
                    retryConnections = { retried += AgentKind.CODEX },
                ),
                ChatNativeProviderAdapter(
                    kind = AgentKind.DSH,
                    retryConnections = { retried += AgentKind.DSH },
                ),
            ),
        )

        val allEnabled = AgentKind.entries.toSet()

        // Local mode focused on Claude: AGY (always) + CLAUDE (focused)
        registry.retryConnections(enabled = allEnabled, isRemote = false, focusedAgent = AgentKind.CLAUDE)
        assertEquals(listOf(AgentKind.AGY, AgentKind.CLAUDE), retried)

        // Remote mode focused on DSH: AGY (always) + OPENCODE/CODEX (remote) + DSH (focused)
        retried.clear()
        registry.retryConnections(enabled = allEnabled, isRemote = true, focusedAgent = AgentKind.DSH)
        assertEquals(listOf(AgentKind.AGY, AgentKind.OPENCODE, AgentKind.CODEX, AgentKind.DSH), retried)

        // Disabled provider is skipped even if focused or retryAlwaysWhenEnabled
        retried.clear()
        registry.retryConnections(enabled = setOf(AgentKind.CODEX), isRemote = false, focusedAgent = AgentKind.CLAUDE)
        assertEquals(emptyList<AgentKind>(), retried)
    }

    @Test
    fun foregroundLifecycleSkillsAndDisposeHooksFilterByEnabledSet() {
        val events = mutableListOf<String>()
        val registry = ChatNativeProviderRegistry(
            listOf(
                ChatNativeProviderAdapter(
                    kind = AgentKind.CODEX,
                    onForegroundRestore = { events += "fg:CODEX" },
                    onReturnedFromBackground = { events += "bg:CODEX" },
                    onSkillsChanged = { events += "skills:CODEX" },
                    onRemoteBridgeStateChanged = { on, was -> events += "remote:CODEX:$on:$was" },
                    onDefaultRuntimeChanged = { events += "runtime:CODEX" },
                    onDispose = { events += "dispose:CODEX" },
                ),
                ChatNativeProviderAdapter(
                    kind = AgentKind.DSH,
                    onForegroundRestore = { events += "fg:DSH" },
                    onSkillsChanged = { events += "skills:DSH" },
                    onDispose = { events += "dispose:DSH" },
                ),
            ),
        )

        val enabled = setOf(AgentKind.CODEX)
        registry.restoreForeground(enabled) { it == AgentKind.CODEX }
        registry.restoreForeground(enabled) { false }
        registry.onReturnedFromBackground(enabled)
        registry.onSkillsChanged(AgentKind.CODEX, enabled)
        registry.onSkillsChanged(AgentKind.DSH, enabled)
        registry.onRemoteBridgeStateChanged(enabled, online = true, wasOnline = false)
        registry.onDefaultRuntimeChanged(enabled)
        registry.disposeAll()

        assertEquals(
            listOf(
                "fg:CODEX",
                "bg:CODEX",
                "skills:CODEX",
                "remote:CODEX:true:false",
                "runtime:CODEX",
                "dispose:CODEX",
                "dispose:DSH",
            ),
            events,
        )
    }
}
