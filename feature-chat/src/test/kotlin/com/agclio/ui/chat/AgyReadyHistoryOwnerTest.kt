package com.agclio.ui.chat

import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LocalServerManager.AgyHubPreviewPhase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgyReadyHistoryOwnerTest {
    @Test fun genuineHubReadyRefreshesHistoryWithoutLoginAndOnlyForExactSelectedRuntime() = runTest {
        val selected = "app:linux:ubuntu"
        val account = "app:linux:debian"
        fun row(id: String, phase: AgyHubPreviewPhase, generation: Long, loggedIn: Boolean? = null) =
            LocalServerManager.AgyHubPreviewStatus(
                phase = phase, runtimeId = id, generation = generation,
                hostGeneration = "host-1", loggedIn = loggedIn,
            )
        val starting = row(selected, AgyHubPreviewPhase.STARTING, 1)
        val accountReady = row(account, AgyHubPreviewPhase.READY, 9, true)
        val statuses = MutableStateFlow(mapOf(selected to starting, account to accountReady))
        val historyRuntime = MutableStateFlow<String?>(selected)
        val historyReads = mutableListOf<ReadyAgyHubOwner>()
        val accountReads = mutableListOf<ReadyAgyHubOwner>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            var oldAccount: ReadyAgyHubOwner? = null
            var oldHistory: ReadyAgyHubOwner? = null
            observeReadyAgyHubOwners(statuses, historyRuntime) { account }.collect { (accountOwner, historyOwner) ->
                if (accountOwner != null && accountOwner != oldAccount) accountReads += accountOwner
                if (historyOwner != null && historyOwner != oldHistory) historyReads += historyOwner
                oldAccount = accountOwner
                oldHistory = historyOwner
            }
        }
        runCurrent()
        assertEquals(listOf(account),accountReads.map { it.runtimeId })
        assertTrue(historyReads.isEmpty())
        // Login is explicitly false but native Hub transport is genuinely ready.
        val ready = row(selected,AgyHubPreviewPhase.READY,1,false)
        statuses.value = mapOf(selected to ready, account to accountReady)
        runCurrent()
        assertEquals(listOf(selected),historyReads.map { it.runtimeId })
        statuses.value = mapOf(selected to ready.copy(loggedIn = null, lsVersion = "2.43.0", port = 4400),
            account to accountReady.copy(port = 4401))
        runCurrent()
        assertEquals(1,historyReads.size)
        assertEquals(1,accountReads.size)
        // A new actual account revision or generation is a fresh native directory receipt.
        statuses.value = mapOf(selected to ready.copy(accountRevision = 1),account to accountReady)
        runCurrent()
        assertEquals(2,historyReads.size)
        statuses.value = mapOf(selected to ready.copy(generation = 2,hostGeneration="host-2"),account to accountReady)
        runCurrent()
        assertEquals(3,historyReads.size)
        // Changing selected history scope must not silently borrow the account runtime.
        historyRuntime.value = "app:linux:sleeping"
        runCurrent()
        assertEquals(3,historyReads.size)
        historyRuntime.value = account
        runCurrent()
        assertEquals(account,historyReads.last().runtimeId)
        assertEquals(1,accountReads.size)
    }
}
