package ai.antigem.data.daemon

import android.content.Context
import android.util.Log
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class DaemonStatus {
    STOPPED,
    STARTING,
    RUNNING,
    ERROR
}

data class OpenTab(
    val path: String,
    val name: String,
    val content: String,
    val originalContent: String,
    val isModified: Boolean = false,
    val isDiff: Boolean = false,
    val diffFile: String? = null,
    val isStagedDiff: Boolean = false,
    val commitHash: String? = null,
    val isReadOnly: Boolean = false,
    val originalHash: String = "",
    val diskConflict: Boolean = false,
    val diskContentOnConflict: String = "",
    val isExternal: Boolean = false,
    val agentEventId: String? = null,
    val homeMarker: String? = null,
    val editorScope: String? = null,
    val diffReviewOrigin: String? = null,
    val diffReviewWorkspace: String? = null,
    val diffReviewConnection: String? = null
)

enum class TabDiskUpdateResult {
    NO_CHANGE,
    AUTO_UPDATED,
    CONFLICT_DETECTED
}

object IdeDaemonManager {

    private const val TAG = "IdeDaemonManager"
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val _status = MutableStateFlow(DaemonStatus.STOPPED)
    val status: StateFlow<DaemonStatus> = _status.asStateFlow()

    private val _statusMessage = MutableStateFlow("Offline")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _projects = MutableStateFlow<List<ProjectItem>>(emptyList())
    val projects: StateFlow<List<ProjectItem>> = _projects.asStateFlow()

    private val _activeProject = MutableStateFlow<ProjectItem?>(null)
    val activeProject: StateFlow<ProjectItem?> = _activeProject.asStateFlow()

    private val _activeTabPath = MutableStateFlow<String?>(null)
    val activeTabPath: StateFlow<String?> = _activeTabPath.asStateFlow()

    data class SourceLocation(val path: String, val line: Int, val column: Int)
    private val _sourceLocation = MutableStateFlow<SourceLocation?>(null)
    val sourceLocation: StateFlow<SourceLocation?> = _sourceLocation.asStateFlow()

    fun requestSourceLocation(path: String, line: Int, column: Int = 1) {
        _sourceLocation.value = SourceLocation(path, line.coerceAtLeast(1), column.coerceAtLeast(1))
    }

    fun consumeSourceLocation(location: SourceLocation) {
        _sourceLocation.compareAndSet(location, null)
    }

    data class CommitReference(val projectPath: String, val hash: String, val connectionScope: String)
    private val _commitReference = MutableStateFlow<CommitReference?>(null)
    val commitReference: StateFlow<CommitReference?> = _commitReference.asStateFlow()

    fun requestCommitReference(projectPath: String, hash: String) {
        _commitReference.value = CommitReference(projectPath, hash, RustPublicServices.gitConnectionScope())
    }

    fun dismissCommitReference(reference: CommitReference) {
        _commitReference.compareAndSet(reference, null)
    }

    private val _openTabs = MutableStateFlow<List<OpenTab>>(emptyList())
    val openTabs: StateFlow<List<OpenTab>> = _openTabs.asStateFlow()

    @Volatile private var projectListScope: String? = null
    private val projectRead = AtomicLong()

    suspend fun loadProjects(conversations: List<ai.antigem.domain.model.Conversation> = emptyList()): List<ProjectItem> = withContext(Dispatchers.IO) {
        val read = projectRead.incrementAndGet()
        val connection = RustPublicServices.editorConnectionScope()
        val registry = IdeApiClient.getProjects(connection)
        val current = RustPublicServices.editorConnectionScope()
        if (read != projectRead.get() || connection != current) {
            return@withContext _projects.value.takeIf { projectListScope == current }.orEmpty()
        }
        if (registry == null && projectListScope == connection) return@withContext _projects.value

        val context = appContext
        val runtime = context?.takeUnless { AuthPreferences.currentRemoteMode }?.let(RuntimeEnvironments::current)
        val active = _activeProject.value
        val merged = if (context == null || runtime == null) {
            mergeProjects(conversations, registry.orEmpty())
        } else {
            fun displayPath(path: String) = RuntimeEnvironments.appWorkspacePath(context, path)
            mergeProjects(conversations, registry.orEmpty(), active, ::displayPath) { raw ->
                // A history entry is not a registered project and can outlive its directory.
                runCatching {
                    val appPath = displayPath(raw)
                    if (!appPath.startsWith("/")) return@runCatching ""
                    val direct = java.io.File(appPath)
                    if (direct.isDirectory && direct.canExecute()) return@runCatching appPath
                    val guest = RuntimeEnvironments.projectPathForRuntime(context, runtime, appPath)
                    val dir = RuntimeEnvironments.guestHostFile(context, runtime, guest)
                    if (dir != null && dir.isDirectory && dir.canExecute()) appPath else ""
                }.getOrDefault("")
            }
        }
        val settled = RustPublicServices.editorConnectionScope()
        if (read != projectRead.get() || connection != settled) {
            return@withContext _projects.value.takeIf { projectListScope == settled }.orEmpty()
        }
        _projects.value = merged
        if (registry != null) {
            projectListScope = connection
            // A conversation HOME is not a default Git repository.
            if (active == null) {
                val prefix = if (context != null && runtime != null) {
                    val root = ai.antigem.data.local.LocalEnvironmentManager.getProjectsDir(context)
                    RuntimeEnvironments.appWorkspacePath(context, root.absolutePath) + "/"
                } else ""
                _activeProject.compareAndSet(null, merged.firstOrNull { it.path.startsWith(prefix) })
            } else if (context != null && runtime != null) {
                val selected = RuntimeEnvironments.appWorkspacePath(context, active.path)
                _activeProject.compareAndSet(active, merged.firstOrNull { it.path == selected })
            }
        } else {
            projectListScope = null
        }
        merged
    }

    private val scope = CoroutineScope(
        Dispatchers.IO + SupervisorJob() + CoroutineExceptionHandler { _, throwable ->
            Log.w(TAG, "Unhandled IdeDaemonManager error", throwable)
        }
    )

    private val _serverReconnectedEvent = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)
    val serverReconnectedEvent: SharedFlow<Unit> = _serverReconnectedEvent.asSharedFlow()

    private var prefs: android.content.SharedPreferences? = null
    @Volatile private var appContext: Context? = null

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val app = context.applicationContext
        appContext = app
        prefs = app.getSharedPreferences("termux_ide_prefs", Context.MODE_PRIVATE)
        val savedName = prefs?.getString("active_proj_name", null)
        val savedPath = prefs?.getString("active_proj_path", null)
        if (!savedName.isNullOrBlank() && !savedPath.isNullOrBlank()) {
            _activeProject.value = ProjectItem(savedName,
                ai.antigem.data.local.RuntimeEnvironments.appWorkspacePath(app, savedPath))
        }

        // Observe only the actual connection owner. Local workspace status must
        // not instantiate or subscribe to the AGY-specific transport.
        scope.launch {
            val auth = AuthPreferences.getInstance(app)
            combine(auth.observeRemoteMode(), auth.agyBridgeHttpUrl, auth.agyHubUrl) { _, _, _ ->
                AuthPreferences.isRemoteEndpoint()
            }.distinctUntilChanged().collectLatest { remote ->
                if (!remote) {
                    LocalServerManager.rustHostStatus.collect { host ->
                        _status.value = when (host) {
                            is LocalServerStatus.Running -> DaemonStatus.RUNNING
                            LocalServerStatus.Starting -> DaemonStatus.STARTING
                            is LocalServerStatus.Error -> DaemonStatus.ERROR
                            else -> DaemonStatus.STOPPED
                        }
                        _statusMessage.value = when (host) {
                            is LocalServerStatus.Running -> "本地 Rust 公共服务运行中"
                            LocalServerStatus.Starting -> "本地 Rust 公共服务启动中"
                            is LocalServerStatus.Error -> host.message
                            else -> "本地 Rust 公共服务已停止"
                        }
                    }
                } else {
                    ai.antigem.data.remote.AgyBridgeService.instance.systemConnectionState.collect { state ->
                        val endpoint = AuthPreferences.currentBridgeHttpUrl.removePrefix("http://").removePrefix("https://")
                        when (state) {
                            is ai.antigem.data.remote.SystemConnectionState.Connected -> {
                                _status.value = DaemonStatus.RUNNING
                                _statusMessage.value = "运行于 $endpoint"
                            }
                            is ai.antigem.data.remote.SystemConnectionState.Offline,
                            is ai.antigem.data.remote.SystemConnectionState.Error -> {
                                _status.value = DaemonStatus.ERROR
                                _statusMessage.value = "服务器离线（$endpoint）"
                            }
                        }
                    }
                }
            }
        }
    }

    /** Only an explicit local choice can seed a new chat. The IDE may preview the
     * first discovered project before the user has chosen one. */
    fun selectedLocalProjectPath(): String? {
        if (AuthPreferences.currentRemoteMode) return null
        val context = appContext ?: return null
        val saved = prefs?.getString("active_proj_path", null)?.removePrefix("file://") ?: return null
        val host = java.io.File(RuntimeEnvironments.hostProjectPath(context, saved))
        val root = ai.antigem.data.local.LocalEnvironmentManager.getProjectsDir(context)
        return runCatching {
            val canonical = host.canonicalFile
            val parent = root.canonicalFile
            canonical.path.takeIf {
                canonical != parent && canonical.toPath().startsWith(parent.toPath()) &&
                    canonical.isDirectory && canonical.canExecute()
            }
        }.getOrNull()
    }

    fun setActiveProject(project: ProjectItem?) {
        val normalized = project?.let { item ->
            val path = appContext?.let { RuntimeEnvironments.appWorkspacePath(it, item.path) } ?: item.path
            item.copy(path = path)
        }
        _activeProject.value = normalized
        if (normalized != null) {
            prefs?.edit()
                ?.putString("active_proj_name", normalized.name)
                ?.putString("active_proj_path", normalized.path)
                ?.apply()
            scope.launch {
                IdeApiClient.addSavedProject(normalized.path, normalized.name)
            }
        } else {
            prefs?.edit()
                ?.remove("active_proj_name")
                ?.remove("active_proj_path")
                ?.apply()
        }
    }

    fun setActiveTabPath(path: String?) {
        _activeTabPath.value = path
    }

    fun updateTabContent(path: String, newContent: String) {
        scope.launch(Dispatchers.Default) {
            updateTabContentInternal(path, newContent)
        }
    }

    /** Synchronous tab content update used by explicit flush points (save, close, disk reload). */
    fun updateTabContentImmediate(path: String, newContent: String) {
        updateTabContentInternal(path, newContent)
    }

    private fun updateTabContentInternal(path: String, newContent: String) {
        val current = _openTabs.value
        val target = current.firstOrNull { it.path == path } ?: return
        val precomputedModified = newContent != target.originalContent
        _openTabs.update { tabs ->
            tabs.map { tab ->
                if (tab.path == path) {
                    val isMod = if (tab.originalContent === target.originalContent) {
                        precomputedModified
                    } else {
                        newContent != tab.originalContent
                    }
                    tab.copy(content = newContent, isModified = isMod)
                } else tab
            }
        }
    }

    fun markTabSaved(path: String, newHash: String = "", savedContent: String? = null) {
        val snapshot = _openTabs.value.firstOrNull { it.path == path } ?: return
        val written = savedContent ?: snapshot.content
        if (newHash.isNotBlank()) {
            _openTabs.update { tabs ->
                tabs.map { tab ->
                    if (tab.path == path) {
                        tab.copy(
                            originalContent = written,
                            originalHash = newHash,
                            isModified = tab.content != written,
                            diskConflict = false,
                            diskContentOnConflict = ""
                        )
                    } else tab
                }
            }
        } else {
            scope.launch(Dispatchers.Default) {
                val computedHash = computeSha256(written)
                _openTabs.update { tabs ->
                    tabs.map { tab ->
                        if (tab.path == path) {
                            tab.copy(
                                originalContent = written,
                                originalHash = computedHash,
                                isModified = tab.content != written,
                                diskConflict = false,
                                diskContentOnConflict = ""
                            )
                        } else tab
                    }
                }
            }
        }
    }

    fun updateTabFromDisk(path: String, diskContent: String, diskHash: String = ""): TabDiskUpdateResult {
        val finalHash = diskHash.ifBlank { computeSha256(diskContent) }
        return applyTabFromDisk(path, diskContent, finalHash)
    }

    suspend fun updateTabFromDiskAsync(path: String, diskContent: String, diskHash: String = ""): TabDiskUpdateResult =
        withContext(Dispatchers.Default) {
            val finalHash = diskHash.ifBlank { computeSha256(diskContent) }
            applyTabFromDisk(path, diskContent, finalHash)
        }

    private fun applyTabFromDisk(path: String, diskContent: String, finalHash: String): TabDiskUpdateResult {
        var result = TabDiskUpdateResult.NO_CHANGE
        _openTabs.update { tabs ->
            result = TabDiskUpdateResult.NO_CHANGE
            tabs.map { tab ->
                if (tab.path == path) {
                    if (!tab.isModified) {
                        if (tab.content != diskContent || tab.originalHash != finalHash) {
                            result = TabDiskUpdateResult.AUTO_UPDATED
                            tab.copy(
                                content = diskContent,
                                originalContent = diskContent,
                                originalHash = finalHash,
                                isModified = false,
                                diskConflict = false,
                                diskContentOnConflict = ""
                            )
                        } else tab
                    } else {
                        if (finalHash != tab.originalHash) {
                            result = TabDiskUpdateResult.CONFLICT_DETECTED
                            tab.copy(
                                diskConflict = true,
                                diskContentOnConflict = diskContent
                            )
                        } else tab
                    }
                } else tab
            }
        }
        return result
    }

    fun resolveTabConflict(path: String, keepMine: Boolean) {
        if (keepMine) {
            _openTabs.update { tabs ->
                tabs.map { tab ->
                    if (tab.path == path) tab.copy(diskConflict = false) else tab
                }
            }
            return
        }
        scope.launch(Dispatchers.Default) {
            val target = _openTabs.value.firstOrNull { it.path == path } ?: return@launch
            val diskContent = target.diskContentOnConflict
            val diskHash = computeSha256(diskContent)
            _openTabs.update { tabs ->
                tabs.map { tab ->
                    if (tab.path == path) {
                        tab.copy(
                            content = diskContent,
                            originalContent = diskContent,
                            originalHash = diskHash,
                            isModified = false,
                            diskConflict = false,
                            diskContentOnConflict = ""
                        )
                    } else tab
                }
            }
        }
    }

    private val _closedEditorTabs = MutableSharedFlow<String>(extraBufferCapacity = 24)
    val closedEditorTabs = _closedEditorTabs.asSharedFlow()

    fun closeTab(path: String) {
        if (_openTabs.value.any { it.path == path && !it.isDiff && !it.isExternal }) _closedEditorTabs.tryEmit(path)
        _openTabs.update { current ->
            val updated = current.filterNot { it.path == path }
            if (_activeTabPath.value == path) {
                _activeTabPath.value = updated.firstOrNull()?.path
            }
            updated
        }
    }

    fun renameTab(oldPath: String, newPath: String, newName: String) {
        fun remap(path: String): String? = when {
            path == oldPath -> newPath
            path.startsWith(oldPath.trimEnd('/') + "/") -> newPath.trimEnd('/') + path.removePrefix(oldPath.trimEnd('/'))
            else -> null
        }
        _openTabs.update { tabs ->
            tabs.map { tab ->
                val mapped = remap(tab.path)
                if (mapped != null && !tab.isDiff) {
                    tab.copy(path = mapped, name = if (tab.path == oldPath) newName else tab.name)
                } else tab
            }
        }
        _activeTabPath.value?.let { active ->
            remap(active)?.let { _activeTabPath.value = it }
        }
    }

    fun openOrSelectTab(path: String, name: String, content: String, hash: String = "", isReadOnly: Boolean = false, isExternal: Boolean = false, homeMarker: String? = null, editorScope: String? = null) {
        val existing = _openTabs.value.find { it.path == path }
        val resolvedIsExternal = isExternal || path.startsWith("content://") || path.startsWith("android.resource://") || path.startsWith("file://")
        if (existing == null) {
            _openTabs.update { tabs ->
                if (tabs.any { it.path == path }) tabs else tabs + OpenTab(
                    path = path,
                    name = name,
                    content = content,
                    originalContent = content,
                    originalHash = hash,
                    isReadOnly = isReadOnly || (path.startsWith("/@agclio-guest/") && path.split('/').getOrNull(4) == "system"),
                    isExternal = resolvedIsExternal,
                    homeMarker = if (resolvedIsExternal) null else homeMarker ?: RustPublicServices.homeMutationMarker(listOf(path).filter { it != "~" && !it.startsWith("~/") }),
                    editorScope = if (resolvedIsExternal) null else editorScope ?: RustPublicServices.editorConnectionScope()
                )
            }
            if (hash.isBlank()) {
                scope.launch(Dispatchers.Default) {
                    val computedHash = computeSha256(content)
                    _openTabs.update { tabs ->
                        tabs.map { tab ->
                            if (tab.path == path && tab.originalHash.isBlank() && tab.originalContent === content) {
                                tab.copy(originalHash = computedHash)
                            } else tab
                        }
                    }
                }
            }
        }
        _activeTabPath.value = path
    }


    fun openDiffTab(
        filePath: String, diffContent: String, isStaged: Boolean, commitHash: String? = null,
        agentEventId: String? = null, diffReviewOrigin: String? = null, diffReviewWorkspace: String? = null
    ) {
        val connection = ai.antigem.data.local.RustPublicServices.gitConnectionScope()
        val unscopedPath = if (agentEventId != null) "diff:agent:$agentEventId:$filePath" else if (commitHash != null) "diff:commit:${commitHash.take(7)}:$filePath" else "diff:${if (isStaged) "staged:" else ""}$filePath"
        val tabScope = diffReviewWorkspace?.let { workspace -> "${connection.length}:$connection$workspace" }
        val diffPath = tabScope?.let { "$unscopedPath:${it.length}:$it" } ?: unscopedPath
        val tabName = if (agentEventId != null) "Diff: ${java.io.File(filePath).name} (Agent)" else if (commitHash != null) "Diff: ${java.io.File(filePath).name} (${commitHash.take(7)})" else "Diff: ${java.io.File(filePath).name}${if (isStaged) " (Staged)" else ""}"
        val existing = _openTabs.value.find { it.path == diffPath }
        if (existing != null) {
            _openTabs.value = _openTabs.value.map {
                if (it.path == diffPath) it.copy(content = diffContent, originalContent = diffContent, diffReviewOrigin = diffReviewOrigin) else it
            }
            _activeTabPath.value = diffPath
        } else {
            val newTab = OpenTab(
                path = diffPath,
                name = tabName,
                content = diffContent,
                originalContent = diffContent,
                isModified = false,
                isDiff = true,
                diffFile = filePath,
                isStagedDiff = isStaged,
                commitHash = commitHash,
                agentEventId = agentEventId,
                diffReviewOrigin = diffReviewOrigin,
                diffReviewWorkspace = diffReviewWorkspace,
                diffReviewConnection = connection
            )
            _openTabs.value = _openTabs.value + newTab
            _activeTabPath.value = diffPath
        }
    }

    private fun log(message: String) {
        val timestamped = "[${timeFormat.format(Date())}] $message"
        Log.d(TAG, message)
        _logs.value = _logs.value + timestamped
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    suspend fun checkHealthAndReconnect(isSilent: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val previousStatus = _status.value
        val isHealthy = IdeApiClient.checkHealth()
        val rustActive = !AuthPreferences.isRemoteEndpoint()
        val displayEndpoint = if (rustActive) {
            LocalServerManager.rustHostConnection().baseUrl
                ?.removePrefix("http://")?.removePrefix("https://")
                ?: "本地 Rust 宿主"
        } else {
            AuthPreferences.currentBridgeHttpUrl.removePrefix("http://").removePrefix("https://")
        }
        if (isHealthy) {
            _status.value = DaemonStatus.RUNNING
            _statusMessage.value = if (rustActive) "本地 Rust 公共服务运行中" else "运行于 $displayEndpoint"
            if (previousStatus != DaemonStatus.RUNNING) {
                log("✅ Unified Bridge & IDE Daemon is online on $displayEndpoint!")
                _serverReconnectedEvent.tryEmit(Unit)
            }
            true
        } else {
            _status.value = DaemonStatus.ERROR
            _statusMessage.value = if (rustActive) "本地 Rust 公共服务离线" else "服务器离线（$displayEndpoint）"
            if (!isSilent || previousStatus == DaemonStatus.RUNNING) {
                log("❌ Server is offline on $displayEndpoint")
            }
            false
        }
    }
}
