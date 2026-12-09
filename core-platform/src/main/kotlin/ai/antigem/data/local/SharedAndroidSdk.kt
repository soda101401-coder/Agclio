package ai.antigem.data.local

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Comparator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Guest-owned SDK releases and immutable local directory views. */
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

    suspend fun prepare(context: Context, runtimeId: String): SdkStatus = withContext(Dispatchers.IO) {
        val runtime = RuntimeEnvironments.byId(context, runtimeId) as? RuntimeEnvironment.IndependentLinux
        val root = runtime?.let { LinuxEnvironmentManager.rootfs(context, it.distro) }
        val snapshot = selection(SharedTools.root(context))
        SdkStatus(assembled = root?.let(::localLayout) != null, missing = snapshot.missing)
    }

    /** Import once, then use the selected local view with either Linux executor. */
    internal fun installFromStore(store: File, guestRoot: File): Layout {
        val snapshot = selection(store)
        require(snapshot.missing.isEmpty()) { "Missing SDK components: " + snapshot.missing.joinToString { it.title } }
        val root = guestRoot.canonicalFile
        val local = File(root, GUEST_STORE.removePrefix("/"))
        require(local.canonicalFile == local.absoluteFile)
        Files.createDirectories(local.toPath())
        val releases = snapshot.releases.mapValues { (tool, source) ->
            val target = File(local, source.relativeTo(store.canonicalFile).invariantSeparatorsPath)
            ManagedCliProjection.materializeRelease(root, source, target, tool.entryPath, sdkData = tool.sdkData)
            target
        }
        val view = compose(local, releases)
        val parent = view.hostRoot.parentFile!!
        val stage = Files.createTempFile(parent.toPath(), ".sdk-selected-", ".tmp")
        try {
            Files.write(stage, view.hostRoot.name.toByteArray(Charsets.UTF_8))
            Files.move(stage, File(parent, "selected").toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(stage) }
        return view
    }

    /** Removes a single SDK component (and stale symlink views) from a guest container. */
    internal fun removeComponent(guestRoot: File, tool: SharedTool) = synchronized(lock) {
        val root = guestRoot.canonicalFile
        val local = File(root, GUEST_STORE.removePrefix("/"))
        if (!local.exists() || Files.isSymbolicLink(local.toPath())) return@synchronized
        val localCanon = local.canonicalFile
        if (!localCanon.toPath().startsWith(root.toPath())) return@synchronized
        val compDir = File(localCanon, tool.id)
        if (compDir.exists() && !Files.isSymbolicLink(compDir.toPath()) &&
            compDir.canonicalFile.parentFile == localCanon
        ) {
            compDir.canonicalFile.deleteRecursively()
        }
        val viewsDir = File(localCanon, ".sdk-views")
        if (viewsDir.exists() && !Files.isSymbolicLink(viewsDir.toPath()) &&
            viewsDir.canonicalFile.parentFile == localCanon
        ) {
            viewsDir.canonicalFile.deleteRecursively()
        }
        if (localCanon.list().orEmpty().isEmpty()) {
            localCanon.delete()
        }
    }

    /** No store access or layout creation on the normal launch path. */
    internal fun localLayout(guestRoot: File): Layout? = runCatching {
        val local = File(guestRoot.canonicalFile, GUEST_STORE.removePrefix("/"))
        val parent = File(local, ".sdk-views")
        val marker = File(parent, "selected")
        if (parent.canonicalFile != parent.absoluteFile ||
            !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.length() != 64L)
            return@runCatching null
        val key = marker.readText().takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: return@runCatching null
        val view = File(parent, key)
        if (view.canonicalFile != view.absoluteFile || !view.isDirectory) return@runCatching null
        val path = "$GUEST_STORE/.sdk-views/$key"
        val ndkBuild = File(view, "ndk/$NDK_VERSION").isDirectory
        val ndk = if (ndkBuild) "$path/ndk/$NDK_VERSION"
            else if (File(view, "ndk-compiler/$NDK_VERSION").isDirectory) "$path/ndk-compiler/$NDK_VERSION" else null
        Layout(view, path, emptyList(), ndk, ndk.takeIf { ndkBuild })
    }.getOrNull()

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
        val ndkPath = if (ndkRelease == null) null else
            "${guest(view)}/${if (ndkBuild) "ndk" else "ndk-compiler"}/$NDK_VERSION"
        Layout(view, guest(view), emptyList(), ndkPath, ndkPath.takeIf { ndkBuild })
    }
}
