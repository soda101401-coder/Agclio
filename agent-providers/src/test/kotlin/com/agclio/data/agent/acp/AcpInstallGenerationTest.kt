package com.agclio.data.agent.acp

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.*
import org.junit.Test

class AcpInstallGenerationTest {
    private val dist = AcpBinaryDist("linux-aarch64", "https://example.invalid/a.zip", "agent",
        listOf("acp"), "a".repeat(64))
    private val entry = AcpCatalogEntry("agent", "Agent", version = "1.2.3", binaries = listOf(dist))
    private fun prefix(binary:AcpBinaryDist = dist, runtime:String = "app:linux:a", abi:String = "aarch64", libc:String = "GLIBC", generation:String? = "device:inode") =
        AcpInstallGeneration.prefix(entry,"binary",binary,runtime,"INDEPENDENT_LINUX",abi,libc,"linux-aarch64",generation)

    @Test fun generationIdentityUsesExactSourceVersionAbiLibcAndRuntime() {
        val expected = prefix()
        assertNotNull(expected)
        assertNotEquals(expected, prefix(dist.copy(sha256 = "b".repeat(64))))
        assertNotEquals(expected, prefix(dist.copy(archiveUrl = "https://example.invalid/b.zip")))
        assertNotEquals(expected, prefix(runtime = "app:linux:b"))
        assertNotEquals(expected, prefix(abi = "x86_64"))
        assertNotEquals(expected, prefix(libc = "MUSL"))
        assertNull(prefix(dist.copy(sha256 = null)))
        assertNull(prefix(abi = ""))
        assertNull(prefix(generation = null))
        assertNotEquals(expected,prefix(generation = "device:new-inode"))
        val npm=entry.copy(npx=AcpPackageDist("npx","@example/agent@1.2.3"))
        fun npmPrefix(value:AcpCatalogEntry) = AcpInstallGeneration.prefix(value,"npx",null,"r","linux","aarch64","GLIBC","npx","device:inode")
        assertNotNull(npmPrefix(npm))
        assertNull(npmPrefix(npm.copy(npx=npm.npx!!.copy(packageSpec="@example/agent@latest"))))
        assertNotEquals(npmPrefix(npm.copy(npx=npm.npx!!.copy(args=listOf("A","B")))),
            npmPrefix(npm.copy(npx=npm.npx!!.copy(env=mapOf("A" to "B")))))
    }

    @Test fun reuseRequiresPublishedExactGenerationAndRealExecutableInsideIt() {
        val home=Files.createTempDirectory("acp-reuse").toRealPath()
        try {
            val target=home.resolve("bucket")
            val generation=target.resolve(AcpInstallGeneration.name(prefix(),entry.version))
            Files.createDirectories(generation)
            val executable=Files.writeString(generation.resolve("agent"),"fixture")
            assertTrue(executable.toFile().setExecutable(true))
            val provider=AcpProvider("provider:p","Agent",listOf(executable.toString(),"acp"),
                version=entry.version,managedInstallDir=generation.toString(),detectedRuntimeId="app:linux:a")
            fun canReuse(p:AcpProvider?, source:String?=prefix())=AcpInstallGeneration.reusable(
                p,entry.version,target.toString(),source,listOf("acp"),"app:linux:a", { Paths.get(it) }, { File(it).canonicalFile })
            assertTrue(canReuse(provider))
            assertFalse(canReuse(null))
            assertFalse(canReuse(provider.copy(managedInstallDir=target.toString())))
            assertFalse(canReuse(provider.copy(command=listOf("npx"))))
            assertFalse(canReuse(provider, prefix(dist.copy(archiveUrl="https://example.invalid/other.zip"))))
            assertFalse(canReuse(provider.copy(detectedRuntimeId="app:linux:b")))
            val other=Files.writeString(home.resolve("outside"),"do not reuse")
            other.toFile().setExecutable(true)
            Files.delete(executable)
            Files.createSymbolicLink(executable,other)
            assertFalse(canReuse(provider))
        } finally { home.toFile().deleteRecursively() }
    }

    @Test fun failedGenerationCleanupCannotRemoveAReplacementOrSibling() {
        val home=Files.createTempDirectory("acp-owned").toRealPath()
        try {
            val relative=Paths.get("bucket","new")
            val key=checkNotNull(AcpInstallGeneration.reserve(home,relative))
            Files.writeString(home.resolve(relative).resolve("partial"),"failed")
            val sibling=Files.createDirectories(home.resolve("bucket/old"))
            Files.writeString(sibling.resolve("agent"),"published")
            assertTrue(AcpAgentInstaller.deleteManagedDirectory(home,relative,key))
            assertFalse(Files.exists(home.resolve(relative)))
            assertEquals("published",Files.readString(sibling.resolve("agent")))
            val before=checkNotNull(AcpInstallGeneration.reserve(home,relative))
            Files.move(home.resolve(relative),home.resolve("bucket/moved"))
            AcpInstallGeneration.reserve(home,relative)
            Files.writeString(home.resolve(relative).resolve("new"),"replacement")
            assertThrows(IllegalStateException::class.java) {
                AcpAgentInstaller.deleteManagedDirectory(home,relative,before)
            }
            assertEquals("replacement",Files.readString(home.resolve(relative).resolve("new")))
        } finally { home.toFile().deleteRecursively() }
    }
}
