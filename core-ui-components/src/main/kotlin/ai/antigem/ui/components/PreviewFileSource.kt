package ai.antigem.ui.components

import android.os.Build
import android.os.FileObserver
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class PreviewAssetStamp(val name: String, val modified: Long, val size: Long, val readable: Boolean)

internal fun previewDirectoryStamp(files: List<PreviewAssetStamp>): String =
    UUID.nameUUIDFromBytes(files.sortedBy { it.name }.joinToString("\u0000") {
        "${it.name.length}:${it.name}:${it.modified}:${it.size}:${it.readable}"
    }.toByteArray()).toString()

private fun canonicalPreviewFile(file: File): File = runCatching { file.canonicalFile }.getOrElse { file.absoluteFile.normalize() }

private fun readDirectoryStamp(directory: File, targets: Set<String>): String {
    val files = directory.listFiles() ?: return "unavailable"
    return previewDirectoryStamp(files.asSequence()
        .filter { it.isFile && (it.name in targets || it.extension.lowercase() in watchedAssetExts) }
        .map { PreviewAssetStamp(it.name, it.lastModified(), it.length(), it.canRead()) }
        .toList())
}

/** One existing inotify + mount-fallback read per actual active directory, not per preview card. */
private fun watchPreviewDirectory(directory: File, targets: () -> Set<String>): Flow<String> = flow {
    val changes = Channel<Unit>(Channel.CONFLATED)
    val observer = if (directory.isDirectory) {
        val mask = FileObserver.CLOSE_WRITE or FileObserver.MODIFY or FileObserver.MOVED_TO or
            FileObserver.MOVED_FROM or FileObserver.CREATE or FileObserver.DELETE
        val signal: (String?) -> Unit = { name ->
            if (name == null || name in targets() || name.substringAfterLast('.', "").lowercase() in watchedAssetExts) {
                changes.trySend(Unit)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : FileObserver(directory, mask) {
                override fun onEvent(event: Int, path: String?) = signal(path)
            }
        } else {
            @Suppress("DEPRECATION")
            object : FileObserver(directory.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) = signal(path)
            }
        }
    } else null
    try {
        runCatching { observer?.startWatching() }
        var last = readDirectoryStamp(directory, targets())
        emit(last)
        while (currentCoroutineContext().isActive) {
            // Preserve the existing mount fallback, but just once while a directory has subscribers.
            val signalled = withTimeoutOrNull(1200) { changes.receive() } != null
            if (signalled) {
                delay(180)
                while (changes.tryReceive().isSuccess) Unit
            }
            val next = readDirectoryStamp(directory, targets())
            if (next != last) {
                last = next
                emit(next)
            }
        }
    } finally {
        runCatching { observer?.stopWatching() }
        changes.close()
    }
}

internal data class PreparedPreviewDocument(val raw: String, val html: String, val lease: String)

/** Read-only, bounded preparation of one chat owner's actual preview documents. No native view sharing. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class PreviewFileSource(
    private val directoryWatch: (File, () -> Set<String>) -> Flow<String> = ::watchPreviewDirectory,
    private val readFile: suspend (File) -> String? = { file ->
        if (file.isFile && file.canRead()) runCatching { file.readText(Charsets.UTF_8) }.getOrNull() else null
    }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val io = Dispatchers.IO.limitedParallelism(2)
    private val cpu = Dispatchers.Default.limitedParallelism(1)
    private val directoryMutex = Mutex()
    private val cacheMutex = Mutex()

    private class DirectoryEntry(
        val job: Job,
        val targets: ConcurrentHashMap<String, Int>,
        val updates: SharedFlow<String>,
        var users: Int = 0
    )

    private val directories = HashMap<File, DirectoryEntry>()
    private data class ReadKey(val file: File, val revision: String)
    private data class PrepareKey(val raw: String, val dark: Boolean, val baseUrl: String, val revision: String)
    private val reads = LinkedHashMap<ReadKey, Deferred<String?>>(8, 0.75f, true)
    private val prepared = LinkedHashMap<PrepareKey, Deferred<PreparedPreviewDocument>>(4, 0.75f, true)

    fun watch(file: File): Flow<String> = flow {
        val canonical = withContext(io) { canonicalPreviewFile(file) }
        val directory = canonical.parentFile ?: return@flow
        val entry = directoryMutex.withLock {
            directories.getOrPut(directory) {
                val targets = ConcurrentHashMap<String, Int>()
                val job = SupervisorJob(scope.coroutineContext[Job])
                val entryScope = CoroutineScope(scope.coroutineContext + job)
                DirectoryEntry(job, targets, directoryWatch(directory) { targets.keys.toSet() }
                    .shareIn(entryScope, SharingStarted.WhileSubscribed(0, 0), replay = 1))
            }.also {
                it.users++
                it.targets.merge(canonical.name, 1, Int::plus)
            }
        }
        try {
            emitAll(entry.updates)
        } finally {
            withContext(NonCancellable) {
                directoryMutex.withLock {
                    entry.targets.computeIfPresent(canonical.name) { _, count -> (count - 1).takeIf { it > 0 } }
                    if (--entry.users == 0) {
                        directories.remove(directory)
                        entry.job.cancel()
                    }
                }
            }
        }
    }

    suspend fun read(file: File, revision: String, force: Boolean = false): String? = withContext(io) {
        val key = ReadKey(canonicalPreviewFile(file), revision)
        cached(reads, key, io, 8, force) { readFile(key.file) }
    }

    suspend fun prepare(raw: String, dark: Boolean, baseUrl: String, revision: String): PreparedPreviewDocument = withContext(cpu) {
        val key = PrepareKey(raw, dark, baseUrl, revision)
        cached(prepared, key, cpu, 4, false) {
            val lease = UUID.nameUUIDFromBytes("$dark:$revision:$baseUrl\u0000$raw".toByteArray()).toString()
            PreparedPreviewDocument(raw, buildInteractiveDocument(raw, dark, lease), lease)
        }
    }

    private suspend fun <K, V> cached(
        entries: LinkedHashMap<K, Deferred<V>>,
        key: K,
        dispatcher: CoroutineDispatcher,
        capacity: Int,
        force: Boolean,
        load: suspend () -> V
    ): V {
        val deferred = cacheMutex.withLock {
            val warm = entries[key]
            if (!force && warm != null) warm else scope.async(dispatcher) { load() }.also { created ->
                entries[key] = created
                val iter = entries.entries.iterator()
                while (iter.hasNext() && entries.size > capacity) {
                    val candidate = iter.next()
                    if (candidate.value.isCompleted) iter.remove()
                }
            }
        }
        return deferred.await()
    }

    fun close() { scope.cancel() }
}
