package ai.antigem.data.agent.acp

import org.junit.Assert.assertEquals
import org.junit.Test

class AcpRegistryTest {
    @Test
    fun onlyProbesLocalBinaryEntrypoints() {
        val entries = AcpRegistry.parse("""
            {"agents":[
              {"id":"sample","name":"Sample","distribution":{"binary":{"linux-aarch64":{"cmd":"./bin/sample","args":["acp"]}}}},
              {"id":"download","name":"Download","distribution":{"npx":{"package":"download"}}},
              {"id":"unsafe","name":"Unsafe","distribution":{"binary":{"linux-aarch64":{"cmd":"../bash"}}}}
            ]}
        """.trimIndent())
        assertEquals(listOf("sample"), entries.map { it.registryId })
        assertEquals(listOf("sample", "acp"), entries.single().command)
    }
}
