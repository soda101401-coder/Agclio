package ai.antigem.ui.files

import ai.antigem.core.resources.R
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.files.*
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch

internal enum class FileDockPage { HOME, PROJECTS }

internal val naturalOrder = Comparator<String> { a, b ->
    val x = a.lowercase()
    val y = b.lowercase()
    var i = 0
    var j = 0
    while (i < x.length && j < y.length) {
        val ci = x[i]
        val cj = y[j]
        if (ci.isDigit() && cj.isDigit()) {
            val si = i; while (i < x.length && x[i].isDigit()) i++
            val sj = j; while (j < y.length && y[j].isDigit()) j++
            val ni = x.substring(si, i).trimStart('0')
            val nj = y.substring(sj, j).trimStart('0')
            if (ni.length != nj.length) return@Comparator ni.length - nj.length
            val c = ni.compareTo(nj)
            if (c != 0) return@Comparator c
        } else {
            if (ci != cj) return@Comparator ci - cj
            i++; j++
        }
    }
    (x.length - i) - (y.length - j)
}

internal fun arrange(list: List<ExplorerEntry>, s: ExplorerSettings): List<ExplorerEntry> {
    val shown = if (s.showHidden) list else list.filter { !it.hidden }
    val byName = Comparator<ExplorerEntry> { a, b -> naturalOrder.compare(a.name, b.name) }
    val base: Comparator<ExplorerEntry> = when (s.sortBy) {
        SortBy.NAME -> byName
        SortBy.DATE -> compareBy<ExplorerEntry> { it.modTime }.then(byName)
        SortBy.SIZE -> compareBy<ExplorerEntry> { if (it.isDir) it.childCount.toLong() else it.size }.then(byName)
        SortBy.TYPE -> compareBy<ExplorerEntry> { FileKinds.extOf(it.name) }.then(byName)
    }
    val ordered = if (s.descending) base.reversed() else base
    return shown.sortedWith(if (s.foldersFirst) compareByDescending<ExplorerEntry> { it.isDir }.then(ordered) else ordered)
}

internal fun parentOf(path: String) = path.trimEnd('/').substringBeforeLast('/', "").ifBlank { "/" }

internal fun copyText(context: Context, text: String) {
    runCatching {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("path", text))
    }
}

internal enum class DestOp { COPY, MOVE, EXTRACT }

internal data class DestRequest(
    val op: DestOp,
    val entries: List<ExplorerEntry>,
    val side: ExplorerSide,
    val connection: String = ai.antigem.data.local.RustPublicServices.editorConnectionScope(),
    val marker: String? = if (side == ExplorerSide.BRIDGE) ai.antigem.data.local.RustPublicServices.homeMutationMarker(entries.map { it.path }) else null
)

/** One tab of the Files screen: a folder on the bridge's machine or (server / PC) this phone. */
internal data class ExplorerTabState(val id: Long, val side: ExplorerSide, val path: String)

private var tabIds = 0L
internal fun nextTabId() = ++tabIds

/** The bridge's machine as the tab names it: server in remote mode, app-internal in local mode. */
internal fun bridgeTabName(context: Context): String =
    if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
        context.getString(R.string.git_hub_screen_server)
    } else {
        context.getString(R.string.workspace_storage_internal)
    }

internal fun phoneTabName(context: Context): String =
    if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
        context.getString(R.string.workspace_file_this_phone)
    } else {
        context.getString(R.string.workspace_storage_external)
    }

internal fun localStorageHint(context: Context, side: ExplorerSide): String? =
    if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) null
    else if (side == ExplorerSide.BRIDGE) context.getString(R.string.workspace_storage_internal_hint)
    else context.getString(R.string.workspace_storage_external_hint)

internal data class PendingConflict(val names: List<String>, val move: Boolean, val run: (ConflictPolicy) -> Unit)

internal class FileExplorerState(
    val stateKey: String,
    val context: Context,
    val scope: CoroutineScope,
    val snackbar: SnackbarHostState,
    private val settingsState: State<ExplorerSettings>,
    private val projectsState: State<List<ProjectItem>>,
    initialPath: String?,
    inDialog: Boolean,
    allowPhoneTab: Boolean,
    initialSide: ExplorerSide,
    allowHomeDestination: Boolean,
    showClipboard: Boolean,
    saveFileName: String?,
    onClose: () -> Unit,
    onConfirmFolder: ((String) -> Unit)?,
    onPickFile: ((ExplorerEntry) -> Unit)?,
    onPickFiles: ((List<ExplorerEntry>) -> Unit)?,
    onSave: ((folder: String, name: String) -> Unit)?,
    onOpenedInIde: (() -> Unit)?,
    onOpenFolderInIde: ((String) -> Unit)?,
    onProjectCreated: ((ProjectItem) -> Unit)?,
    onConfirmFolderAt: ((String, ExplorerSide) -> Unit)?
) {
    var inDialog: Boolean = inDialog
    var allowPhoneTab: Boolean = allowPhoneTab
    var allowHomeDestination: Boolean = allowHomeDestination
    var showClipboard: Boolean = showClipboard
    var onClose: () -> Unit = onClose
    var onConfirmFolder: ((String) -> Unit)? = onConfirmFolder
    var onPickFile: ((ExplorerEntry) -> Unit)? = onPickFile
    var onPickFiles: ((List<ExplorerEntry>) -> Unit)? = onPickFiles
    var onSave: ((folder: String, name: String) -> Unit)? = onSave
    var onOpenedInIde: (() -> Unit)? = onOpenedInIde
    var onOpenFolderInIde: ((String) -> Unit)? = onOpenFolderInIde
    var onProjectCreated: ((ProjectItem) -> Unit)? = onProjectCreated
    var onConfirmFolderAt: ((String, ExplorerSide) -> Unit)? = onConfirmFolderAt

    val settings: ExplorerSettings get() = settingsState.value
    val projects: List<ProjectItem> get() = projectsState.value

    // Explicit phone-side pickers and local folder dialogs can switch between app-internal and external storage.
    val isRemote: Boolean get() = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
    val phoneTab: Boolean get() = allowPhoneTab && (isRemote || inDialog)

    // ----- tabs (the Files screen): each its own folder. Server / PC: always, starting with the bridge's machine and this
    // phone. Phone-only: turned on with the toolbar button. Pickers (dialogs) show the two sides as plain tabs instead.
    val multiTab: Boolean get() = allowPhoneTab && !inDialog
    val tabsKey: String get() = stateKey + if (phoneTab) ":remote" else ":local"

    var tabMode by mutableStateOf(multiTab && (phoneTab || ExplorerPrefs.tabMode(stateKey)))
    val tabs = mutableStateListOf<ExplorerTabState>()
    var activeTab by mutableIntStateOf(0)

    init {
        if (multiTab) {
            val (saved, active) = ExplorerPrefs.tabs(tabsKey)
            saved.forEach { (sideName, p) ->
                val sd = runCatching { ExplorerSide.valueOf(sideName) }.getOrNull()
                if (sd != null && (phoneTab || sd == ExplorerSide.BRIDGE)) tabs.add(ExplorerTabState(nextTabId(), sd, p))
            }
            if (tabs.isEmpty()) {
                tabs.add(ExplorerTabState(nextTabId(), ExplorerSide.BRIDGE, ExplorerPrefs.lastPath(stateKey) ?: "~"))
                if (phoneTab) tabs.add(ExplorerTabState(nextTabId(), ExplorerSide.PHONE, ExplorerPrefs.lastPath("$stateKey:phone") ?: "~"))
            }
            activeTab = active.coerceIn(0, tabs.lastIndex)
            if (!tabMode && tabs.size > 1) {
                val keep = tabs[activeTab]
                tabs.clear()
                tabs.add(keep)
                activeTab = 0
            }
        }
    }

    val showTabs: Boolean get() = multiTab && tabMode

    var side by mutableStateOf(
        if (multiTab && tabs.isNotEmpty()) tabs[activeTab].side
        else if (phoneTab) initialSide
        else ExplorerSide.BRIDGE
    )

    fun src(): ExplorerSource = ExplorerSource.of(side)
    fun keyOf(s: ExplorerSide) = if (s == ExplorerSide.PHONE) "$stateKey:phone" else stateKey

    // the IDE edits files on the bridge's machine: not this phone's (on the phone tab)
    val ideAvailable: Boolean get() = onOpenedInIde != null && side == ExplorerSide.BRIDGE

    // ----- listing state -----
    var path by mutableStateOf(
        initialPath?.takeIf { it.isNotBlank() }
            ?: tabs.getOrNull(activeTab)?.path?.takeIf { multiTab }
            ?: ExplorerPrefs.lastPath(keyOf(side))
            ?: "~"
    )
    var home by mutableStateOf("")
    var entries by mutableStateOf<List<ExplorerEntry>>(emptyList())
    var loaded by mutableStateOf(false)
    var loading by mutableStateOf(false)
    var refreshing by mutableStateOf(false)
    var listingGeneration by mutableStateOf(0L)
    var listedConnection by mutableStateOf<String?>(null)
    var listedMarker by mutableStateOf<String?>(null)
    var searchGeneration by mutableStateOf(0L)
    var listingJob by mutableStateOf<Job?>(null)
    var searchJob by mutableStateOf<Job?>(null)
    var loadError by mutableStateOf<String?>(null)
    val history = mutableStateListOf<String>()

    // ----- interaction state -----
    val selected = mutableStateMapOf<String, ExplorerEntry>()
    val selecting: Boolean get() = selected.isNotEmpty()
    var searching by mutableStateOf(false)
    var query by mutableStateOf("")
    var deep by mutableStateOf(false)
    var deepSearchError by mutableStateOf<String?>(null)
    var deepResults by mutableStateOf<List<ExplorerEntry>?>(null)
    var deepLoading by mutableStateOf(false)
    var deepTruncated by mutableStateOf(false)
    var busy by mutableStateOf<String?>(null)
    var busyProgress by mutableStateOf<Float?>(null)
    var busyTransferDetail by mutableStateOf<String?>(null)
    var busyTransferJob by mutableStateOf<Job?>(null)
    var saveName by mutableStateOf(saveFileName ?: "")
    var contentScrolled by mutableStateOf(false)

    // ----- sheets & dialogs -----
    var menuOpen by mutableStateOf(false)
    var selMenuOpen by mutableStateOf(false)
    var placesOpen by mutableStateOf(false)
    var dockPage by mutableStateOf(FileDockPage.HOME)
    var roots by mutableStateOf<List<ExplorerRoot>>(emptyList())
    var viewOptionsOpen by mutableStateOf(false)
    var createOpen by mutableStateOf(false)
    var newIsDir by mutableStateOf<Boolean?>(null)
    var newProjectOpen by mutableStateOf(false)
    var actionsFor by mutableStateOf<ExplorerEntry?>(null)
    var openWithFor by mutableStateOf<ExplorerEntry?>(null)
    var deleteTargets by mutableStateOf<List<ExplorerEntry>?>(null)
    var renameTarget by mutableStateOf<ExplorerEntry?>(null)
    var compressTargets by mutableStateOf<List<ExplorerEntry>?>(null)
    var detailsFor by mutableStateOf<ExplorerEntry?>(null)
    var archiveFor by mutableStateOf<ExplorerEntry?>(null)
    var destRequest by mutableStateOf<DestRequest?>(null)
    var conflict by mutableStateOf<PendingConflict?>(null)
    var notText by mutableStateOf<Pair<ExplorerEntry, String>?>(null)
    var markdownDoc by mutableStateOf<Pair<String, String>?>(null)
    var imageView by mutableStateOf<Pair<String, String>?>(null)
    var confirmOverwrite by mutableStateOf<String?>(null)
    var nativePreview by mutableStateOf<NativeArtifactPreview?>(null)

    val pickingFolder: Boolean
        get() = onConfirmFolder != null && onPickFile == null && onPickFiles == null && onSave == null

    val cutPaths: Set<String>
        get() = if (ExplorerClipboard.move && ExplorerClipboard.side == side && ExplorerClipboard.isCurrent()) {
            ExplorerClipboard.entries.map { it.path }.toSet()
        } else {
            emptySet()
        }

    val isStandaloneExplorer: Boolean
        get() = !inDialog && onSave == null && onConfirmFolder == null && onPickFiles == null

    val hasActiveClipboard: Boolean
        get() = showClipboard && ExplorerClipboard.entries.isNotEmpty()

    val showFloatingBottomDock: Boolean
        get() = isStandaloneExplorer && !selecting && !searching && loaded && !hasActiveClipboard && busy == null

    val isProjectsPage: Boolean
        get() = showFloatingBottomDock && !phoneTab && dockPage == FileDockPage.PROJECTS

    fun snack(msg: String) {
        ai.antigem.ui.components.AppToastHelper.showToast(msg)
    }

    fun listingIsCurrent(): Boolean = loaded && !loading && (side == ExplorerSide.PHONE ||
        (listedConnection == ai.antigem.data.local.RustPublicServices.editorConnectionScope() &&
            listedMarker == ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(path))))

    fun checkListing(): Boolean {
        if (listingIsCurrent()) return true
        snack("文件目录已切换或正在加载，请刷新后重新选择。")
        return false
    }

    suspend fun readListing(target: String, requestedSide: ExplorerSide, connection: String, marker: String?) =
        kotlinx.coroutines.coroutineScope {
            listingJob?.cancel()
            val request = currentCoroutineContext()[Job]
            listingJob = request
            try {
                if (requestedSide == ExplorerSide.BRIDGE) FileExplorerApi.listScoped(target, connection, marker)
                else PhoneSource.list(target)
            } finally {
                if (listingJob === request) listingJob = null
            }
        }

    suspend fun load(target: String, pushFrom: String?): Boolean {
        if (inDialog && !allowHomeDestination && (target.startsWith("/@agclio-guest/") ||
                ai.antigem.data.local.RustPublicServices.isReadOnlyTermuxPath(target))) {
            snack("此选择器仅支持共享项目目录，请切换至共享项目。")
            return false
        }
        val generation = ++listingGeneration
        val requestedSide = side
        val requestedConnection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
        val requestedMarker = if (requestedSide == ExplorerSide.BRIDGE && target != "~" && target.isNotBlank())
            ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(target)) else null
        loading = true
        refreshing = false
        val res = try {
            readListing(target, requestedSide, requestedConnection, requestedMarker)
        } finally {
            if (generation == listingGeneration) loading = false
        }
        if (generation != listingGeneration || requestedSide != side)
            throw CancellationException("目录请求已被替换")
        if (requestedSide == ExplorerSide.BRIDGE && requestedConnection != ai.antigem.data.local.RustPublicServices.editorConnectionScope()) {
            entries = emptyList()
            selected.clear()
            loaded = false
            loadError = "文件连接已切换，请重新打开目录。"
            throw CancellationException("文件连接已切换")
        }
        if (requestedMarker != null && requestedMarker != ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(target))) {
            loaded = false
            entries = emptyList()
            selected.clear()
            loadError = "HOME 已切换，请重新打开目录。"
            throw CancellationException("HOME 已切换")
        }
        res.onSuccess { l ->
            listedConnection = requestedConnection
            listedMarker = if (requestedSide == ExplorerSide.BRIDGE) ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(l.path)) else null
            if (pushFrom != null && pushFrom != l.path) history.add(pushFrom)
            path = l.path
            home = l.home
            entries = l.entries
            loadError = null
            loaded = true
            selected.clear()
            ExplorerPrefs.setLastPath(keyOf(side), l.path)
            if (multiTab && activeTab in tabs.indices) {
                tabs[activeTab] = tabs[activeTab].copy(side = side, path = l.path)
                ExplorerPrefs.setTabs(tabsKey, tabs.map { it.side.name to it.path }, activeTab)
            }
            ExplorerPrefs.addRecentFolder(l.path)
        }.onFailure {
            val message = it.message?.takeIf { detail -> detail.isNotBlank() }
                ?: context.getString(R.string.workspace_file_cannot_open_folder)
            if (!loaded) loadError = message else snack(message)
        }
        return res.isSuccess
    }

    fun invalidateSearch() {
        searchJob?.cancel()
        searchJob = null
        searchGeneration++
        deepSearchError = null
        deepLoading = false
    }

    fun go(target: String) {
        invalidateSearch()
        if (searching) { searching = false; query = ""; deepResults = null }
        scope.launch { load(target, pushFrom = if (loaded) path else null) }
    }

    fun reload(silent: Boolean = true) {
        scope.launch {
            if (loading || listingJob?.isActive == true) return@launch
            val generation = ++listingGeneration
            val requestedSide = side
            val requestedPath = path
            val requestedConnection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
            val requestedMarker = if (requestedSide == ExplorerSide.BRIDGE && requestedPath != "~" && requestedPath.isNotBlank())
                ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(requestedPath)) else null
            if (!silent) refreshing = true
            val keep = selected.keys.toSet()
            try {
                val result = readListing(requestedPath, requestedSide, requestedConnection, requestedMarker)
                if (generation != listingGeneration || requestedSide != side || requestedPath != path) return@launch
                if (requestedSide == ExplorerSide.BRIDGE && requestedConnection != ai.antigem.data.local.RustPublicServices.editorConnectionScope()) {
                    entries = emptyList()
                    selected.clear()
                    loaded = false
                    loadError = "文件连接已切换，请重新打开目录。"
                    return@launch
                }
                if (requestedMarker != null && requestedMarker != ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(requestedPath))) {
                    loaded = false
                    entries = emptyList()
                    selected.clear()
                    loadError = "HOME 已切换，请重新打开目录。"
                    return@launch
                }
                result.onSuccess { l ->
                    listedConnection = requestedConnection
                    listedMarker = if (requestedSide == ExplorerSide.BRIDGE) ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(l.path)) else null
                    entries = l.entries
                    home = l.home
                    loadError = null
                    loaded = true
                    selected.keys.retainAll(keep.intersect(l.entries.map { it.path }.toSet()))
                }.onFailure {
                    val message = it.message?.takeIf { detail -> detail.isNotBlank() }
                        ?: context.getString(R.string.workspace_file_refresh_failed)
                    if (!loaded) loadError = message else if (!silent) snack(message)
                }
            } finally {
                if (generation == listingGeneration) refreshing = false
            }
        }
    }

    /** Shows [to] in [folder] (a fresh listing: selection, history and search start over). */
    fun show(to: ExplorerSide, folder: String) {
        invalidateSearch()
        listingJob?.cancel()
        listingGeneration++
        loading = false
        refreshing = false
        side = to
        selected.clear()
        history.clear()
        searching = false; query = ""; deepResults = null; deep = false
        loaded = false
        loadError = null
        entries = emptyList()
        path = folder
        scope.launch { if (!load(folder, null) && folder != "~") load("~", null) }
    }

    /** Shows the other side, in the folder it showed last (the pickers' two tabs). */
    fun switchSide(to: ExplorerSide) {
        if (to == side || busy != null) return
        show(to, ExplorerPrefs.lastPath(keyOf(to)) ?: "~")
    }

    fun saveTabs() = ExplorerPrefs.setTabs(tabsKey, tabs.map { it.side.name to it.path }, activeTab)

    fun openTab(i: Int) {
        if (busy != null || i == activeTab || i !in tabs.indices) return
        activeTab = i
        saveTabs()
        show(tabs[i].side, tabs[i].path)
    }

    /** A new tab on [on]: the folder on screen when it is the same side, else that side's last folder. */
    fun addTab(on: ExplorerSide) {
        if (busy != null) return
        val folder = if (on == side) path else tabs.lastOrNull { it.side == on }?.path ?: ExplorerPrefs.lastPath(keyOf(on)) ?: "~"
        tabs.add(ExplorerTabState(nextTabId(), on, folder))
        openTab(tabs.lastIndex)
    }

    fun closeTab(i: Int) {
        if (busy != null || tabs.size <= 1 || i !in tabs.indices) return
        val wasActive = i == activeTab
        tabs.removeAt(i)
        if (wasActive) { activeTab = -1; openTab(i.coerceAtMost(tabs.lastIndex)) }
        else { if (i < activeTab) activeTab--; saveTabs() }
    }

    /** Phone-only mode's toolbar button: tabs on, or back to one folder (the one on screen). */
    fun setTabsOn(on: Boolean) {
        tabMode = on
        ExplorerPrefs.setTabMode(stateKey, on)
        if (!on && tabs.size > 1) {
            val keep = tabs.getOrNull(activeTab) ?: ExplorerTabState(nextTabId(), side, path)
            tabs.clear(); tabs.add(keep); activeTab = 0; saveTabs()
        }
    }

    fun goBack(): Boolean {
        if (busy != null) return true
        invalidateSearch()
        val prev = history.removeLastOrNull() ?: return false
        scope.launch { load(prev, pushFrom = null) }
        return true
    }

    fun rustFileProgress(target: ExplorerSide): Boolean =
        target == ExplorerSide.BRIDGE && !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()

    suspend fun fileProgress(): (FsTransferProgress) -> Unit {
        val operation = currentCoroutineContext()[Job]
        return { p ->
            scope.launch {
                if (busyTransferJob === operation && operation?.isActive == true) {
                    val bytes = android.text.format.Formatter.formatShortFileSize(context, p.bytesCopied)
                    val items = if (p.total > 0) p.processed.toString() + "/" + p.total
                        else p.processed.toString() + " 项"
                    busyTransferDetail = items + " · " + bytes
                }
            }
        }
    }

    fun runOp(label: String, op: suspend () -> FsResult, cancelable: Boolean = false, after: suspend (FsResult) -> Unit = {}) {
        if (busy != null || !checkListing()) return
        scope.launch {
            busy = label
            busyProgress = null
            busyTransferDetail = null
            busyTransferJob = if (cancelable) currentCoroutineContext()[Job] else null
            val r = try {
                op()
            } catch (cancelled: CancellationException) {
                if (cancelable) {
                    snack("已请求取消传输；已完成的文件保留，请刷新目录确认。")
                    reload()
                }
                throw cancelled
            } catch (failure: Exception) {
                FsResult(false, error = failure.message ?: "文件操作失败")
            } finally {
                busy = null
                busyProgress = null
                busyTransferDetail = null
                busyTransferJob = null
            }
            reload()
            val err = r.error
            if (!r.ok && err != null) snack(err)
            after(r)
        }
    }

    // ----- opening -----

    fun openExternal(e: ExplorerEntry, chooser: Boolean = false) {
        if (busy != null) return
        scope.launch {
            busy = context.getString(R.string.workspace_file_prepare, e.name)
            busyProgress = null
            val uri = FileOpener.uriFor(context, e.path, e.size, local = side == ExplorerSide.PHONE) { busyProgress = it }
            busy = null
            uri.onSuccess { FileOpener.view(context, it, e.name, chooser)?.let(::snack) }
                .onFailure { snack(it.message ?: context.getString(R.string.workspace_file_could_not_open, e.name)) }
        }
    }

    /** "Share" in the Open with sheet: sends the file to another app. */
    fun shareOne(e: ExplorerEntry) {
        if (busy != null) return
        scope.launch {
            busy = context.getString(R.string.workspace_file_prepare, e.name)
            busyProgress = null
            val uri = FileOpener.uriFor(context, e.path, e.size, local = side == ExplorerSide.PHONE) { busyProgress = it }
            busy = null
            uri.onSuccess { FileOpener.share(context, listOf(it to e.name))?.let(::snack) }
                .onFailure { snack(it.message ?: context.getString(R.string.workspace_file_could_not_share, e.name)) }
        }
    }

    fun openInIde(e: ExplorerEntry, force: Boolean = false) {
        scope.launch {
            busy = context.getString(R.string.workspace_file_opening, e.name)
            val r = try {
                if (side == ExplorerSide.PHONE) IdeFileLauncher.openLocal(e.path, e.name, e.size, e.kind.isTextual, force = force)
                else IdeFileLauncher.open(e.path, e.name, e.size, force)
            } finally { busy = null }
            when (r) {
                is IdeFileLauncher.Outcome.Opened -> onOpenedInIde?.invoke()
                is IdeFileLauncher.Outcome.NeedsConfirm -> notText = e to r.mimeType
                is IdeFileLauncher.Outcome.Failed -> snack(r.message)
            }
        }
    }

    fun preview(e: ExplorerEntry) {
        if (e.kind == FileKind.VIDEO || e.kind == FileKind.IMAGE) {
            if (busy != null) return
            val local = side == ExplorerSide.PHONE
            scope.launch {
                busy = context.getString(R.string.workspace_file_prepare, e.name)
                busyProgress = null
                val result = try {
                    FileOpener.uriFor(context, e.path, e.size, local = local) { busyProgress = it }
                } finally { busy = null; busyProgress = null }
                result.onSuccess { uri ->
                    if (e.kind == FileKind.VIDEO) ai.antigem.ui.components.FullscreenVideo.play(context, uri.toString(), e.name)
                    else imageView = uri.toString() to e.name
                }.onFailure { snack(it.message ?: context.getString(R.string.workspace_file_could_not_open, e.name)) }
            }
        } else if (e.kind == FileKind.PDF || FileKinds.extOf(e.name) == "apk") {
            scope.launch {
                busy = context.getString(R.string.workspace_file_prepare, e.name)
                busyProgress = null
                val result = try { FileOpener.materialize(context, e.path, e.size, local = side == ExplorerSide.PHONE) { busyProgress = it } } finally { busy = null }
                result.onSuccess { nativePreview = NativeArtifactPreview(it, e.name, e.kind) }
                    .onFailure { snack(it.message ?: context.getString(R.string.workspace_file_could_not_open, e.name)) }
            }
        } else if (e.kind == FileKind.MARKDOWN) {
            scope.launch {
                busy = context.getString(R.string.workspace_file_opening, e.name)
                val content = if (side == ExplorerSide.PHONE) runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { java.io.File(e.path).readText() } }.getOrNull()
                    else IdeApiClient.readFile(e.path)
                busy = null
                if (content == null) snack(context.getString(R.string.workspace_file_cannot_read, e.name)) else markdownDoc = e.path to content
            }
        } else {
            archiveFor = e
        }
    }

    fun perform(e: ExplorerEntry, choice: OpenChoice) {
        if (!checkListing()) return
        when (choice) {
            OpenChoice.IDE -> if (ideAvailable) openInIde(e) else openExternal(e)
            OpenChoice.EXTERNAL -> openExternal(e)
            OpenChoice.PREVIEW -> preview(e)
            OpenChoice.SHARE -> shareOne(e)
        }
    }

    fun openEntry(e: ExplorerEntry) {
        if (!checkListing()) return
        when {
            e.isDir -> go(e.path)
            onPickFiles != null -> onPickFiles?.invoke(listOf(e))
            onPickFile != null -> onPickFile?.invoke(e)
            onSave != null -> saveName = e.name
            else -> {
                val remembered = ExplorerPrefs.rememberedChoice(FileKinds.extOf(e.name))
                if (remembered != null && (remembered != OpenChoice.IDE || ideAvailable)) perform(e, remembered) else openWithFor = e
            }
        }
    }

    fun toggle(e: ExplorerEntry) {
        if (selected.containsKey(e.path)) selected.remove(e.path) else selected[e.path] = e
    }

    // ----- file operations -----

    /**
     * Copies / moves [items] (on [from]) into [dest] (on [to]). Between this phone and the bridge's machine the files
     * stream across; on one side the side does it itself.
     */
    fun transfer(
        items: List<ExplorerEntry>,
        dest: String,
        move: Boolean,
        policy: ConflictPolicy?,
        from: ExplorerSide = side,
        to: ExplorerSide = side
    ) {
        if (items.isEmpty()) return
        val connection = ai.antigem.data.local.RustPublicServices.editorConnectionScope()
        val sourceMarker = if (from == ExplorerSide.BRIDGE) ai.antigem.data.local.RustPublicServices.homeMutationMarker(items.map { it.path }) else null
        val destMarker = if (to == ExplorerSide.BRIDGE) ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(dest)) else null
        fun stillCurrent() = (from == ExplorerSide.PHONE && to == ExplorerSide.PHONE) ||
            (connection == ai.antigem.data.local.RustPublicServices.editorConnectionScope() &&
                (from != ExplorerSide.BRIDGE || sourceMarker == ai.antigem.data.local.RustPublicServices.homeMutationMarker(items.map { it.path })) &&
                (to != ExplorerSide.BRIDGE || destMarker == ai.antigem.data.local.RustPublicServices.homeMutationMarker(listOf(dest))))
        scope.launch {
            val across = from != to
            if (!stillCurrent()) { snack("文件所属环境已切换，请重新选择。"); return@launch }
            if (policy == null) {
                val destNames = if (dest == path && to == side) entries.map { it.name }.toSet()
                else ExplorerSource.of(to).list(dest).getOrNull()?.entries?.map { it.name }?.toSet().orEmpty()
                val clashes = items.filter { it.name in destNames && (across || parentOf(it.path) != dest.trimEnd('/')) }
                if (clashes.isNotEmpty()) {
                    conflict = PendingConflict(clashes.map { it.name }, move) { p ->
                        conflict = null
                        if (stillCurrent()) transfer(items, dest, move, p, from, to)
                        else snack("文件所属环境已切换，请重新选择。")
                    }
                    return@launch
                }
            }
            val n = items.size
            val noun = if (n == 1) "\"${items.first().name}\"" else context.getString(R.string.workspace_file_items, n)
            val where = if (!across) "" else if (to == ExplorerSide.PHONE) context.getString(R.string.workspace_file_to_phone) else context.getString(R.string.workspace_file_to_bridge, bridgeTabName(context))
            val streaming = !across && rustFileProgress(to)
            runOp(if (move) context.getString(R.string.workspace_file_moving, noun, where) else context.getString(R.string.workspace_file_copying, noun, where), {
                if (!stillCurrent()) FsResult(false, error = "文件所属环境已切换，请重新选择。")
                else if (across) CrossTransfer.run(from, items, dest, move, policy ?: ConflictPolicy.RENAME) { busyProgress = it }
                else if (streaming) FileExplorerApi.transfer(items.map { it.path }, dest, move, policy ?: ConflictPolicy.RENAME, fileProgress())
                else ExplorerSource.of(to).transfer(items.map { it.path }, dest, move, policy ?: ConflictPolicy.RENAME)
            }, cancelable = streaming) { r ->
                if (r.ok) {
                    if (ExplorerClipboard.entries.map { it.path }.toSet() == items.map { it.path }.toSet()) ExplorerClipboard.clear()
                    val place = if (dest == path && to == side) context.getString(R.string.workspace_file_here)
                    else context.getString(R.string.workspace_file_to_folder, dest.trimEnd('/').substringAfterLast('/'))
                    val device = when {
                        !across -> ""
                        to == ExplorerSide.PHONE -> context.getString(R.string.workspace_file_on_this_phone)
                        else -> context.getString(R.string.workspace_file_on_bridge, bridgeTabName(context))
                    }
                    val message = if (move) R.string.workspace_file_move_here_complete else R.string.workspace_file_copy_here_complete
                    snack(context.getString(message, noun, place, device))
                } else if (r.count > 0) {
                    snack(context.getString(R.string.workspace_file_partial_operation, r.count, r.failed, r.error ?: ""))
                }
            }
        }
    }

    fun shareEntries(items: List<ExplorerEntry>) {
        val files = items.filter { !it.isDir }
        if (files.isEmpty()) { snack(context.getString(R.string.workspace_file_folder_share)); return }
        scope.launch {
            busy = context.getString(R.string.workspace_file_preparing_share)
            val uris = files.mapNotNull { f -> FileOpener.uriFor(context, f.path, f.size, local = side == ExplorerSide.PHONE).getOrNull()?.let { it to f.name } }
            busy = null
            if (uris.isEmpty()) snack(context.getString(R.string.workspace_file_share_prepare_failed)) else FileOpener.share(context, uris)?.let(::snack)
        }
    }

    fun extract(e: ExplorerEntry, targetDir: String?) {
        val source = src()
        val streaming = rustFileProgress(side)
        runOp(context.getString(R.string.workspace_file_extracting, e.name), {
            if (streaming) FileExplorerApi.extract(e.path, targetDir, fileProgress())
            else source.extract(e.path, targetDir)
        }, cancelable = streaming) { r ->
            val extractedPath = r.path
            if (r.ok && extractedPath != null) {
                val res = snackbar.showSnackbar(context.getString(R.string.workspace_file_extracted, r.count), actionLabel = context.getString(R.string.workspace_file_snackbar_open), withDismissAction = true, duration = SnackbarDuration.Long)
                if (res == SnackbarResult.ActionPerformed) go(extractedPath)
            }
        }
    }

    fun startDeepSearch() {
        if (!checkListing() || query.isBlank()) return
        invalidateSearch()
        val generation = searchGeneration
        val directoryGeneration = listingGeneration
        val searchSide = side
        val directory = path
        val needle = query.trim()
        val connection = listedConnection
        val marker = listedMarker
        val hidden = settings.showHidden
        deepLoading = true
        searchJob = scope.launch {
            try {
                val result = if (searchSide == ExplorerSide.BRIDGE)
                    FileExplorerApi.searchScoped(directory, needle, hidden, connection, marker)
                else PhoneSource.search(directory, needle, hidden)
                if (generation == searchGeneration && directoryGeneration == listingGeneration &&
                    searchSide == side && directory == path && needle == query.trim() &&
                    searching && deep && listingIsCurrent()) {
                    result.onSuccess { deepResults = it.first; deepTruncated = it.second }
                        .onFailure { deepSearchError = it.message?.takeIf { message -> message.isNotBlank() } ?: context.getString(R.string.workspace_file_search_failed) }
                }
            } finally {
                if (generation == searchGeneration) deepLoading = false
            }
        }
    }
}

@Composable
internal fun rememberFileExplorerState(
    stateKey: String,
    initialPath: String?,
    inDialog: Boolean,
    allowPhoneTab: Boolean,
    initialSide: ExplorerSide,
    allowHomeDestination: Boolean,
    showClipboard: Boolean,
    saveFileName: String?,
    onClose: () -> Unit,
    onConfirmFolder: ((String) -> Unit)?,
    onPickFile: ((ExplorerEntry) -> Unit)?,
    onPickFiles: ((List<ExplorerEntry>) -> Unit)?,
    onSave: ((folder: String, name: String) -> Unit)?,
    onOpenedInIde: (() -> Unit)?,
    onOpenFolderInIde: ((String) -> Unit)?,
    onProjectCreated: ((ProjectItem) -> Unit)?,
    onConfirmFolderAt: ((String, ExplorerSide) -> Unit)?
): FileExplorerState {
    val context = LocalContext.current
    remember { ExplorerPrefs.init(context); PhoneSource.init(context) }
    val scope = rememberCoroutineScope()
    val snackbar = ai.antigem.ui.components.LocalSnackbarHostState.current ?: remember { SnackbarHostState() }
    val settingsState = ExplorerPrefs.settings.collectAsState()
    val projectsState = IdeDaemonManager.projects.collectAsState()

    val state = remember {
        FileExplorerState(
            stateKey = stateKey,
            context = context,
            scope = scope,
            snackbar = snackbar,
            settingsState = settingsState,
            projectsState = projectsState,
            initialPath = initialPath,
            inDialog = inDialog,
            allowPhoneTab = allowPhoneTab,
            initialSide = initialSide,
            allowHomeDestination = allowHomeDestination,
            showClipboard = showClipboard,
            saveFileName = saveFileName,
            onClose = onClose,
            onConfirmFolder = onConfirmFolder,
            onPickFile = onPickFile,
            onPickFiles = onPickFiles,
            onSave = onSave,
            onOpenedInIde = onOpenedInIde,
            onOpenFolderInIde = onOpenFolderInIde,
            onProjectCreated = onProjectCreated,
            onConfirmFolderAt = onConfirmFolderAt
        )
    }

    remember(saveFileName) {
        state.saveName = saveFileName ?: ""
        true
    }

    state.inDialog = inDialog
    state.allowPhoneTab = allowPhoneTab
    state.allowHomeDestination = allowHomeDestination
    state.showClipboard = showClipboard
    state.onClose = onClose
    state.onConfirmFolder = onConfirmFolder
    state.onPickFile = onPickFile
    state.onPickFiles = onPickFiles
    state.onSave = onSave
    state.onOpenedInIde = onOpenedInIde
    state.onOpenFolderInIde = onOpenFolderInIde
    state.onProjectCreated = onProjectCreated
    state.onConfirmFolderAt = onConfirmFolderAt

    return state
}
