package ai.antigem.data.agent.dsh

import org.junit.Assert.*
import org.junit.Test

class DshRemoteConnectInputTest {
    @Test fun launchUrlSeparatesTokenAndPersistableEndpoint() {
        val input = parseDshRemoteConnectInput("dsh web: https://example.test:8443/harness/?token=test%2Btoken", " forwarding.test:8443 ")
        assertEquals("https://example.test:8443/harness", input.baseUrl)
        assertEquals("forwarding.test:8443", input.authority)
        assertEquals("test+token", input.token)
        assertFalse(input.toString().contains("test+token"))
    }

    @Test fun plainEndpointDoesNotCreateCredential() {
        val input = parseDshRemoteConnectInput(" http://localhost:3080/ ", null)
        assertEquals("http://localhost:3080", input.baseUrl)
        assertEquals("localhost:3080", input.authority)
        assertNull(input.token)
    }

    @Test fun credentialInPlainUrlIsRejectedWithoutEcho() {
        val invalid = "https://person:private@example.test/"
        val error = runCatching { parseDshRemoteConnectInput(invalid, null) }.exceptionOrNull()
        assertNotNull(error)
        assertFalse(error!!.message.orEmpty().contains("private"))
    }
}
