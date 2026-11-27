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

    @Test fun viewUsesRelativeLinksAndImmutableVersions() {
        val store = File(temp.root, "components")
        val native = listOf("bin/aapt2", "bin/aidl", "bin/zipalign", "bin/split-select")
        release(store, SharedTool.ANDROID_BUILD_TOOLS, "platform-tools-37.0.0", native)
        release(store, SharedTool.ANDROID_JAVA_TOOLS, "v36", listOf(
            "build-tools/36.0.0/d8", "build-tools/36.0.0/apksigner",
            "build-tools/36.0.0/lib/apksigner.jar", "build-tools/36.0.0/core-lambda-stubs.jar",
            "build-tools/36.0.0/source.properties"))
        val oldPlatform = release(store, SharedTool.ANDROID_PLATFORM_36, "r1", emptyList())
        assertNull(SharedAndroidSdk.layout(store))
        val build = release(store, SharedTool.ANDROID_BUILD_TOOLS, "platform-tools-36.0.0", native)
        val view = checkNotNull(SharedAndroidSdk.layout(store))
        val aapt = File(view.hostRoot, "build-tools/36.0.0/aapt2")
        assertTrue(Files.isSymbolicLink(aapt.toPath()))
        assertFalse(Files.readSymbolicLink(aapt.toPath()).isAbsolute)
        assertEquals(File(build, "bin/aapt2"), aapt.canonicalFile)
        assertEquals(File(oldPlatform, "platforms/android-36/android.jar"),
            File(view.hostRoot, "platforms/android-36/android.jar").canonicalFile)
        assertEquals(4, view.mounts.size)
        assertEquals(listOf("-Pandroid.aapt2FromMavenOverride=${view.guestRoot}/build-tools/36.0.0/aapt2"),
            view.gradleArguments())
        assertNull(view.cmakeToolchainArgument())
        val bound = SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, LinuxExecPolicy.DEFAULT)
        assertEquals(view, bound.sdk)
        assertTrue(bound.path("/usr/bin").split(":").contains("${view.guestRoot}/build-tools/36.0.0"))
        for (mount in view.mounts) {
            assertTrue(bound.encodedMounts().lines().contains("${mount.source}:${mount.guest}"))
        }
        assertNull(SharedTools.binding(store, LinuxTerminalRuntime.ALPINE, LinuxExecPolicy.DEFAULT).sdk)
        assertNull(SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, LinuxExecPolicy.KERNEL_EXEC).sdk)
        val next = release(store, SharedTool.ANDROID_PLATFORM_36, "r2", emptyList())
        val updated = checkNotNull(SharedAndroidSdk.layout(store))
        assertNotEquals(view.hostRoot, updated.hostRoot)
        assertEquals(File(next, "platforms/android-36/android.jar"),
            File(updated.hostRoot, "platforms/android-36/android.jar").canonicalFile)
        assertEquals(File(oldPlatform, "platforms/android-36/android.jar"),
            File(view.hostRoot, "platforms/android-36/android.jar").canonicalFile)
        assertEquals(view, bound.sdk)
        assertEquals(updated, SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, LinuxExecPolicy.DEFAULT).sdk)
        SharedTools.selectRelease(store, SharedTool.ANDROID_PLATFORM_36, null)
        assertNull(SharedTools.binding(store, LinuxTerminalRuntime.UBUNTU, LinuxExecPolicy.DEFAULT).sdk)
        SharedTools.selectRelease(store, SharedTool.ANDROID_PLATFORM_36, "r2")
        val ndkRoot = "ndk/28.2.13676358"
        release(store, SharedTool.ANDROID_NDK_28, "28.2.13676358-v1.0.0-build2-fixture",
            listOf("$ndkRoot/ndk-build", "$ndkRoot/build/cmake/android.toolchain.cmake"))
        val nativeView = checkNotNull(SharedAndroidSdk.layout(store))
        assertEquals("${nativeView.guestRoot}/$ndkRoot", nativeView.guestNdkBuild)
        assertEquals("-DCMAKE_TOOLCHAIN_FILE=${nativeView.guestNdkBuild}/build/cmake/android.toolchain.cmake",
            nativeView.cmakeToolchainArgument())
    }
}
