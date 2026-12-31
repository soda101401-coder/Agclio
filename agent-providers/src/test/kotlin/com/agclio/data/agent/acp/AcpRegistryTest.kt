package com.agclio.data.agent.acp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger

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
                "id":"uvx-agent",
                "name":"UVX Agent",
                "distribution":{
                  "uvx":{"package":"example-acp==1.0.0","args":["--acp"]}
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

        assertEquals(4, catalog.size)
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

        val uvx = catalog[2]
        assertTrue(uvx.supportedOnArm64)
        assertEquals("example-acp==1.0.0", uvx.uvx?.packageSpec)
        assertEquals(listOf("--acp"), uvx.uvx?.args)

        val x64 = catalog[3]
        assertFalse(x64.supportedOnArm64)
        assertEquals("仅 x86_64", x64.primaryDistributionLabel)
    }
    @Test fun concurrentRefreshSharesOneFetchAndKeepsLastConfirmedCatalogAfterFailure() = runBlocking {
        val previous = listOf(AcpCatalogEntry("before", "Before"))
        AcpRegistry.refreshCatalog(true) { previous }
        val next = listOf(AcpCatalogEntry("after", "After"))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val loads = AtomicInteger()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            AcpRegistry.refreshCatalog(true) {
                loads.incrementAndGet()
                started.complete(Unit)
                release.await()
                next
            }
        }
        started.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            AcpRegistry.refreshCatalog(true) { error("duplicate official catalog fetch") }
        }
        assertEquals(previous, AcpRegistry.catalogSnapshot())
        release.complete(Unit)
        assertEquals(next, first.await())
        assertEquals(next, second.await())
        assertEquals(1, loads.get())

        val failure = runCatching { AcpRegistry.refreshCatalog(true) { error("network failure") } }
        assertTrue(failure.isFailure)
        assertEquals(next, AcpRegistry.catalogSnapshot())
        assertEquals(next, AcpRegistry.refreshCatalog(false) { error("discarded confirmed catalog") })
    }

}
