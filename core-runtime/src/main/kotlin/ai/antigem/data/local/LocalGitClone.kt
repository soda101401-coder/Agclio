package ai.antigem.data.local

import android.content.Context
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import kotlin.coroutines.coroutineContext

/** App-owned clone job; selected local Git runs through the existing Rust
 * stdio supervisor. The public file service publishes the completed checkout. */
object LocalGitClone {
    fun available(context: Context): Boolean =
        !AuthPreferences.isRemoteEndpoint() && RustPublicServices.managesLocal(context)

    suspend fun run(context: Context, url: String, requestedName: String,
        onLine: suspend (String) -> Unit): LocalCommandResult = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        var stage: Path? = null
        try {
            check(available(context)) { "Local Rust Git runtime is unavailable" }
            val uri = URI(url.trim())
            require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null) { "Use an HTTPS repository URL without embedded credentials" }
            val name = requestedName.trim().ifBlank { uri.path.trimEnd('/').substringAfterLast('/').removeSuffix(".git") }
            require(name.matches(Regex("[A-Za-z0-9._-]+")) && name != "." && name != ".." && name.length <= 240) {
                "Invalid repository folder name"
            }
            val runtime = RuntimeEnvironments.current(context)
            val connection = RustPublicServices.gitConnectionScope()
            check(runtime.isInstalled && runtime.supportsStdio)
            val root = LocalEnvironmentManager.getProjectsDir(context).canonicalFile
            check(root.isDirectory && root == File(context.filesDir.canonicalFile, "home/projects")) {
                "Shared project directory is unavailable"
            }
            val destination = File(root, name)
            check(!Files.exists(destination.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) { "Destination already exists" }
            val temporary = Files.createTempDirectory(root.toPath(), ".agclio-clone-")
            stage = temporary
            val checkout = temporary.resolve(name).toFile()
            val guest = RuntimeEnvironments.projectPathForRuntime(context, runtime, checkout.absolutePath)
            val mapped = when (runtime) {
                is RuntimeEnvironment.Termux -> File(guest).canonicalFile == checkout.canonicalFile &&
                    checkout.canonicalFile.toPath().startsWith(root.toPath())
                else -> guest.startsWith(runtime.projectsPath.trimEnd('/') + "/")
            }
            check(mapped) { "Runtime project mapping is unavailable" }
            val git = runtime.resolveExecutable("git", runtime.homePath)
            val result = runtime.executeArgvLive(
                listOf(git, "-c", "protocol.file.allow=never", "-c", "protocol.ext.allow=never",
                    "clone", "--progress", "--", uri.toASCIIString(), guest),
                runtime.homePath, mapOf("GIT_TERMINAL_PROMPT" to "0"), onLine)
            if (result.exitCode != 0) return@withContext result
            coroutineContext.ensureActive()
            check(available(context) && RustPublicServices.gitConnectionScope() == connection &&
                RuntimeEnvironments.current(context).identity == runtime.identity) {
                "Runtime changed during clone"
            }
            // Use the existing no-replacement rename operation across directories.
            val host = LocalServerManager.ensureRustHost(context)
            check(RustPublicServices.gitConnectionScope() == connection) { "Runtime changed before clone publication" }
            val response = host.call("/api/fs/transfer", JSONObject()
                .put("sources", JSONArray(listOf(checkout.absolutePath)))
                .put("targetDir", root.absolutePath).put("move", true).put("conflict", "skip"))
            val item = response.getJSONArray("results").getJSONObject(0)
            check(response.optBoolean("success") && response.optInt("failed") == 0 &&
                item.optString("error").isBlank() && !item.optBoolean("skipped") && item.optString("target") == destination.absolutePath &&
                destination.isDirectory && !checkout.exists()) {
                "Destination already exists"
            }
            onLine("ANTIGEM_CLONED_PATH=" + destination.absolutePath)
            LocalCommandResult(0, result.output, elapsedRuntimeMillis(started))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val message = failure.message ?: "Git clone failed"
            onLine("Error: $message")
            LocalCommandResult(1, message, elapsedRuntimeMillis(started))
        } finally {
            // Never follow a repository-provided symbolic link during cleanup.
            stage?.let { path ->
                runCatching {
                    Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            Files.deleteIfExists(file)
                            return FileVisitResult.CONTINUE
                        }
                        override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                            if (exc != null) throw exc
                            Files.deleteIfExists(dir)
                            return FileVisitResult.CONTINUE
                        }
                    })
                }
            }
        }
    }
}
