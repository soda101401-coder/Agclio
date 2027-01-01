package com.agclio.ui.chat

import com.agclio.data.agent.AgentChatControls
import com.agclio.data.agent.AgentConnection
import com.agclio.data.agent.AgentContextUsage
import com.agclio.data.session.ProviderId
import com.agclio.data.session.RunPhase
import com.agclio.data.session.RunState
import com.agclio.data.session.SessionCanonicalMeta
import com.agclio.data.session.SessionKey
import com.agclio.data.session.SessionMessage
import com.agclio.data.session.SessionSnapshot
import com.agclio.data.session.SlashCommand
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FocusedSlashMenuChangesTest {
    @Test fun tokenAndContextChangesNeverRebuildSlashMenuButNativeCatalogAndOwnerDo() = runTest {
        val base = SessionSnapshot(
            SessionKey("work", ProviderId.CODEX, "thread"), bridgeEpoch = 1, revision = 1,
            canonicalMeta = SessionCanonicalMeta(runtimeId = "runtime"),
            slashCommands = listOf(SlashCommand("review")),
        )
        val snapshots = MutableStateFlow<SessionSnapshot?>(base)
        val controls = MutableStateFlow<AgentChatControls?>(null)
        val signals = mutableListOf<Pair<FocusedSlashCatalogSignal?, Pair<String, AgentConnection>?>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            observeSlashMenuChanges(snapshots, controls).collect { signals += it }
        }
        runCurrent()
        assertEquals(1, signals.size)
        repeat(60) { i ->
            snapshots.value = base.copy(revision = 2L + i, runState = RunState(RunPhase.RUNNING, "turn"),
                messages = listOf(SessionMessage("reply", "assistant", "token $i")),
                nativeExt = buildJsonObject { put("quota", i) })
            runCurrent()
        }
        assertEquals(1, signals.size)
        snapshots.value = base.copy(revision = 100, slashCommands = listOf(SlashCommand("review"), SlashCommand("status")))
        runCurrent()
        assertEquals(listOf("review", "status"), signals.last().first!!.commands.map { it.name })
        assertEquals(2, signals.size)
        snapshots.value = snapshots.value!!.copy(bridgeEpoch = 2)
        runCurrent()
        assertEquals(3, signals.size)
        snapshots.value = snapshots.value!!.copy(canonicalMeta = SessionCanonicalMeta(runtimeId = "runtime-new"))
        runCurrent()
        assertEquals(4, signals.size)
        snapshots.value = null
        runCurrent()
        assertEquals(5, signals.size)
        assertNull(signals.last().first)
    }

    @Test fun rustSlashCommandsAndAcpReadinessTriggerWhileLegacyNativeExtIsIgnored() = runTest {
        val base = SessionSnapshot(
            SessionKey("work", ProviderId.ACP, "thread"),
            bridgeEpoch = 1,
            slashCommands = listOf(SlashCommand("compact")),
        )
        val snapshots = MutableStateFlow<SessionSnapshot?>(base)
        val controls = MutableStateFlow<AgentChatControls?>(AgentChatControls("thread", AgentConnection.CONNECTING))
        val signals = mutableListOf<Pair<FocusedSlashCatalogSignal?, Pair<String, AgentConnection>?>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            observeSlashMenuChanges(snapshots, controls).collect { signals += it }
        }
        runCurrent()
        assertEquals(1, signals.size)
        controls.value = controls.value!!.copy(context = AgentContextUsage(used = 42, limit = 200))
        runCurrent()
        assertEquals(1, signals.size)
        controls.value = controls.value!!.copy(connection = AgentConnection.READY)
        runCurrent()
        assertEquals(2, signals.size)
        assertEquals("thread" to AgentConnection.READY, signals.last().second)
        // Legacy nativeExt availableCommands alone must not trigger a slash menu rebuild.
        snapshots.value = base.copy(revision = 1, nativeExt = buildJsonObject {
            put("availableCommands", JsonArray(listOf(JsonPrimitive("compact"), JsonPrimitive("clear")))) })
        runCurrent()
        assertEquals(2, signals.size)
        snapshots.value = base.copy(revision = 2, slashCommands = listOf(SlashCommand("compact"), SlashCommand("clear")))
        runCurrent()
        assertEquals(3, signals.size)
        assertEquals(listOf("compact", "clear"), signals.last().first!!.commands.map { it.name })
        controls.value = controls.value!!.copy(connection = AgentConnection.DISCONNECTED)
        runCurrent()
        assertEquals(4, signals.size)
        assertEquals("thread" to AgentConnection.DISCONNECTED, signals.last().second)
    }
}
