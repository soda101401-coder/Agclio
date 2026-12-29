package com.agclio.data.agent.dsh

import com.agclio.protocol.dsh.DshAccountBalance
import com.agclio.protocol.dsh.DshAccountProfile
import com.agclio.protocol.dsh.DshAccountStatus
import com.agclio.protocol.dsh.DshAccountView
import com.agclio.protocol.dsh.DshSignInAttempt
import com.agclio.protocol.dsh.DshSignInPhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DshAccountManagerTest {
    private val signedOut = DshAccountView(DshAccountStatus.SIGNED_OUT)
    private val signedIn = DshAccountView(DshAccountStatus.CREDENTIAL_STORED)
    private fun waiting(attempt: String) = signedOut.copy(attempt =
        DshSignInAttempt(attempt, DshSignInPhase.WAITING_BROWSER, "https://example.test/$attempt"))

    private class NativeAccount(
        override val identity: String,
        override val snapshot: DshAccountView,
    ) : DshAccountAccess {
        val events = Channel<DshAccountView>(Channel.UNLIMITED)
        var reads = 0
        var clicks = 0
        var balance: suspend () -> DshAccountBalance? = { null }
        var profile: suspend () -> DshAccountProfile? = { null }
        var signIn: suspend () -> DshAccountView = { error("No user clicked login") }

        override fun current() = true
        override suspend fun getAccountState(): DshAccountView { reads++; return snapshot }
        override fun watchAccount() = events.receiveAsFlow()
        override suspend fun startSignIn(): DshAccountView { clicks++; return signIn() }
        override suspend fun cancelSignIn(id: String) = error("unexpected cancel")
        override suspend fun signOut() = error("unexpected sign-out")
        override suspend fun getAccountProfile(): DshAccountProfile? = profile()
        override suspend fun getAccountBalance(): DshAccountBalance? = balance()
        override suspend fun setProviderKey(apiKey: String, ref: String) = error("unexpected key write")
        override suspend fun clearProviderKey(ref: String) = error("unexpected key clear")
        override suspend fun initializeDefaultModel() = Unit
    }

    @Test
    fun passiveAttachDisplaysNativeAttemptWithoutOpeningBrowserOrRepeatingRead() = runBlocking {
        val client = NativeAccount("runtime-a:1", waiting("external"))
        val manager = DshAccountManager(this)
        try {
            manager.attachNative(client)
            assertEquals("external", manager.state.value.attemptId)
            assertEquals("https://example.test/external", manager.state.value.authorizeUrl)
            assertNull(manager.state.value.browserRequest)
            assertEquals(0, client.reads)
            assertEquals(0, client.clicks)
        } finally { manager.detach() }
    }

    @Test
    fun confirmedExplicitAttemptCanBeConsumedOnceAcrossTwoForegroundSurfaces() = runBlocking {
        val client = NativeAccount("runtime-a:1", signedOut)
        val manager = DshAccountManager(this)
        try {
            manager.attachNative(client)
            client.signIn = { signedOut.copy(attempt = DshSignInAttempt("native-initializing", DshSignInPhase.INITIALIZING)) }
            manager.startSignIn().getOrThrow()
            assertNull(manager.state.value.browserRequest)
            client.events.send(waiting("different-attempt"))
            withTimeout(2_000) { manager.state.first { it.attemptId == "different-attempt" } }
            assertNull(manager.state.value.browserRequest)
            client.events.send(waiting("native-initializing"))
            val request = withTimeout(2_000) { manager.state.first { it.browserRequest != null }.browserRequest!! }
            assertEquals("https://example.test/native-initializing", manager.takeBrowserUrl(request))
            assertNull(manager.takeBrowserUrl(request))
            assertEquals(1, client.clicks)
            val refreshed = waiting("native-initializing")
            client.events.send(refreshed.copy(attempt =
                refreshed.attempt?.copy(authorizeUrl = "https://example.test/refreshed")))
            withTimeout(2_000) { manager.state.first { it.authorizeUrl == "https://example.test/refreshed" } }
            assertNull(manager.state.value.browserRequest)
            client.signIn = { waiting("new-explicit-attempt") }
            manager.startSignIn().getOrThrow()
            val next = checkNotNull(manager.state.value.browserRequest)
            assertEquals("https://example.test/new-explicit-attempt", manager.takeBrowserUrl(next))
        } finally { manager.detach() }
    }

    @Test
    fun replacedAccountOwnerCannotPublishLateBrowserReceipt() = runBlocking {
        val manager = DshAccountManager(this)
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<DshAccountView>()
        try {
            val old = NativeAccount("runtime-a:1", signedOut)
            old.signIn = { entered.complete(Unit); reply.await() }
            manager.attachNative(old)
            val result = async { manager.startSignIn() }
            withTimeout(2_000) { entered.await() }
            manager.attachNative(NativeAccount("runtime-b:2", waiting("already-pending")))
            reply.complete(waiting("late-old-receipt"))
            assertTrue(withTimeout(2_000) { result.await() }.isFailure)
            assertEquals("already-pending", manager.state.value.attemptId)
            assertNull(manager.state.value.browserRequest)
        } finally { manager.detach() }
    }

    @Test
    fun terminalWatchObservationPreventsLateStartReceiptFromReopeningBrowser() = runBlocking {
        val manager = DshAccountManager(this)
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<DshAccountView>()
        try {
            val client = NativeAccount("runtime-a:1", signedOut)
            client.signIn = { entered.complete(Unit); reply.await() }
            manager.attachNative(client)
            val result = async { manager.startSignIn() }
            withTimeout(2_000) { entered.await() }
            client.events.send(signedIn)
            withTimeout(2_000) { manager.state.first { it.signedIn } }
            reply.complete(waiting("late-receipt"))
            withTimeout(2_000) { result.await() }.getOrThrow()
            assertTrue(manager.state.value.signedIn)
            assertNull(manager.state.value.browserRequest)
        } finally { manager.detach() }
    }

    @Test
    fun lateBalanceFromPreviousNativeSignInCannotReplaceSignedOutSnapshot() = runBlocking {
        val client = NativeAccount("runtime-a:1", signedIn)
        val manager = DshAccountManager(this)
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<DshAccountBalance?>()
        try {
            client.profile = { DshAccountProfile(id = "initial-account") }
            manager.attachNative(client)
            withTimeout(2_000) { manager.state.first { it.profile?.id == "initial-account" } }
            client.balance = { entered.complete(Unit); reply.await() }
            val result = async { manager.refreshBalanceOnly() }
            withTimeout(2_000) { entered.await() }
            client.events.send(signedOut)
            withTimeout(2_000) { manager.state.first { it.phase == DshAccountManager.Phase.SIGNED_OUT } }
            reply.complete(DshAccountBalance(recharge = emptyList(), bonus = emptyList()))
            assertNull(withTimeout(2_000) { result.await() })
            assertNull(manager.state.value.balance)
        } finally { manager.detach() }
    }

    @Test
    fun lateProfileAndBalanceCannotCrossSignOutAndSignInOnSameNativeConnection() = runBlocking {
        val client = NativeAccount("runtime-a:1", signedIn)
        val manager = DshAccountManager(this)
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<DshAccountProfile?>()
        try {
            client.profile = { DshAccountProfile(id = "initial-account") }
            manager.attachNative(client)
            withTimeout(2_000) { manager.state.first { it.profile?.id == "initial-account" } }
            client.profile = { entered.complete(Unit); reply.await() }
            val oldResult = async { manager.refreshProfileAndBalance() }
            withTimeout(2_000) { entered.await() }
            client.events.send(signedOut)
            withTimeout(2_000) { manager.state.first { it.phase == DshAccountManager.Phase.SIGNED_OUT } }
            client.profile = { DshAccountProfile(id = "new-account") }
            client.events.send(signedIn)
            withTimeout(2_000) { manager.state.first { it.profile?.id == "new-account" } }
            reply.complete(DshAccountProfile(id = "old-account"))
            withTimeout(2_000) { oldResult.await() }
            assertEquals("new-account", manager.state.value.profile?.id)
        } finally { manager.detach() }
    }
}
