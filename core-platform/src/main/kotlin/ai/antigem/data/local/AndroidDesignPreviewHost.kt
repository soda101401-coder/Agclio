package ai.antigem.data.local

import android.content.Context
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.FileNotFoundException
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.util.UUID

/** Android's actual Compose preview renderer and its app-private temporary files.
 * Binder/UI layers receive preview bytes and metadata, not guest paths or commands. */
object AndroidDesignPreviewHost {
    private const val ARTIFACT_LIMIT = 4 * 1024 * 1024
    private const val COMMAND_SECONDS = 120L
    private const val RECEIPT_LIMIT = 2 * 1024 * 1024

    data class Rendered(val image: ByteArray, val componentTree: Any)
    private data class Owner(
        val context: Context,
        val runtime: RuntimeEnvironment,
        val bridge: RustLocalBridge.Session,
        val selected: AndroidRuntimeBinding,
        val stamp: JSONObject,
    ) {
        fun checkCurrent() {
            check(!AuthPreferences.isRemoteEndpoint() && LocalServerManager.activeRustHost() === bridge &&
                selected.matches(stamp)) { "Compose preview environment changed; reopen the preview" }
        }
    }

    suspend fun discover(context: Context, runtimeId: String, project: String, module: String): Any? {
        validateModule(module)
        return bound(context, runtimeId, project) { owner, cwd ->
            val result = owner.runtime.executeArgv(listOf("android", "preview", "list", module, "--format=json"), COMMAND_SECONDS, cwd,
                storageProfile = owner.stamp.getString("profile"), maxOutputBytes = RECEIPT_LIMIT)
            check(result.exitCode == 0) { result.output.takeLast(500) }
            JSONTokener(result.output).nextValue()
        }
    }

    suspend fun render(context: Context, runtimeId: String, project: String, module: String, fqn: String): Rendered {
        validateModule(module)
        require(fqn.isNotBlank() && fqn.length <= 1024 && fqn.none(Char::isISOControl))
        return bound(context, runtimeId, project) { owner, cwd ->
            val runtime = owner.runtime
            val temporary = runtime.temporaryPath.trimEnd('/')
            val root = checkNotNull(RuntimeEnvironments.guestHostFile(owner.context, runtime, temporary)).canonicalFile
            require(root.isDirectory) { "Compose preview temporary directory is unavailable" }
            val name = "agclio-design-" + UUID.randomUUID()
            val folder = "$temporary/$name"
            Files.newDirectoryStream(root.toPath()).use { opened ->
                val base = opened as? SecureDirectoryStream<Path>
                    ?: error("Compose preview temporary directory cannot be pinned")
                val mk = runtime.executeArgv(listOf("mkdir", "-m", "700", folder), 10, cwd,
                    storageProfile = owner.stamp.getString("profile"), maxOutputBytes = 4 * 1024)
                check(mk.exitCode == 0) { "Cannot create a private Compose preview directory" }
                val entry = Path.of(name)
                val stageKey = base.getFileAttributeView(entry, BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS).readAttributes().fileKey()
                check(stageKey != null) { "Compose preview staging directory identity is unavailable" }
                try {
                    // Pin the stage before starting the framework tool. Reads/removal
                    // remain relative to this directory, even if the child changes names.
                    base.newDirectoryStream(entry, LinkOption.NOFOLLOW_LINKS).use { stage ->
                        check(stage.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey() == stageKey)
                        val result = runtime.executeArgv(listOf("android", "preview", "render", module,
                            "--fqn=$fqn", "--component-tree", "--format=json", "--output=$folder"), COMMAND_SECONDS, cwd,
                storageProfile = owner.stamp.getString("profile"), maxOutputBytes = RECEIPT_LIMIT)
                        check(result.exitCode == 0) { result.output.takeLast(500) }
                        owner.checkCurrent()
                        val receipt = artifactReceipt(JSONTokener(result.output).nextValue())
                            ?: error("Renderer did not report preview artifacts")
                        val png = readArtifact(stage, artifactPath(receipt.first, folder))
                        val rawTree = readArtifact(stage, artifactPath(receipt.second, folder))
                        val nodes = JSONTokener(rawTree.toString(Charsets.UTF_8)).nextValue()
                        require(nodes is JSONObject || nodes is JSONArray)
                        Rendered(png, nodes)
                    }
                } finally {
                    withContext(NonCancellable) {
                        // Clean only this generated stage, never chase a renderer symlink.
                        runCatching {
                            val current = base.getFileAttributeView(entry, BasicFileAttributeView::class.java,
                                LinkOption.NOFOLLOW_LINKS).readAttributes()
                            if (current.isDirectory && current.fileKey() == stageKey) removeStage(base, entry, stageKey)
                        }
                    }
                }
            }
        }
    }

    private suspend fun <T> bound(context: Context, runtimeId: String, project: String,
        action: suspend (Owner, String) -> T): T {
        val app = context.applicationContext
        val runtime = RuntimeEnvironments.current(app)
        check(!AuthPreferences.isRemoteEndpoint() && runtime.id == runtimeId && runtime.isInstalled) {
            "Compose preview needs the conversation's installed local runtime"
        }
        require(project.isNotBlank() && project.none(Char::isISOControl)) { "Invalid preview workspace" }
        val bridge = checkNotNull(LocalServerManager.activeRustHost()) { "Compose preview has no active Rust host" }
        val selected = AndroidRuntimeBinding(app, bridge.generation)
        val owner = Owner(app, runtime, bridge, selected, selected.observe())
        return RuntimeEnvironments.withUse(runtime) {
            owner.checkCurrent()
            val cwd = RuntimeEnvironments.projectPathForRuntime(app, runtime, project)
            action(owner, cwd).also { owner.checkCurrent() }
        }
    }

    private fun validateModule(module: String) =
        require(module.startsWith(":") && module.length <= 256 && module.none { it.isWhitespace() || it.isISOControl() })

    internal fun artifactReceipt(value: Any?): Pair<String, String>? {
        val queue = java.util.ArrayDeque<Any>()
        value?.let(queue::addLast)
        repeat(20_000) {
            val item = queue.pollFirst() ?: return null
            when (item) {
                is JSONObject -> {
                    val image = item.opt("imagePath")
                    val tree = item.opt("componentTreePath")
                    if (image is String && image.isNotBlank() && tree is String && tree.isNotBlank()) return image to tree
                    for (key in item.keys()) {
                        if (queue.size >= 20_000) break
                        item.opt(key)?.let(queue::addLast)
                    }
                }
                is JSONArray -> for (index in 0 until minOf(item.length(), 20_000 - queue.size)) {
                    item.opt(index)?.let(queue::addLast)
                }
            }
        }
        return null
    }

    internal fun artifactPath(path: String, folder: String): List<String> {
        val relative = if (path.startsWith('/')) {
            require(path.startsWith("$folder/")) { "Preview artifact escaped its staging directory" }
            path.removePrefix("$folder/")
        } else path
        return relative.split('/').also { parts ->
            require(parts.size in 1..32 && parts.all { value ->
                value.isNotEmpty() && value != "." && value != ".." && value.none(Char::isISOControl)
            }) { "Invalid Compose preview artifact path" }
        }
    }

    internal fun readArtifact(dir: SecureDirectoryStream<Path>, parts: List<String>): ByteArray {
        val name = Path.of(parts.first())
        if (parts.size != 1) return dir.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS).use {
            readArtifact(it, parts.drop(1))
        }
        val metadata = dir.getFileAttributeView(name, BasicFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS).readAttributes()
        if (!metadata.isRegularFile) throw FileNotFoundException("Preview artifact is not a regular file")
        require(metadata.size() <= ARTIFACT_LIMIT)
        return dir.newByteChannel(name, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)).use { channel ->
            Channels.newInputStream(channel).readNBytes(ARTIFACT_LIMIT + 1).also { require(it.size <= ARTIFACT_LIMIT) }
        }
    }

    internal fun removeStage(base: SecureDirectoryStream<Path>, name: Path, expectedKey: Any? = null, depth: Int = 0) {
        require(depth <= 32) { "Compose preview stage cleanup exceeds directory depth limit" }
        val attr = base.getFileAttributeView(name, BasicFileAttributeView::class.java,
            LinkOption.NOFOLLOW_LINKS).readAttributes()
        if (expectedKey != null && attr.fileKey() != expectedKey) return
        if (!attr.isDirectory) { base.deleteFile(name); return }
        base.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS).use { dir ->
            if (dir.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes().fileKey() != attr.fileKey()) return
            for (child in dir) removeStage(dir, child.fileName, depth = depth + 1)
        }
        if (base.getFileAttributeView(name, BasicFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS).readAttributes().fileKey() == attr.fileKey()) base.deleteDirectory(name)
    }
}
