package ai.antigem.data.agent.acp

import ai.antigem.data.agent.extensions.hasPhoneMcpBinding
import ai.antigem.data.agent.extensions.phoneMcpDirectLoopback
import ai.antigem.domain.model.AgentKind
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class AcpPhoneMcpTest {
    @Test fun preservesExplicitNativeConfigurationIncludingDisabledAliases() {
        assertTrue(hasPhoneMcpBinding(buildJsonObject { put("disabled", true) }, "agclio_android_abcd"))
        assertTrue(hasPhoneMcpBinding(buildJsonObject {
            put("serverUrl", "http://127.0.0.1:8973/android")
            put("disabled", true)
        }, "my_phone"))
        assertTrue(hasPhoneMcpBinding(buildJsonObject { put("name", "android_automation_mcp") }))
        assertFalse(hasPhoneMcpBinding(buildJsonObject { put("serverUrl", "https://another.test/android") }, "other"))
    }

    @Test fun acceptsOnlyEnabledBuiltInOrStillRegisteredManagedLocalTargets() {
        val agy = requireNotNull(AcpPreferences.builtIn(AgentKind.AGY))
        assertTrue(phoneMcpLocalProvider(agy, agy, null))
        assertFalse(phoneMcpLocalProvider(agy.copy(enabled = false), agy, null))
        val managed = AcpProvider("provider:example", "Example", listOf("/managed/p/bin/acp"), managedInstallDir = "/managed/p")
        assertTrue(phoneMcpLocalProvider(managed, agy, managed))
        assertFalse(phoneMcpLocalProvider(managed, agy, null))
        val ssh = managed.copy(command = listOf("ssh", "remote", "acp"))
        assertFalse(phoneMcpLocalProvider(ssh, agy, ssh))
        val escaped = managed.copy(command = listOf("/managed/p/../../usr/bin/ssh"))
        assertFalse(phoneMcpLocalProvider(escaped, agy, escaped))
    }

    @Test fun refusesToSendHeadersViaAnUnexcludedProxy() {
        assertTrue(phoneMcpDirectLoopback(emptyMap()))
        assertFalse(phoneMcpDirectLoopback(mapOf("http_proxy" to "remote", "no_proxy" to "localhost")))
        assertFalse(phoneMcpDirectLoopback(mapOf("NO_PROXY" to "127.0.0.1", "no_proxy" to "localhost")))
        assertTrue(phoneMcpDirectLoopback(mapOf("http_proxy" to "proxy", "NO_PROXY" to "localhost,127.0.0.1")))
    }
}
