package ai.antigem.data.memory

import ai.antigem.data.local.AgentPersistentStorage
import android.os.FileObserver
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch

/**
 * Android observes the actual app-owned memory directory, not a second inventory.
 * Rust still reads and serializes the inventory/receipts under its transaction lock.
 * Only subscribers (the open list and visible receipt chips) keep observers alive.
 */
object MemoryInventoryObservation {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class Owner(val storage: String, val namespace: String)
    private val flows = LinkedHashMap<Owner, Flow<Unit>>(8, 0.75f, true)

    @Synchronized
    fun observe(storage: String, namespace: String): Flow<Unit> {
        if (!storage.startsWith("shared-local:")) return emptyFlow()
        val owner = Owner(storage, MemoryBridgeClient.normalizeNamespace(namespace))
        return flows.getOrPut(owner) {
            observeOwner(owner).shareIn(scope, SharingStarted.WhileSubscribed(), replay = 0)
        }.also {
            while (flows.size > 8) flows.remove(flows.keys.first())
        }
    }

    @OptIn(FlowPreview::class)
    private fun observeOwner(owner: Owner): Flow<Unit> = callbackFlow {
        val context = AgentMemory.appContext() ?: run { close(); return@callbackFlow }
        if (MemoryBridgeClient.storageScope() != owner.storage) { close(); return@callbackFlow }
        val profile = AgentPersistentStorage.activeProfile(context)
        val home = runCatching { AgentPersistentStorage.hostMemoryHome(context, profile).canonicalFile }
            .getOrElse { close(); return@callbackFlow }
        val paths = MemoryWatchPaths(home, owner.namespace)
        val changes = Channel<Unit>(Channel.CONFLATED)
        val detached = ConcurrentHashMap.newKeySet<File>()
        val observers = mutableMapOf<File, FileObserver>()
        val selfMask = FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
        val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.MOVED_FROM or
            FileObserver.CREATE or FileObserver.DELETE or selfMask

        fun isCurrent() = MemoryBridgeClient.storageScope() == owner.storage &&
            AgentPersistentStorage.activeProfile(context) == profile
        fun reconcile() {
            val directories = paths.directories()
            observers.keys.toList().filter { it !in directories || detached.remove(it) }.forEach {
                observers.remove(it)?.stopWatching()
            }
            for (dir in directories) {
                if (dir in observers) continue
                val watch = object : FileObserver(dir, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (event and selfMask != 0) detached.add(dir)
                        if (paths.isMutation(dir, event, path)) changes.trySend(Unit)
                    }
                }
                watch.startWatching()
                observers[dir] = watch
            }
        }

        val job = launch(Dispatchers.IO) {
            try {
                reconcile()
                // Confirm after the watches are installed so a write between
                // navigation prefetch and registration cannot be missed.
                if (isCurrent()) trySend(Unit)
                changes.receiveAsFlow().debounce(120).collect {
                    if (!isCurrent()) { close(); return@collect }
                    reconcile()
                    // The existing Rust read lock waits for any in-progress atomic write.
                    trySend(Unit)
                }
            } finally {
                observers.values.forEach(FileObserver::stopWatching)
            }
        }
        awaitClose { changes.close(); job.cancel() }
    }
}

/** Exact namespace directories shared with Rust; never read files or follow symlinks. */
internal class MemoryWatchPaths(home: File, namespace: String) {
    private val home = home.absoluteFile
    private val name = if (namespace == MemoryBridgeClient.DEFAULT_NAMESPACE) "memory" else "memory-$namespace"
    private val notesParent = File(this.home, ".antigem")
    private val receiptsParent = File(this.home, ".antigem_bridge")
    private val root = File(notesParent, name)
    private val receipts = File(receiptsParent, name)
    private val global = File(root, "global")
    private val projects = File(root, "projects")

    fun directories(): Set<File> {
        fun real(dir: File) = dir.isDirectory && runCatching { dir.canonicalFile == dir.absoluteFile }.getOrDefault(false)
        val projectDirs = if (real(projects)) projects.listFiles().orEmpty().filter(::real) else emptyList()
        return (listOf(home, notesParent, receiptsParent, root, receipts, global, projects) + projectDirs)
            .filter(::real).toSet()
    }

    fun isMutation(dir: File, event: Int, path: String?): Boolean {
        if (event and (FileObserver.DELETE_SELF or FileObserver.MOVE_SELF) != 0) return true
        if (path == null) return false
        val structure = event and (FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.MOVED_FROM or FileObserver.DELETE) != 0
        // CREATE for a regular file is not a completed write; CLOSE_WRITE
        // and atomic MOVED_TO are. Directory creation must rescan registrations.
        val completed = event and (FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.MOVED_FROM or FileObserver.DELETE) != 0
        fun note() = completed && path.endsWith(".md") && !path.startsWith('.')
        return when (dir) {
            home -> structure && (path == ".antigem" || path == ".antigem_bridge")
            notesParent, receiptsParent -> structure && path == name
            root -> (structure && (path == "global" || path == "projects")) || note()
            projects -> structure
            receipts -> completed && path == "state.json"
            global -> note()
            else -> dir.parentFile == projects && note()
        }
    }
}
