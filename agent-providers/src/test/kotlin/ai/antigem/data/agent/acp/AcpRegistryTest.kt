package ai.antigem.data.agent.acp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpRegistryTest {
    @Test
    fun installedDiscoveryUsesStableRuntimeIdentityAndKeepsExistingConfiguration() {
        val terminal = AcpProvider("", "Terminal", listOf("/home/user/bin/demo", "--acp"), registryId = "demo")
        val alias = terminal.copy(command = listOf("/usr/bin/demo", "--acp"))
        val builtIn = AcpProvider("", "Codex", listOf("/usr/bin/codex-acp"), registryId = "codex-acp")
        val detected = detectedAcpProviders("linux-a", listOf(terminal, alias, builtIn)).single()
        assertEquals("linux-a", detected.detectedRuntimeId)
        assertEquals(detected.id, detectedAcpProviders("linux-a", listOf(alias)).single().id)
        assertFalse(detected.id == detectedAcpProviders("linux-b", listOf(terminal)).single().id)

        val manual = detected.copy(id = "provider:manual", enabled = false, directory = "/work")
        assertEquals(listOf(manual), mergeAcpProviders(listOf(manual), listOf(detected)))
        assertEquals(listOf(detected), mergeAcpProviders(emptyList(), listOf(detected)))
    }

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

    @Test
    fun parseCatalogPreservesBinaryArchiveNpxUvxIconsAndUnsupportedArch() {
        val catalog = AcpRegistry.parseCatalog("""
            {"agents":[
              {
                "id":"amp-acp",
                "name":"Amp",
                "version":"0.13.0",
                "description":"Amp ACP",
                "icon":"https://cdn.agentclientprotocol.com/registry/v1/latest/amp-acp.svg",
                "website":"https://ampcode.com",
                "distribution":{
                  "binary":{
                    "linux-aarch64":{
                      "archive":"https://example.com/amp.tar.gz",
                      "cmd":"./amp-acp",
                      "args":["--acp"],
                      "sha256":"ad7e1c23ec29bf47f757d656fc4c9a957dd60533da034213a6bc7d33d1813d32"
                    }
                  }
                }
              },
              {
                "id":"auggie",
                "name":"Auggie CLI",
                "version":"0.37.0",
                "distribution":{
                  "npx":{
                    "package":"@augmentcode/auggie@0.37.0",
                    "args":["--acp"],
                    "env":{"AUGMENT_DISABLE_AUTO_UPDATE":"1"}
                  }
                }
              },
              {
                "id":"x64-only",
                "name":"X64 Only",
                "version":"1.0.0",
                "distribution":{
                  "binary":{
                    "linux-x86_64":{"archive":"https://example.com/x64.tar.gz","cmd":"./x64"}
                  }
                }
              }
            ]}
        """.trimIndent())

        assertEquals(3, catalog.size)
        val amp = catalog[0]
        assertTrue(amp.supportedOnArm64)
        assertTrue(amp.hasDownloadableBinary)
        assertEquals("0.13.0", amp.version)
        assertEquals("https://cdn.agentclientprotocol.com/registry/v1/latest/amp-acp.svg", amp.iconUrl)
        assertEquals("https://example.com/amp.tar.gz", amp.binaries.single().archiveUrl)

        val auggie = catalog[1]
        assertTrue(auggie.supportedOnArm64)
        assertEquals("@augmentcode/auggie@0.37.0", auggie.npx?.packageSpec)
        assertEquals(mapOf("AUGMENT_DISABLE_AUTO_UPDATE" to "1"), auggie.npx?.env)

        val x64 = catalog[2]
        assertFalse(x64.supportedOnArm64)
        assertEquals("仅 x86_64", x64.primaryDistributionLabel)
    }
}
