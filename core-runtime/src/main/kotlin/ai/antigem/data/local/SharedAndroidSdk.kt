package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Comparator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Versioned SDK directory view; no copied payloads. A runtime consumer must
 * apply the entire mount snapshot and set ANDROID_HOME to guestRoot.
 */
object SharedAndroidSdk {
    private const val BUILD_VERSION = "36.0.0"
    private const val BUILD_TAG = "platform-tools-36.0.0"
    private const val NDK_VERSION = "28.2.13676358"
    private const val GUEST_STORE = "/opt/agclio/sdk-components"
    private val lock = Any()

    data class SdkStatus(val assembled: Boolean = false, val missing: List<SharedTool> = emptyList(),
        val error: String? = null)

    internal data class Layout(
        val hostRoot: File,
        val guestRoot: String,
        val mounts: List<SharedTools.Mount>,
        val guestNdkCompiler: String?,
        val guestNdkBuild: String?
    ) {
        // Apply these only to an explicit build command, not global settings.
        fun gradleArguments(): List<String> =
            listOf("-Pandroid.aapt2FromMavenOverride=$guestRoot/build-tools/36.0.0/aapt2")

        fun cmakeToolchainArgument(): String? =
            guestNdkBuild?.let { "-DCMAKE_TOOLCHAIN_FILE=$it/build/cmake/android.toolchain.cmake" }
    }

    private data class Selection(val releases: Map<SharedTool, File>, val missing: List<SharedTool>)

    private fun selection(root: File, active: Map<SharedTool, File>? = null): Selection {
        val tools = listOf(SharedTool.ANDROID_BUILD_TOOLS, SharedTool.ANDROID_JAVA_TOOLS,
            SharedTool.ANDROID_PLATFORM_36, SharedTool.ANDROID_PLATFORM_37_1, SharedTool.ANDROID_NDK_28)
        val releases = tools.mapNotNull { tool ->
            (if (active == null) SharedTools.activeRelease(root, tool) else active[tool])?.let { tool to it }
        }.toMap().toMutableMap()
        if (releases[SharedTool.ANDROID_BUILD_TOOLS]?.name != BUILD_TAG) {
            releases.remove(SharedTool.ANDROID_BUILD_TOOLS)
        }
        val missing = listOf(SharedTool.ANDROID_BUILD_TOOLS, SharedTool.ANDROID_JAVA_TOOLS)
            .filterNot(releases::containsKey).toMutableList()
        if (SharedTool.ANDROID_PLATFORM_36 !in releases && SharedTool.ANDROID_PLATFORM_37_1 !in releases) {
            missing.add(SharedTool.ANDROID_PLATFORM_36)
        }
        return Selection(releases, missing)
    }

    suspend fun prepare(context: Context): SdkStatus = withContext(Dispatchers.IO) {
        val store = SharedTools.root(context)
        val snapshot = selection(store)
        if (snapshot.missing.isNotEmpty()) return@withContext SdkStatus(missing = snapshot.missing)
        try {
            compose(store, snapshot.releases)
            SdkStatus(assembled = true)
        } catch (error: IOException) {
            SdkStatus(error = error.message.orEmpty())
        } catch (error: IllegalArgumentException) {
            SdkStatus(error = error.message.orEmpty())
        }
    }

    /** Inventory-only readiness; layout validation/materialization remains in layout(). */
    internal fun missingForLayout(root: File, active: Map<SharedTool, File>): List<SharedTool> =
        selection(root, active).missing

    // Runtime handoff: resolve one immutable selection for the entire session.
    internal fun layout(root: File, active: Map<SharedTool, File>? = null): Layout? {
        val snapshot = selection(root, active)
        return if (snapshot.missing.isEmpty()) compose(root, snapshot.releases) else null
    }

    private fun compose(root: File, releases: Map<SharedTool, File>): Layout = synchronized(lock) {
        val store = File(checkNotNull(root.parentFile).canonicalFile, root.name)
        require(Files.isDirectory(store.toPath(), NOFOLLOW_LINKS) && store.canonicalFile == store.absoluteFile)
        val identity = releases.entries.sortedBy { it.key.id }
            .joinToString("\n", prefix = "sdk-layout-v2\n") { (tool, release) -> "${tool.id}:${release.name}" }
        val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val parent = File(store, ".sdk-views")
        Files.createDirectories(parent.toPath())
        require(parent.canonicalFile == parent.absoluteFile && Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS))
        val view = File(parent, key)
        val links = linkedMapOf<String, File>()
        fun link(tool: SharedTool, relative: String, destination: String) {
            val source = File(releases.getValue(tool), relative)
            require(source.canonicalFile == source.absoluteFile &&
                (Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS) ||
                    Files.isDirectory(source.toPath(), NOFOLLOW_LINKS))) { "Missing SDK resource: ${tool.id}/$relative" }
            require(links.put(destination, source) == null)
        }
        val build = "build-tools/$BUILD_VERSION"
        for (command in listOf("aapt2", "aidl", "zipalign", "split-select")) {
            link(SharedTool.ANDROID_BUILD_TOOLS, "bin/$command", "$build/$command")
        }
        for (file in listOf("d8", "apksigner", "lib", "core-lambda-stubs.jar", "source.properties")) {
            link(SharedTool.ANDROID_JAVA_TOOLS, "$build/$file", "$build/$file")
        }
        if (SharedTool.ANDROID_PLATFORM_36 in releases) {
            link(SharedTool.ANDROID_PLATFORM_36, "platforms/android-36", "platforms/android-36")
        }
        if (SharedTool.ANDROID_PLATFORM_37_1 in releases) {
            link(SharedTool.ANDROID_PLATFORM_37_1, "platforms/android-37.1", "platforms/android-37.1")
        }
        val ndkRelease = releases[SharedTool.ANDROID_NDK_28]
        val ndkBuild = ndkRelease?.name?.startsWith("$NDK_VERSION-v1.0.0-build2-") == true
        if (ndkRelease != null) {
            val destination = if (ndkBuild) "ndk/$NDK_VERSION" else "ndk-compiler/$NDK_VERSION"
            if (ndkBuild) {
                require(File(ndkRelease, "ndk/$NDK_VERSION/ndk-build").canExecute())
                require(File(ndkRelease, "ndk/$NDK_VERSION/build/cmake/android.toolchain.cmake").isFile)
            }
            link(SharedTool.ANDROID_NDK_28, "ndk/$NDK_VERSION", destination)
        }

        // Relative links preserve the same positions on host and guest.
        fun relativeTarget(destination: String, source: File): Path =
            File(view, destination).toPath().parent.relativize(source.toPath())

        if (!Files.exists(view.toPath(), NOFOLLOW_LINKS)) {
            val stage = Files.createTempDirectory(parent.toPath(), ".sdk-stage-")
            try {
                links.forEach { (destination, source) ->
                    val target = stage.resolve(destination)
                    Files.createDirectories(target.parent)
                    Files.createSymbolicLink(target, relativeTarget(destination, source))
                }
                Files.move(stage, view.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } finally {
                if (Files.exists(stage, NOFOLLOW_LINKS)) {
                    Files.walk(stage).use { entries ->
                        entries.sorted(Comparator.reverseOrder<Path>()).forEach { Files.deleteIfExists(it) }
                    }
                }
            }
        }
        require(view.canonicalFile == view.absoluteFile && Files.isDirectory(view.toPath(), NOFOLLOW_LINKS))
        for ((destination, source) in links) {
            val target = File(view, destination).toPath()
            require(Files.isSymbolicLink(target) &&
                Files.readSymbolicLink(target) == relativeTarget(destination, source) &&
                target.toFile().canonicalFile == source) { "SDK view link mismatch: $destination" }
        }
        fun guest(file: File): String = "$GUEST_STORE/${file.relativeTo(store).invariantSeparatorsPath}"
        val mounts = (releases.values + view).map { file ->
            require(':' !in file.path && '\n' !in file.path)
            SharedTools.Mount(file.absolutePath, guest(file))
        }
        val ndkPath = if (ndkRelease == null) null else
            "${guest(view)}/${if (ndkBuild) "ndk" else "ndk-compiler"}/$NDK_VERSION"
        Layout(view, guest(view), mounts, ndkPath, ndkPath.takeIf { ndkBuild })
    }
}
