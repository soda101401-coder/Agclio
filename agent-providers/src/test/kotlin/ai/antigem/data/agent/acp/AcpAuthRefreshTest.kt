package ai.antigem.data.agent.acp

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AcpAuthRefreshTest {
    private val cached = AcpChatBackend.Probe("1", "2", "unauthenticated", offersLogin = true)
    private val authenticated = cached.copy(authState = "authenticated", accountLabel = "native account")

    @Test
    fun inconclusiveOrNegativeCredentialProbeFallsBackToAgent() = runBlocking {
        for (status in listOf(null, AcpCliAuthProbe.CliAuthStatus("unauthenticated"))) {
            assertEquals(authenticated, refreshAcpAuthStatus(cached, { status }, { authenticated }))
        }
    }

    @Test
    fun confirmedCredentialsAvoidStartingAgentAgain() = runBlocking {
        val result = refreshAcpAuthStatus(
            cached,
            { AcpCliAuthProbe.CliAuthStatus("authenticated", "local account") },
            { error("Native handshake not needed") },
        )
        assertEquals(cached.copy(authState = "authenticated", accountLabel = "local account"), result)
    }

    @Test
    fun protocolStatusTakesPrecedenceOverLocalCredentials() = runBlocking {
        val native = cached.copy(supportsProtocolAuthStatus = true)
        assertEquals(native, refreshAcpAuthStatus(native, { error("Native status is authoritative") }, { native }))
    }

    @Test
    fun openingWithoutACacheReadsNativeStatus() = runBlocking {
        assertEquals(authenticated, refreshAcpAuthStatus(null, { error("Handshake is not cached") }, { authenticated }))
    }
}
