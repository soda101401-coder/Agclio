package ai.antigem.data.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedAndroidSdkTest {
    @get:Rule val temp = TemporaryFolder()

    private fun release(store: File, tool: SharedTool, version: String, paths: List<String>): File {
        val target = File(store, "${tool.id}/linux-arm64")
        val root = File(target, version)
        (paths + tool.entryPath).distinct().forEach { path ->
            File(root, path).apply {
                parentFile!!.mkdirs()
                writeText("fixture")
                setExecutable(true)
            }
        }
        File(root, ".agclio-source-sha256").writeText("a".repeat(64) + "\n")
        File(target, "active").writeText("$version\n")
        return root.canonicalFile
    }

    @Test fun sdkImportIsIndependentOfStoreAndExecutor() {
        val store = File(temp.root, "components")
        val ubuntu = temp.newFolder("ubuntu")
        val debian = temp.newFolder("debian")
        val native = listOf("bin/aapt2", "bin/aidl", "bin/zipalign", "bin/split-select")
        release(store, SharedTool.ANDROID_BUILD_TOOLS, "platform-tools-36.0.0", native)
        release(store, SharedTool.ANDROID_JAVA_TOOLS, "v36", listOf(
            "build-tools/36.0.0/d8", "build-tools/36.0.0/apksigner",
            "build-tools/36.0.0/lib/apksigner.jar", "build-tools/36.0.0/core-lambda-stubs.jar",
            "build-tools/36.0.0/source.properties"))
        val platform = release(store, SharedTool.ANDROID_PLATFORM_36, "r1", emptyList())
        File(platform, SharedTool.ANDROID_PLATFORM_36.entryPath).setExecutable(false)
        assertNull(SharedAndroidSdk.localLayout(ubuntu))
        val view = SharedAndroidSdk.installFromStore(store, ubuntu)
        assertEquals(view, SharedAndroidSdk.localLayout(ubuntu))
        assertTrue(view.mounts.isEmpty())
        val aapt = File(view.hostRoot, "build-tools/36.0.0/aapt2")
        assertTrue(Files.isSymbolicLink(aapt.toPath()))
        assertTrue(aapt.canonicalFile.toPath().startsWith(ubuntu.toPath()))
        assertFalse(Files.readSymbolicLink(aapt.toPath()).isAbsolute)
        for (policy in LinuxExecPolicy.entries) {
            val bound = SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, policy, guestRoot = ubuntu)
            assertEquals(view, bound.sdk)
            assertTrue(bound.encodedMounts().isEmpty())
            assertTrue(bound.compatibleWith(policy, RuntimeLibc.GLIBC))
            bound.requireComponents(LinuxExecutorRequirements(sharedSdk = true))
        }
        assertNull(SharedAndroidSdk.localLayout(debian))
        release(store, SharedTool.ANDROID_PLATFORM_36, "r2", emptyList())
        assertEquals(view, SharedAndroidSdk.localLayout(ubuntu))
        val ndk = "ndk/28.2.13676358"
        release(store, SharedTool.ANDROID_NDK_28, "28.2.13676358-v1.0.0-build2-fixture",
            listOf("$ndk/ndk-build", "$ndk/build/cmake/android.toolchain.cmake"))
        val updated = SharedAndroidSdk.installFromStore(store, ubuntu)
        assertEquals("${updated.guestRoot}/$ndk", updated.guestNdkBuild)
        assertEquals("-DCMAKE_TOOLCHAIN_FILE=${updated.guestNdkBuild}/build/cmake/android.toolchain.cmake",
            updated.cmakeToolchainArgument())
        assertEquals(updated, SharedAndroidSdk.localLayout(ubuntu))
        assertNotEquals(view.hostRoot, updated.hostRoot)
        assertTrue(view.hostRoot.isDirectory)
        assertEquals(updated, SharedAndroidSdk.localLayout(ubuntu))
        assertTrue(store.deleteRecursively())
        assertTrue(aapt.canExecute())
        assertEquals(updated, SharedAndroidSdk.localLayout(ubuntu))
    }
}
