package ai.antigem.data.local

import android.content.Context
import android.system.Os
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Only the Android owner of a staged plugin can grant a short-lived import.
 * Rust receives a token, never an arbitrary local path. Cleanup waits for the
 * actual platform invocation even if its HTTP client disconnects. */
object AgyNativePluginImportScope {
    private data class Entry(
        val runtime: RuntimeEnvironmentIdentity,
        val profile: String,
        val generation: String,
        val path: String,
        val physical: File,
        val identity: Pair<Long, Long>,
        val feedback: Boolean,
        val mutex: Mutex = Mutex(),
    )
    private val entries = ConcurrentHashMap<String, Entry>()
    private val stageName = Regex("[a-f0-9]{32}/[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")

    private fun directoryIdentity(file: File): Pair<Long, Long> {
        check(file.absoluteFile == file.canonicalFile && Files.isDirectory(file.toPath(), NOFOLLOW_LINKS))
        return Os.lstat(file.path).let { it.st_dev to it.st_ino }
    }

    private fun verifyFeedback(file: File) {
        val expected = AgyNativeFeedbackLease.pluginFiles()
        check(file.list()?.toSet() == expected.keys)
        expected.forEach { (name, text) ->
            val source = File(file,name)
            check(Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS) &&
                source.length() == text.toByteArray(Charsets.UTF_8).size.toLong() &&
                source.readText() == text)
        }
    }

    suspend fun <T> register(
        context: Context, runtime: RuntimeEnvironment, profile: String,
        path: String, feedback: Boolean, operation: suspend (String) -> T,
    ): T {
        val app = context.applicationContext
        check(RuntimeEnvironments.current(app).identity == runtime.identity &&
            AgentPersistentStorage.activeProfile(app) == profile)
        val physical = if (feedback) {
            check(runtime is RuntimeEnvironment.Termux)
            File(path).absoluteFile.also {
                check(it.parentFile?.canonicalFile == app.cacheDir.canonicalFile &&
                    it.name.startsWith("agy-feedback-plugin-"))
                verifyFeedback(it)
            }
        } else {
            val home = if (runtime is RuntimeEnvironment.Termux) File(runtime.homePath).canonicalPath else runtime.homePath
            val prefix = "$home/.agclio/plugin-staging/"
            check(path.startsWith(prefix) && stageName.matches(path.removePrefix(prefix)))
            val mappedHome = checkNotNull(RuntimeEnvironments.guestHostFile(app,runtime,home)).canonicalFile
            File(mappedHome,path.removePrefix("$home/")).also {
                check(RuntimeEnvironments.guestHostFile(app,runtime,path)?.canonicalFile == it)
            }
        }
        val entry = Entry(runtime.identity,profile,checkNotNull(LocalServerManager.rustHostConnection().generation),
            path,physical,directoryIdentity(physical),feedback)
        val token = UUID.randomUUID().toString().replace("-","")
        check(entries.putIfAbsent(token,entry) == null)
        try {
            return operation(token)
        } finally {
            // A lost response or cancellation must not delete the stage before
            // an already accepted native invocation finishes. A later claim is
            // refused once the entry has been removed.
            withContext(NonCancellable) {
                entry.mutex.withLock { entries.remove(token,entry) }
            }
        }
    }

    suspend fun <T> use(
        runtime: RuntimeEnvironment, profile: String, generation: String,
        token: String, feedback: Boolean, operation: suspend (String) -> T,
    ): T {
        val entry = checkNotNull(entries[token]) { "Native plugin source expired" }
        return entry.mutex.withLock {
            check(entries[token] === entry && entry.runtime == runtime.identity &&
                entry.profile == profile && entry.generation == generation && entry.feedback == feedback &&
                entry.identity == directoryIdentity(entry.physical))
            if (feedback) verifyFeedback(entry.physical)
            operation(entry.path)
        }
    }
}
