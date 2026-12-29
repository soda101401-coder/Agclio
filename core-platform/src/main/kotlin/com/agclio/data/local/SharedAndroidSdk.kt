package com.agclio.data.local

import com.agclio.domain.util.sha256Hex
import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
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
        val store = SharedTools.root(context)
        val snapshot = selection(store)
        SdkStatus(assembled = root?.let { localLayout(it, store) } != null, missing = snapshot.missing)
    }

    /** Zero-copy import: link SDK view directly to the shared read-only component store and remove legacy copies. */
    internal fun installFromStore(store: File, guestRoot: File): Layout {
        val storeCanon = store.canonicalFile
        val snapshot = selection(storeCanon)
        require(snapshot.missing.isEmpty()) { "Missing SDK components: " + snapshot.missing.joinToString { it.title } }
        val root = guestRoot.canonicalFile
        val local = File(root, GUEST_STORE.removePrefix("/"))
        require(local.canonicalFile == local.absoluteFile)
        Files.createDirectories(local.toPath())
        val view = compose(local, storeCanon, snapshot.releases)
        val parent = view.hostRoot.parentFile!!
        val stage = Files.createTempFile(parent.toPath(), ".sdk-selected-", ".tmp")
        try {
            Files.write(stage, view.hostRoot.name.toByteArray(Charsets.UTF_8))
            Files.move(stage, File(parent, "selected").toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(stage) }
        // Reclaim legacy physical SDK copies and stale view directories in the guest rootfs.
        local.listFiles().orEmpty().forEach { entry ->
            if (entry.name != ".sdk-views" && !Files.isSymbolicLink(entry.toPath()) && entry.isDirectory) {
                entry.deleteRecursively()
            }
        }
        parent.listFiles().orEmpty().forEach { entry ->
            if (entry.name != "selected" && entry.name != view.hostRoot.name &&
                !entry.name.startsWith(".") && !Files.isSymbolicLink(entry.toPath()) && entry.isDirectory
            ) {
                entry.deleteRecursively()
            }
        }
        return view
    }

    /** Removes a single SDK component (and stale symlink views) from a guest container. */
    internal fun removeComponent(guestRoot: File, tool: SharedTool) = synchronized(lock) {
        val root = guestRoot.canonicalFile
        val local = File(root, GUEST_STORE.removePrefix("/"))
        if (!local.exists() || Files.isSymbolicLink(local.toPath())) return@synchronized
        val localCanon = local.canonicalFile
        if (!localCanon.toPath().startsWith(root.toPath())) return@synchronized
        var complete = true
        val compDir = File(localCanon, tool.id)
        if (compDir.exists() && !Files.isSymbolicLink(compDir.toPath()) &&
            compDir.canonicalFile.parentFile == localCanon
        ) {
            if (!compDir.canonicalFile.deleteRecursively()) complete = false
        }
        val viewsDir = File(localCanon, ".sdk-views")
        if (viewsDir.exists() && !Files.isSymbolicLink(viewsDir.toPath()) &&
            viewsDir.canonicalFile.parentFile == localCanon
        ) {
            if (!viewsDir.canonicalFile.deleteRecursively()) complete = false
        }
        if (localCanon.list().orEmpty().isEmpty()) {
            localCanon.delete()
        }
        check(complete) { "SDK component removal incomplete" }
    }

    private fun resolveViewTarget(view: File, relative: String, storeRoot: File?): File? {
        val entry = File(view, relative)
        val path = entry.toPath()
        if (Files.isSymbolicLink(path)) {
            val link = Files.readSymbolicLink(path).toString()
            val prefix = "${SharedTools.STORE_GUEST_ROOT}/"
            if (link.startsWith(prefix)) {
                val storeCanon = storeRoot?.canonicalFile ?: return null
                val rel = link.removePrefix(prefix)
                if (rel.isEmpty() || rel.startsWith("/") || rel.split('/').contains("..")) return null
                val backed = File(storeCanon, rel)
                return backed.takeIf { it.canonicalFile == it.absoluteFile && it.toPath().startsWith(storeCanon.toPath()) }
            }
        }
        return entry.takeIf { it.exists() }
    }

    /** No store access or layout creation on the normal launch path. */
    internal fun localLayout(guestRoot: File, storeRoot: File? = null): Layout? = runCatching {
        val local = File(guestRoot.canonicalFile, GUEST_STORE.removePrefix("/"))
        val parent = File(local, ".sdk-views")
        val marker = File(parent, "selected")
        if (parent.canonicalFile != parent.absoluteFile ||
            !Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS) || marker.length() != 64L)
            return@runCatching null
        val key = marker.readText().takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: return@runCatching null
        val view = File(parent, key)
        if (view.canonicalFile != view.absoluteFile || !view.isDirectory) return@runCatching null
        val aapt = resolveViewTarget(view, "build-tools/$BUILD_VERSION/aapt2", storeRoot)
        if (aapt == null || !aapt.canExecute()) return@runCatching null
        val path = "$GUEST_STORE/.sdk-views/$key"
        val ndkBuild = resolveViewTarget(view, "ndk/$NDK_VERSION", storeRoot)?.isDirectory == true
        val ndk = if (ndkBuild) "$path/ndk/$NDK_VERSION"
            else if (resolveViewTarget(view, "ndk-compiler/$NDK_VERSION", storeRoot)?.isDirectory == true) "$path/ndk-compiler/$NDK_VERSION" else null
        val mounts = if (storeRoot != null && storeRoot.isDirectory) {
            listOf(SharedTools.Mount(storeRoot.canonicalFile.absolutePath, SharedTools.STORE_GUEST_ROOT, pathEntry = ""))
        } else emptyList()
        Layout(view, path, mounts, ndk, ndk.takeIf { ndkBuild })
    }.getOrNull()

    private fun compose(root: File, storeRoot: File, releases: Map<SharedTool, File>): Layout = synchronized(lock) {
        val store = File(checkNotNull(root.parentFile).canonicalFile, root.name)
        require(Files.isDirectory(store.toPath(), NOFOLLOW_LINKS) && store.canonicalFile == store.absoluteFile)
        val identity = releases.entries.sortedBy { it.key.id }
            .joinToString("\n", prefix = "sdk-layout-v3-ro\n") { (tool, release) -> "${tool.id}:${release.name}" }
        val key = sha256Hex(identity)
        val parent = File(store, ".sdk-views")
        Files.createDirectories(parent.toPath())
        require(parent.canonicalFile == parent.absoluteFile && Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS))
        val view = File(parent, key)
        val links = linkedMapOf<String, File>()
        fun link(tool: SharedTool, relative: String, destination: String) {
            val source = File(releases.getValue(tool), relative)
            require(source.canonicalFile == source.absoluteFile &&
                source.toPath().startsWith(storeRoot.toPath()) &&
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

        // Guest-absolute links resolve through the single read-only /opt/agclio/components bind mount.
        fun guestStoreTarget(source: File): Path {
            val rel = source.canonicalFile.relativeTo(storeRoot).invariantSeparatorsPath
            return java.nio.file.Paths.get("${SharedTools.STORE_GUEST_ROOT}/$rel")
        }

        if (!Files.exists(view.toPath(), NOFOLLOW_LINKS)) {
            val stage = Files.createTempDirectory(parent.toPath(), ".sdk-stage-")
            try {
                links.forEach { (destination, source) ->
                    val target = stage.resolve(destination)
                    Files.createDirectories(target.parent)
                    Files.createSymbolicLink(target, guestStoreTarget(source))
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
                Files.readSymbolicLink(target) == guestStoreTarget(source)) { "SDK view link mismatch: $destination" }
        }
        fun guest(file: File): String = "$GUEST_STORE/${file.relativeTo(store).invariantSeparatorsPath}"
        val ndkPath = if (ndkRelease == null) null else
            "${guest(view)}/${if (ndkBuild) "ndk" else "ndk-compiler"}/$NDK_VERSION"
        val mounts = listOf(SharedTools.Mount(storeRoot.absolutePath, SharedTools.STORE_GUEST_ROOT, pathEntry = ""))
        Layout(view, guest(view), mounts, ndkPath, ndkPath.takeIf { ndkBuild })
    }
}
