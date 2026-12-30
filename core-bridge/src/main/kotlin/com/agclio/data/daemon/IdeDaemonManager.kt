package com.agclio.data.daemon

import android.content.Context
import android.util.Log
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.LocalServerStatus
import com.agclio.data.remote.AgyBridgeService
import com.agclio.data.remote.SystemConnectionState
import com.agclio.domain.model.Conversation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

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

/** A disk receipt updates a clean destination, never a buffer edited while its write was in flight. */
internal fun OpenTab.projectSaveAsReceipt(
    expected: OpenTab?, written: String, hash: String, ownerScope: String?
): OpenTab {
    if (editorScope != ownerScope || isReadOnly) return this
    if (content == written && originalContent == written && originalHash == hash && !isModified && !diskConflict) return this
    if (expected == null || isModified || diskConflict || content != expected.content ||
        originalContent != expected.originalContent ||
        (expected.originalHash.isNotBlank() && originalHash != expected.originalHash)) {
        return copy(diskConflict = true, diskContentOnConflict = written)
    }
    return copy(content = written, originalContent = written, originalHash = hash,
        isModified = false, diskConflict = false, diskContentOnConflict = "")
}

object IdeDaemonManager {

    private const val TAG = "IdeDaemonManager"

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

    suspend fun loadProjects(conversations: List<Conversation> = emptyList()): List<ProjectItem> = withContext(Dispatchers.IO) {
        val read = projectRead.incrementAndGet()
        val connection = RustPublicServices.editorConnectionScope()
        val owner = RustPublicServices.projectRegistryOwner()
        val registry = IdeApiClient.getProjects(connection, owner, discover = !AuthPreferences.isRemoteEndpoint())
        currentCoroutineContext().ensureActive()
        val current = RustPublicServices.projectRegistryOwner()
        if (read != projectRead.get() || owner != current) {
            return@withContext _projects.value.takeIf { projectListScope == current }.orEmpty()
        }
        if (registry == null && projectListScope == owner) return@withContext _projects.value

        val context = appContext
        if (context != null) restoreSelection(context, owner)
        val runtime = context?.takeUnless { AuthPreferences.isRemoteEndpoint() }?.let(RuntimeEnvironments::current)
        val active = _activeProject.value
        val merged = if (context == null || runtime == null) {
            mergeProjects(conversations, registry.orEmpty())
        } else {
            fun displayPath(path: String) = RuntimeEnvironments.appWorkspacePath(context, path)
            val sharedRoot = displayPath(com.agclio.data.local.LocalEnvironmentManager.getProjectsDir(context).absolutePath)
            // The common cwd must not appear as its own named project. Retain an
            // explicit selection only when its actual accessible directory still exists.
            mergeProjects(conversations, registry.orEmpty(), active, ::displayPath) { raw ->
                // A history entry is not a registered project and can outlive its directory.
                runCatching {
                    val appPath = displayPath(raw)
                    if (!appPath.startsWith("/") || appPath == sharedRoot) return@runCatching ""
                    val direct = java.io.File(appPath)
                    if (direct.isDirectory && direct.canExecute()) return@runCatching appPath
                    // A bare guest /root path from history has no runtime/HOME
                    // owner here. Never relabel it as this selected runtime's path.
                    ""
                }.getOrDefault("")
            }
        }
        currentCoroutineContext().ensureActive()
        val settled = RustPublicServices.projectRegistryOwner()
        if (read != projectRead.get() || owner != settled) {
            return@withContext _projects.value.takeIf { projectListScope == settled }.orEmpty()
        }
        _projects.value = merged
        if (registry != null) {
            projectListScope = owner
            // A conversation HOME is not a default Git repository.
            if (active == null) {
                val prefix = if (context != null && runtime != null) {
                    val root = com.agclio.data.local.LocalEnvironmentManager.getProjectsDir(context)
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

    private var prefs: android.content.SharedPreferences? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var selectionScope: String? = null

    // The registry owns registrations. The APP preference is a UI selection only,
    // and a remote endpoint must not overwrite the local selected project.
    private fun selectionKey(name: String, scope: String): String =
        if (scope.startsWith("remote:")) "${name}_${com.agclio.domain.util.sha256Hex(scope)}" else name

    @Synchronized private fun restoreSelection(app: Context, scope: String) {
        if (scope != RustPublicServices.projectRegistryOwner() || selectionScope == scope) return
        selectionScope = scope
        val name = prefs?.getString(selectionKey("active_proj_name", scope), null)
        val path = prefs?.getString(selectionKey("active_proj_path", scope), null)
        _activeProject.value = if (!name.isNullOrBlank() && !path.isNullOrBlank())
            ProjectItem(name, RuntimeEnvironments.appWorkspacePath(app, path)) else null
    }

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val app = context.applicationContext
        appContext = app
        prefs = app.getSharedPreferences("termux_ide_prefs", Context.MODE_PRIVATE)
        restoreSelection(app, RustPublicServices.projectRegistryOwner())
    }

    /** One lifecycle-bound reader of the actual project connection owner.
     * Remote credentials can name another project directory on the same Bridge;
     * ordinary account/model UI changes do not trigger a reload.
     */
    suspend fun refreshProjectsOnConnectionChanges(context: Context, conversations: () -> List<Conversation>) {
        val app = context.applicationContext
        withContext(Dispatchers.IO) { init(app) }
        val auth = AuthPreferences.getInstance(app)
        combine(auth.observeRemoteMode(), auth.observeBridgeEndpoints(), auth.observeRemoteRequestHeaders()) { _, _, _ ->
            RustPublicServices.projectRegistryOwner()
        }.distinctUntilChanged().collectLatest { owner ->
            val scope = RustPublicServices.editorConnectionScope()
            restoreSelection(app, owner)
            val readiness: Flow<Any?> = if (scope.startsWith("remote:")) {
                AgyBridgeService.instance.systemConnectionState.map { state ->
                    (state as? SystemConnectionState.Connected)?.bridgeUrl?.trimEnd('/')
                        ?.takeIf { "remote:$it" == scope }
                }
            } else {
                LocalServerManager.rustHostStatus.map { it as? LocalServerStatus.Running }
            }
            readiness.reloadWorkspaceOnConnection {
                if (owner == RustPublicServices.projectRegistryOwner()) loadProjects(conversations())
            }
        }
    }

    /** Only an explicit local choice can seed a new chat. The IDE may preview the
     * first discovered project before the user has chosen one. */
    fun selectedLocalProjectPath(runtimeId: String? = null): String? {
        if (AuthPreferences.isRemoteEndpoint()) return null
        val context = appContext ?: return null
        val saved = prefs?.getString("active_proj_path", null)?.removePrefix("file://") ?: return null
        if (saved.startsWith("/@agclio-guest/")) {
            val runtime = if (runtimeId == null) RuntimeEnvironments.current(context)
                else RuntimeEnvironments.byId(context, runtimeId) ?: return null
            val cwd = RuntimeEnvironments.projectPathForRuntime(context, runtime, saved)
            return saved.takeIf { cwd != saved && RuntimeEnvironments.isGuestDirectoryAccessible(context, runtime, cwd) }
        }
        val host = java.io.File(RuntimeEnvironments.hostProjectPath(context, saved))
        val root = com.agclio.data.local.LocalEnvironmentManager.getProjectsDir(context)
        return runCatching {
            val canonical = host.canonicalFile
            val parent = root.canonicalFile
            canonical.path.takeIf {
                canonical != parent && canonical.toPath().startsWith(parent.toPath()) &&
                    canonical.isDirectory && canonical.canExecute()
            }
        }.getOrNull()
    }

    fun setActiveProject(project: ProjectItem?, register: Boolean = false) {
        val connection = RustPublicServices.editorConnectionScope()
        val owner = RustPublicServices.projectRegistryOwner()
        val context = appContext
        if (context != null) restoreSelection(context, owner)
        val normalized = project?.let { item ->
            val path = context?.let { RuntimeEnvironments.appWorkspacePath(it, item.path) } ?: item.path
            item.copy(path = path)
        }
        _activeProject.value = normalized
        val nameKey = selectionKey("active_proj_name", owner)
        val pathKey = selectionKey("active_proj_path", owner)
        if (normalized != null) {
            val identity = context?.let { RuntimeEnvironments.workspaceIdentityPath(it, normalized.path) } ?: normalized.path
            prefs?.edit()?.putString(nameKey, normalized.name)?.putString(pathKey, identity)?.apply()
            if (register) scope.launch {
                val saved = IdeApiClient.addSavedProject(identity, normalized.name, connection, owner)
                if (saved && owner == RustPublicServices.projectRegistryOwner()) {
                    val row = normalized.copy(isCustom = true)
                    _projects.update { rows -> listOf(row) + rows.filterNot { it.path == row.path } }
                }
            }
        } else {
            prefs?.edit()?.remove(nameKey)?.remove(pathKey)?.apply()
        }
    }

    fun setActiveTabPath(path: String?) {
        _activeTabPath.value = path
    }

    fun updateTabContent(path: String, newContent: String) {
        // Editor changes are already debounced by CodeEditorView. Keep delivery ordered
        // with an explicit flush/save receipt instead of scheduling older text later.
        updateTabContentInternal(path, newContent)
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

    /** Apply the exact destination receipt to the current tab state, including tabs
     * which became dirty or were opened while the I/O was in flight. */
    fun applySaveAsReceipt(path: String, name: String, expectedTarget: OpenTab?, written: String,
        hash: String, ownerScope: String, homeMarker: String?, select: Boolean
    ): Boolean {
        if (RustPublicServices.editorConnectionScope() != ownerScope) return false
        var applied = true
        _openTabs.update { tabs ->
            applied = true
            if (tabs.none { it.path == path }) {
                if (!select) tabs else tabs + OpenTab(path, name, written, written,
                    originalHash = hash, homeMarker = homeMarker, editorScope = ownerScope,
                    isReadOnly = path.startsWith("/@agclio-guest/") && path.split('/').getOrNull(4) == "system")
            } else tabs.map { tab ->
                if (tab.path != path) tab else {
                    val next = tab.projectSaveAsReceipt(expectedTarget, written, hash, ownerScope)
                    applied = next.editorScope == ownerScope && !next.diskConflict &&
                        next.content == written && next.originalHash == hash
                    next
                }
            }
        }
        if (select && _openTabs.value.any { it.path == path && it.editorScope == ownerScope }) _activeTabPath.value = path
        return applied
    }

    /** Closing the copied source must not discard edits made after Save As started. */
    fun closeTabAfterSaveAs(expected: OpenTab): Boolean {
        while (true) {
            val current = _openTabs.value
            val live = current.firstOrNull { it.path == expected.path } ?: return true
            if (live != expected) return false
            val remaining = current.filterNot { it.path == expected.path }
            if (!_openTabs.compareAndSet(current, remaining)) continue
            if (!live.isDiff && !live.isExternal) _closedEditorTabs.tryEmit(live.path)
            if (_activeTabPath.value == expected.path) _activeTabPath.value = remaining.firstOrNull()?.path
            return true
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
        val connection = com.agclio.data.local.RustPublicServices.gitConnectionScope()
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
}

/** Initial load may start the local service; subsequent loads require a confirmed reconnect.
 * A disconnected or replaced owner cancels any in-flight read before it can render stale data.
 */
internal suspend fun Flow<Any?>.reloadWorkspaceOnConnection(reload: suspend () -> Unit) {
    var initial = true
    distinctUntilChanged().collectLatest { owner ->
        val shouldReload = initial || owner != null
        initial = false
        if (shouldReload) reload()
    }
}
