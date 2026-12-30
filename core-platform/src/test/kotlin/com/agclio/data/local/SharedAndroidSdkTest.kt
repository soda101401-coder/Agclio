package com.agclio.data.local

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

    @Test fun sdkImportUsesZeroCopyReadOnlyStoreLinksAndPreservesPinnedViews() {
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
        // A legacy component may still be referenced by an active build.
        val legacyCopy = File(ubuntu, "opt/agclio/sdk-components/android-platform-36/linux-arm64/r1/dummy").apply {
            parentFile!!.mkdirs()
            writeText("legacy-copy")
        }
        assertNull(SharedAndroidSdk.localLayout(ubuntu, store))
        val view = SharedAndroidSdk.installFromStore(store, ubuntu)
        assertEquals(view, SharedAndroidSdk.localLayout(ubuntu, store))
        assertEquals(listOf(SharedTools.Mount(store.canonicalFile.absolutePath, SharedTools.STORE_GUEST_ROOT, pathEntry = "")), view.mounts)
        assertTrue(legacyCopy.exists())
        val aapt = File(view.hostRoot, "build-tools/36.0.0/aapt2")
        assertTrue(Files.isSymbolicLink(aapt.toPath()))
        assertEquals(
            "${SharedTools.STORE_GUEST_ROOT}/android-build-tools/linux-arm64/platform-tools-36.0.0/bin/aapt2",
            Files.readSymbolicLink(aapt.toPath()).toString(),
        )
        for (policy in LinuxExecPolicy.entries) {
            val bound = SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, policy, guestRoot = ubuntu)
            assertEquals(view, bound.sdk)
            assertEquals(1, bound.mounts.size)
            assertTrue(bound.compatibleWith(policy, RuntimeLibc.GLIBC))
            bound.requireComponents(LinuxExecutorRequirements(sharedSdk = true))
        }
        assertNull(SharedAndroidSdk.localLayout(debian, store))
        val ndk = "ndk/28.2.13676358"
        release(store, SharedTool.ANDROID_NDK_28, "28.2.13676358-v1.0.0-build2-fixture",
            listOf("$ndk/ndk-build", "$ndk/build/cmake/android.toolchain.cmake"))
        val updated = SharedAndroidSdk.installFromStore(store, ubuntu)
        assertEquals("${updated.guestRoot}/$ndk", updated.guestNdkBuild)
        assertEquals("-DCMAKE_TOOLCHAIN_FILE=${updated.guestNdkBuild}/build/cmake/android.toolchain.cmake",
            updated.cmakeToolchainArgument())
        assertEquals(updated, SharedAndroidSdk.localLayout(ubuntu, store))
        assertNotEquals(view.hostRoot, updated.hostRoot)
        // A running process retains its earlier ANDROID_HOME and NDK paths.
        assertTrue(view.hostRoot.isDirectory)
        assertTrue(Files.isSymbolicLink(File(view.hostRoot, "build-tools/36.0.0/aapt2").toPath()))
        assertEquals(updated, SharedAndroidSdk.localLayout(ubuntu, store))
        // Removing store invalidates zero-copy layout resolution.
        assertTrue(store.deleteRecursively())
        assertNull(SharedAndroidSdk.localLayout(ubuntu, store))
    }
}
