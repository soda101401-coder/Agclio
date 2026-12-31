package com.agclio.ui.agents

import com.agclio.data.agent.acp.AcpProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AcpAccountEnvironmentTest {
    @Test
    fun updatingAccountPreservesInstalledRegistryLaunchAndMcp() {
        val provider = AcpProvider(
            id = "provider:registered",
            name = "Registered ACP",
            command = listOf("/opt/agent with spaces", "--stdio", ""),
            directory = "/existing/project",
            environment = mapOf("OLD_KEY" to "old"),
            mcpServers = Json.parseToJsonElement("""[{"name":"local","command":"tool"}]""") as JsonArray,
            registryId = "registered",
            managedInstallDir = "/opt/registry/registered",
            detectedRuntimeId = "runtime",
            enabled = false,
            version = "1.2.3",
        )
        assertEquals(
            provider.copy(environment = mapOf("NEW_KEY" to "new=token", "ENDPOINT" to "https://example.test")),
            acpAccountEnvironmentUpdate(provider, "NEW_KEY=new=token\nENDPOINT=https://example.test"),
        )
        assertEquals(provider.copy(environment = emptyMap()), acpAccountEnvironmentUpdate(provider, ""))
        assertNull(acpAccountEnvironmentUpdate(provider, "INVALID KEY=secret"))
    }
}
