package ai.antigem.ui.files

import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsProgress

import ai.antigem.ui.designsystem.DsActivityIndicator

import ai.antigem.theme.AppMotion

import ai.antigem.ui.components.rememberStoragePermission

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.core.view.WindowCompat
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsActionItem

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import ai.antigem.ui.components.bounceWhenNotScrollable
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.ui.designsystem.DsModalDialog
import androidx.compose.ui.window.DialogProperties
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.files.*
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.MarkdownDocViewerModal
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsIconKind
import ai.antigem.ui.designsystem.DsSelectionAction
import ai.antigem.ui.designsystem.DsSelectionToolbar
import ai.antigem.ui.designsystem.DsTopBar
import ai.antigem.ui.designsystem.DsLoadingRow
import ai.antigem.ui.designsystem.DsPresetChip
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.DsSearchField
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.dsGroupedCanvasColor
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import ai.antigem.ui.designsystem.DsCircleIconButton
import ai.antigem.ui.designsystem.DsFloatingPopover
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import ai.antigem.ui.designsystem.DsProgressRing

/** Files picked with Copy / Cut, shared by every explorer (copy in the Files screen, paste in a picker). */
object ExplorerClipboard {
    val entries = mutableStateListOf<ExplorerEntry>()
    var move by mutableStateOf(false)
    /** Which side they are on (this phone, or the bridge's machine): pasting on the other side copies across. */
    var side by mutableStateOf(ExplorerSide.BRIDGE)
    private var connection: String? = null
    private var homeMarker: String? = null

    fun isCurrent(): Boolean = side == ExplorerSide.PHONE ||
        (connection == ai.antigem.data.local.RustPublicServices.editorConnectionScope() &&
            homeMarker == ai.antigem.data.local.RustPublicServices.homeMutationMarker(entries.map { it.path }))

    fun set(list: List<ExplorerEntry>, move: Boolean, side: ExplorerSide = ExplorerSide.BRIDGE) {
        entries.clear()
        entries.addAll(list)
        this.move = move
        this.side = side
        connection = if (side == ExplorerSide.BRIDGE) ai.antigem.data.local.RustPublicServices.editorConnectionScope() else null
        homeMarker = if (side == ExplorerSide.BRIDGE) ai.antigem.data.local.RustPublicServices.homeMutationMarker(list.map { it.path }) else null
    }

    fun clear() { entries.clear(); connection = null; homeMarker = null }
}

private val naturalOrder = Comparator<String> { a, b ->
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

private fun arrange(list: List<ExplorerEntry>, s: ExplorerSettings): List<ExplorerEntry> {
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

private fun parentOf(path: String) = path.trimEnd('/').substringBeforeLast('/', "").ifBlank { "/" }

private fun copyText(context: Context, text: String) {
    runCatching {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("path", text))
    }
}

private enum class DestOp { COPY, MOVE, EXTRACT }

private data class DestRequest(val op: DestOp, val entries: List<ExplorerEntry>, val side: ExplorerSide,
    val connection: String = ai.antigem.data.local.RustPublicServices.editorConnectionScope(),
    val marker: String? = if (side == ExplorerSide.BRIDGE) ai.antigem.data.local.RustPublicServices.homeMutationMarker(entries.map { it.path }) else null
)

/** One tab of the Files screen: a folder on the bridge's machine or (server / PC) this phone. */
private data class ExplorerTabState(val id: Long, val side: ExplorerSide, val path: String)

private var tabIds = 0L
private fun nextTabId() = ++tabIds

/** The side the explorer on screen shows (thumbnails and dialogs read files from it). */
val LocalExplorerSide = staticCompositionLocalOf { ExplorerSide.BRIDGE }

/** The bridge's machine as the tab names it: server in remote mode, app-internal in local mode. */
private fun bridgeTabName(context: Context): String =
    if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
        context.getString(R.string.git_hub_screen_server)
    } else {
        context.getString(R.string.workspace_storage_internal)
    }

private fun phoneTabName(context: Context): String =
    if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) {
        context.getString(R.string.workspace_file_this_phone)
    } else {
        context.getString(R.string.workspace_storage_external)
    }

private fun localStorageHint(context: Context, side: ExplorerSide): String? =
    if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) null
    else if (side == ExplorerSide.BRIDGE) context.getString(R.string.workspace_storage_internal_hint)
    else context.getString(R.string.workspace_storage_external_hint)

private data class PendingConflict(val names: List<String>, val move: Boolean, val run: (ConflictPolicy) -> Unit)

/**
 * The file explorer. One component serves the Files screen and every picker:
 * - [onConfirmFolder]: a "choose this folder" bar (open as project, pick a destination, import shared files here)
 * - [onPickFile]: tapping a file picks it
 * - [onPickFiles]: tapping a file picks it; a long press selects several, picked together with [pickFilesLabel]
 * - [onSave]: a file name field and a "Save here" bar
 * - [onOpenedInIde] / [onOpenFolderInIde]: the IDE options, and what happens after a file or folder is opened there
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileExplorer(
    stateKey: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    initialPath: String? = null,
    isVisible: Boolean = true,
    inDialog: Boolean = false,
    title: String? = null,
    confirmLabel: String = stringResource(R.string.workspace_file_choose_folder),
    onConfirmFolder: ((String) -> Unit)? = null,
    onPickFile: ((ExplorerEntry) -> Unit)? = null,
    onPickFiles: ((List<ExplorerEntry>) -> Unit)? = null,
    pickFilesLabel: String = stringResource(R.string.workspace_file_pick),
    saveFileName: String? = null,
    onSave: ((folder: String, name: String) -> Unit)? = null,
    onOpenedInIde: (() -> Unit)? = null,
    onOpenFolderInIde: ((String) -> Unit)? = null,
    onProjectCreated: ((ProjectItem) -> Unit)? = null,
    showClipboard: Boolean = true,
    /** Server mode: a "This phone" tab next to the bridge machine's files (copy and move between them). */
    allowPhoneTab: Boolean = false,
    initialSide: ExplorerSide = ExplorerSide.BRIDGE,
    /** Like [onConfirmFolder], with the side the chosen folder is on (a destination picker with both tabs). */
    onConfirmFolderAt: ((String, ExplorerSide) -> Unit)? = null,
    allowHomeDestination: Boolean = false
) {
    val context = LocalContext.current
    remember { ExplorerPrefs.init(context); PhoneSource.init(context) }
    // Explicit phone-side pickers and local folder dialogs can switch between app-internal and external storage.
    val isRemote = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode
    val phoneTab = allowPhoneTab && (isRemote || inDialog)

    // ----- tabs (the Files screen): each its own folder. Server / PC: always, starting with the bridge's machine and this
    // phone. Phone-only: turned on with the toolbar button. Pickers (dialogs) show the two sides as plain tabs instead.
    val multiTab = allowPhoneTab && !inDialog
    val tabsKey = stateKey + if (phoneTab) ":remote" else ":local"
    var tabMode by remember { mutableStateOf(multiTab && (phoneTab || ExplorerPrefs.tabMode(stateKey))) }
    val tabs = remember { mutableStateListOf<ExplorerTabState>() }
    var activeTab by remember { mutableIntStateOf(0) }
    remember {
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
            if (!tabMode && tabs.size > 1) { val keep = tabs[activeTab]; tabs.clear(); tabs.add(keep); activeTab = 0 }
        }
        true
    }
    val showTabs = multiTab && tabMode

    var side by remember { mutableStateOf(if (multiTab && tabs.isNotEmpty()) tabs[activeTab].side else if (phoneTab) initialSide else ExplorerSide.BRIDGE) }
    fun src(): ExplorerSource = ExplorerSource.of(side)
    fun keyOf(s: ExplorerSide) = if (s == ExplorerSide.PHONE) "$stateKey:phone" else stateKey
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val snackbar = ai.antigem.ui.components.LocalSnackbarHostState.current ?: remember { SnackbarHostState() }
    val settings by ExplorerPrefs.settings.collectAsState()
    val projects by IdeDaemonManager.projects.collectAsState()
    // the IDE edits files on the bridge's machine: not this phone's (on the phone tab)
    val ideAvailable = onOpenedInIde != null && side == ExplorerSide.BRIDGE

    // ----- listing state -----
    var path by remember {
        mutableStateOf(initialPath?.takeIf { it.isNotBlank() } ?: tabs.getOrNull(activeTab)?.path?.takeIf { multiTab } ?: ExplorerPrefs.lastPath(keyOf(side)) ?: "~")
    }
    var home by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<ExplorerEntry>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var listingGeneration by remember { mutableStateOf(0L) }
    var listedConnection by remember { mutableStateOf<String?>(null) }
    var listedMarker by remember { mutableStateOf<String?>(null) }
    var searchGeneration by remember { mutableStateOf(0L) }
    var listingJob by remember { mutableStateOf<Job?>(null) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    val history = remember { mutableStateListOf<String>() }

    // ----- interaction state -----
    val selected = remember { mutableStateMapOf<String, ExplorerEntry>() }
    val selecting = selected.isNotEmpty()
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var deep by remember { mutableStateOf(false) }
    var deepSearchError by remember { mutableStateOf<String?>(null) }
    var deepResults by remember { mutableStateOf<List<ExplorerEntry>?>(null) }
    var deepLoading by remember { mutableStateOf(false) }
    var deepTruncated by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }
    var busyProgress by remember { mutableStateOf<Float?>(null) }
    var busyTransferDetail by remember { mutableStateOf<String?>(null) }
    var busyTransferJob by remember { mutableStateOf<Job?>(null) }
    var saveName by remember(saveFileName) { mutableStateOf(saveFileName ?: "") }

    // ----- sheets & dialogs -----
    var menuOpen by remember { mutableStateOf(false) }
    var selMenuOpen by remember { mutableStateOf(false) }
    var placesOpen by remember { mutableStateOf(false) }
    var roots by remember { mutableStateOf<List<ExplorerRoot>>(emptyList()) }
    var viewOptionsOpen by remember { mutableStateOf(false) }
    var createOpen by remember { mutableStateOf(false) }
    var newIsDir by remember { mutableStateOf<Boolean?>(null) }
    var newProjectOpen by remember { mutableStateOf(false) }
    var actionsFor by remember { mutableStateOf<ExplorerEntry?>(null) }
    var openWithFor by remember { mutableStateOf<ExplorerEntry?>(null) }
    var deleteTargets by remember { mutableStateOf<List<ExplorerEntry>?>(null) }
    var renameTarget by remember { mutableStateOf<ExplorerEntry?>(null) }
    var compressTargets by remember { mutableStateOf<List<ExplorerEntry>?>(null) }
    var detailsFor by remember { mutableStateOf<ExplorerEntry?>(null) }
    var archiveFor by remember { mutableStateOf<ExplorerEntry?>(null) }
    var destRequest by remember { mutableStateOf<DestRequest?>(null) }
    var conflict by remember { mutableStateOf<PendingConflict?>(null) }
    var notText by remember { mutableStateOf<Pair<ExplorerEntry, String>?>(null) }
    var markdownDoc by remember { mutableStateOf<Pair<String, String>?>(null) }
    var imageView by remember { mutableStateOf<Pair<String, String>?>(null) }
    var confirmOverwrite by remember { mutableStateOf<String?>(null) }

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

    LaunchedEffect(isVisible) {
        if (!isVisible) return@LaunchedEffect
        // a pending "open this folder" request does the first load itself
        if (!loaded && ExplorerNav.request.value?.first == stateKey) return@LaunchedEffect
        if (!loaded) {
            if (!load(path, null) && path != "~") {
                // the remembered folder is gone: start at home and say why
                val missing = path
                if (load("~", null)) snack(context.getString(R.string.workspace_file_missing_home, missing))
            }
        } else {
            reload()
        }
    }

    // "Show in Files" and similar requests from elsewhere in the app
    val navRequest by ExplorerNav.request.collectAsState()
    LaunchedEffect(navRequest) {
        val (key, target) = navRequest ?: return@LaunchedEffect
        if (key != stateKey) return@LaunchedEffect
        ExplorerNav.consume()
        // "Show in Files" points at the bridge's machine: a tab on it (with tabs), or the bridge side
        if (side != ExplorerSide.BRIDGE) {
            val t = tabs.indexOfFirst { it.side == ExplorerSide.BRIDGE }
            if (multiTab && t >= 0) { activeTab = t; saveTabs() }
            side = ExplorerSide.BRIDGE; history.clear(); loaded = false
        }
        if (!loaded) path = target
        val from = if (loaded) path else null
        // consume() just changed navRequest, which cancels this effect: load in the explorer's own scope
        scope.launch {
            if (load(target, pushFrom = from)) return@launch
            snack(context.getString(R.string.workspace_file_cannot_open, target))
            // nothing shown yet: fall back to home instead of an empty screen
            if (!loaded && target != "~") load("~", null)
        }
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

    var nativePreview by remember { mutableStateOf<NativeArtifactPreview?>(null) }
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
            onPickFiles != null -> onPickFiles(listOf(e))
            onPickFile != null -> onPickFile(e)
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
        items: List<ExplorerEntry>, dest: String, move: Boolean, policy: ConflictPolicy?,
        from: ExplorerSide = side, to: ExplorerSide = side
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

    val pickingFolder = onConfirmFolder != null && onPickFile == null && onPickFiles == null && onSave == null
    val shown = remember(entries, settings, pickingFolder) {
        arrange(entries, if (pickingFolder) settings.copy(foldersFirst = true) else settings)
    }
    val visible: List<ExplorerEntry> = remember(searching, deep, deepResults, query, shown) {
        when {
            searching && deep -> deepResults.orEmpty()
            searching && query.isNotBlank() -> {
                val needle = query.trim()
                shown.filter { it.name.contains(needle, ignoreCase = true) }
            }
            else -> shown
        }
    }
    val cutPaths = if (ExplorerClipboard.move && ExplorerClipboard.side == side && ExplorerClipboard.isCurrent()) ExplorerClipboard.entries.map { it.path }.toSet() else emptySet()
    val crumbs = remember(path, home) { crumbsFor(path, home) }
    val folderName = crumbs.lastOrNull()?.label ?: path
    val existingNames = remember(entries) { entries.map { it.name }.toSet() }

    BackHandler(enabled = isVisible && (selecting || searching || history.isNotEmpty() || inDialog)) {
        when {
            selecting -> selected.clear()
            searching -> { searching = false; query = ""; deepResults = null; deep = false }
            goBack() -> Unit
            else -> onClose()
        }
    }

    val isStandaloneExplorer = !inDialog && onSave == null && onConfirmFolder == null && onPickFiles == null
    val hasActiveClipboard = showClipboard && ExplorerClipboard.entries.isNotEmpty()
    val showFloatingBottomDock = isStandaloneExplorer && !selecting && !searching && loaded && !hasActiveClipboard && busy == null
    var contentScrolled by remember { mutableStateOf(false) }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {},
        topBar = {
            Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)) {
                Column(Modifier.fillMaxWidth().statusBarsPadding()) {
                    when {
                        selecting && onPickFiles != null -> {
                            val pickable = visible.filter { !it.isDir }
                            val files = selected.values.filter { !it.isDir }
                            PickSelectionBar(
                                count = files.size,
                                label = pickFilesLabel,
                                allSelected = files.size == pickable.size && pickable.isNotEmpty(),
                                onClear = { selected.clear() },
                                onSelectAll = { if (files.size == pickable.size) selected.clear() else pickable.forEach { selected[it.path] = it } },
                                onPick = { selected.clear(); onPickFiles(files) }
                            )
                        }
                        selecting -> SelectionBar(
                            count = selected.size,
                            allSelected = selected.size == visible.size && visible.isNotEmpty(),
                            scrolled = contentScrolled,
                            onClear = { selected.clear() },
                            onSelectAll = { if (selected.size == visible.size) selected.clear() else visible.forEach { selected[it.path] = it } }
                        )
                        searching -> SearchBar(
                            query = query,
                            folderName = folderName,
                            deep = deep,
                            onQuery = { query = it; invalidateSearch(); if (deep) deepResults = null },
                            onBack = { invalidateSearch(); searching = false; query = ""; deepResults = null; deep = false },
                            onDeep = { d ->
                                invalidateSearch()
                                deep = d
                                deepResults = null
                                if (d && query.isNotBlank()) startDeepSearch()
                            },
                            onSubmit = {
                                focusManager.clearFocus()
                                if (query.isNotBlank()) {
                                    deep = true
                                    startDeepSearch()
                                }
                            }
                        )
                        else -> Column(Modifier.fillMaxWidth()) {
                            if (title != null) {
                                Text(
                                    title,
                                    style = AgclioDesign.typography.sectionTitle,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(
                                        start = AgclioDesign.spacing.screenHorizontal,
                                        end = AgclioDesign.spacing.screenHorizontal,
                                        top = AgclioDesign.spacing.xs
                                    )
                                )
                            }
                            DsTopBar(
                                title = folderName,
                                navigationIcon = if (inDialog && history.isEmpty()) DsRoundedIcons.Close else DsRoundedIcons.Back,
                                navigationDescription = stringResource(R.string.agent_approval_panel_back),
                                onNavigateBack = { if (!goBack()) onClose() },
                                scrolled = contentScrolled
                            ) {
                                if (!showFloatingBottomDock) {
                                    DsIconButton(
                                        icon = DsRoundedIcons.Search,
                                        label = stringResource(R.string.browser_screen_search),
                                        onClick = { searching = true },
                                        tint = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                DsIconButton(
                                    icon = if (settings.grid) DsRoundedIcons.List else DsRoundedIcons.Grid,
                                    label = if (settings.grid) stringResource(R.string.file_explorer_list_view) else stringResource(R.string.file_explorer_grid_view),
                                    onClick = { ExplorerPrefs.update { it.copy(grid = !it.grid) } },
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                                Box {
                                    DsIconButton(
                                        icon = DsRoundedIcons.More,
                                        label = stringResource(R.string.text_selection_more),
                                        onClick = { viewOptionsOpen = false; menuOpen = true },
                                        tint = MaterialTheme.colorScheme.onSurface
                                    )
                                    DsAnchoredPopup(
                                        expanded = menuOpen,
                                        onDismissRequest = { menuOpen = false; viewOptionsOpen = false },
                                        fitContent = true
                                    ) {
                                        if (viewOptionsOpen) {
                                            var remembered by remember { mutableIntStateOf(ExplorerPrefs.rememberedExtensions().size) }
                                            ViewOptionsContent(
                                                settings, pickingFolder,
                                                onChange = { ExplorerPrefs.update(it) },
                                                rememberedCount = remembered,
                                                onForgetChoices = { ExplorerPrefs.forgetChoices(); remembered = 0; snack(context.getString(R.string.workspace_file_open_with_cleared)) }
                                            )
                                        } else {
                                            DsActionItem(text = { Text(stringResource(R.string.file_explorer_new_folder)) }, leadingIcon = { Icon(DsRoundedIcons.FolderAdd, null) }, onClick = { menuOpen = false; newIsDir = true })
                                            DsActionItem(text = { Text(stringResource(R.string.file_explorer_new_file)) }, leadingIcon = { Icon(DsRoundedIcons.Add, null) }, onClick = { menuOpen = false; newIsDir = false })
                                            if (onProjectCreated != null && side == ExplorerSide.BRIDGE) {
                                                DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_project_from_template)) }, leadingIcon = { Icon(DsRoundedIcons.Rocket, null) }, onClick = { menuOpen = false; newProjectOpen = true })
                                            }
                                            DsHairlineDivider()
                                            if (multiTab && !phoneTab) {
                                                DsActionItem(
                                                    text = { Text(if (tabMode) stringResource(R.string.file_explorer_turn_off_tabs) else stringResource(R.string.file_explorer_open_folders_in_tabs)) },
                                                    leadingIcon = { Icon(DsRoundedIcons.Tabs, null) },
                                                    trailingIcon = { DsCheckbox(checked = tabMode, onCheckedChange = null) },
                                                    onClick = { setTabsOn(!tabMode) }
                                                )
                                            }
                                            if (!pickingFolder) DsActionItem(text = { Text(stringResource(R.string.claude_providers_page_select_all)) }, leadingIcon = { Icon(DsRoundedIcons.SelectAll, null) }, onClick = { menuOpen = false; visible.forEach { selected[it.path] = it } })
                                            DsActionItem(
                                                text = { Text(stringResource(R.string.file_explorer_show_hidden_files)) },
                                                leadingIcon = { Icon(if (settings.showHidden) DsRoundedIcons.Eye else DsRoundedIcons.EyeOff, null) },
                                                trailingIcon = { DsCheckbox(checked = settings.showHidden, onCheckedChange = null) },
                                                onClick = { ExplorerPrefs.update { it.copy(showHidden = !it.showHidden) } }
                                            )
                                            DsActionItem(text = { Text(stringResource(R.string.file_explorer_sort_view)) }, leadingIcon = { Icon(DsRoundedIcons.Sort, null) }, onClick = { viewOptionsOpen = true })
                                            DsActionItem(text = { Text(stringResource(R.string.agent_sheet_ui_refresh)) }, leadingIcon = { Icon(DsRoundedIcons.Refresh, null) }, onClick = { menuOpen = false; reload(silent = false) })
                                            DsHairlineDivider()
                                            if (onOpenFolderInIde != null && side == ExplorerSide.BRIDGE) {
                                                DsActionItem(text = { Text(stringResource(R.string.file_explorer_open_this_folder_in_ide)) }, leadingIcon = { Icon(DsRoundedIcons.Code, null) }, onClick = { menuOpen = false; onOpenFolderInIde(path) })
                                            }
                                            DsActionItem(text = { Text(stringResource(R.string.file_explorer_copy_folder_path)) }, leadingIcon = { Icon(DsRoundedIcons.Link, null) }, onClick = { menuOpen = false; copyText(context, path); snack(context.getString(R.string.workspace_file_path_copied)) })
                                            DsActionItem(text = { Text(stringResource(R.string.file_explorer_folder_details)) }, leadingIcon = { Icon(DsRoundedIcons.About, null) }, onClick = {
                                                menuOpen = false
                                                detailsFor = ExplorerEntry(name = path.trimEnd('/').substringAfterLast('/').ifBlank { "/" }, path = path, isDir = true, childCount = entries.size)
                                            })
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (showTabs && !selecting && !searching) {
                        FolderTabs(
                            tabs = tabs.map { t ->
                                val label = when {
                                    t.path == "~" -> if (t.side == ExplorerSide.PHONE) stringResource(R.string.workspace_file_phone) else stringResource(R.string.workspace_file_home)
                                    t.side == ExplorerSide.PHONE && t.path.trimEnd('/') == PhoneSource.home -> stringResource(R.string.workspace_file_internal_storage)
                                    else -> t.path.trimEnd('/').substringAfterLast('/').ifBlank { "/" }
                                }
                                FolderTab(t.id, label, t.side)
                            },
                            active = activeTab,
                            showSides = phoneTab,
                            bridgeName = bridgeTabName(context),
                            onOpen = ::openTab,
                            onClose = ::closeTab,
                            onAdd = ::addTab
                        )
                    } else if (phoneTab && !multiTab && !selecting && !searching && !showFloatingBottomDock) {
                        SideTabs(
                            side = side,
                            bridgeName = bridgeTabName(context),
                            phoneName = phoneTabName(context),
                            bridgeIcon = if (isRemote) DsRoundedIcons.Monitor else DsRoundedIcons.Folder,
                            enabled = busy == null
                        ) { switchSide(it) }
                    }
                    if (!searching) {
                        BreadcrumbBar(
                            crumbs = crumbs,
                            onPlaces = {
                                placesOpen = true
                                scope.launch { roots = src().roots().second }
                            },
                            onCrumb = { c -> if (c.path != path) go(c.path) },
                            onCopyPath = { copyText(context, path); snack(context.getString(R.string.workspace_file_path_copied)) }
                        )
                    }
                    val transferProgress = busyProgress.takeIf { busy != null }
                    when {
                        transferProgress != null -> DsProgress(progress = transferProgress, modifier = Modifier.fillMaxWidth())
                        busy == null && (loading || deepLoading) -> DsLoadingRow(
                            label = stringResource(R.string.explorer_dialogs_reading),
                            modifier = Modifier.fillMaxWidth()
                        )
                        else -> DsHairlineDivider()
                    }
                }
            }
        },
        bottomBar = {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding()) {
                AnimatedVisibility(busy != null, enter = AppMotion.Transitions.expand(AgclioDesign.reducedMotion), exit = AppMotion.Transitions.collapse(AgclioDesign.reducedMotion)) {
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(AgclioDesign.radii.md))
                            .background(MaterialTheme.colorScheme.inverseSurface)
                    ) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            DsActivityIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.inverseOnSurface)
                            Spacer(Modifier.width(12.dp))
                            Text(
                                (busy ?: "") + (busyTransferDetail?.let { "  " + it } ?: busyProgress?.let { "  ${(it * 100).toInt()}%" } ?: ""),
                                modifier = Modifier.weight(1f),
                                color = MaterialTheme.colorScheme.inverseOnSurface, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            if (busyTransferJob != null) {
                                DsButton(
                                    text = stringResource(R.string.accounts_ui_cancel),
                                    onClick = { busyTransferJob?.cancel() },
                                    kind = DsButtonKind.TEXT,
                                    containerColor = MaterialTheme.colorScheme.inverseOnSurface.copy(alpha = 0.14f),
                                    contentColor = MaterialTheme.colorScheme.inverseOnSurface
                                )
                            }
                        }
                    }
                }
                if (selecting && onPickFiles == null) {
                    val sel = selected.values.toList()
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = AgclioDesign.spacing.sm)
                    ) {
                        DsSelectionToolbar(
                            visible = true,
                            actions = listOf(
                                DsSelectionAction(
                                    icon = DsIconKind.Copy,
                                    label = stringResource(R.string.copy_text),
                                    onClick = {
                                        ExplorerClipboard.set(sel, move = false, side)
                                        selected.clear()
                                        snack(if (phoneTab) context.getString(R.string.workspace_file_copied_tabs) else context.getString(R.string.workspace_file_copied))
                                    }
                                ),
                                DsSelectionAction(
                                    icon = DsIconKind.Cut,
                                    label = stringResource(R.string.file_explorer_cut),
                                    onClick = {
                                        ExplorerClipboard.set(sel, move = true, side)
                                        selected.clear()
                                        snack(if (phoneTab) context.getString(R.string.workspace_file_cut_tabs) else context.getString(R.string.workspace_file_cut))
                                    }
                                ),
                                DsSelectionAction(
                                    icon = DsIconKind.Share,
                                    label = stringResource(R.string.share_text),
                                    onClick = { shareEntries(sel) }
                                ),
                                DsSelectionAction(
                                    icon = DsIconKind.Delete,
                                    label = stringResource(R.string.browser_screen_delete),
                                    destructive = true,
                                    onClick = { deleteTargets = sel }
                                ),
                                DsSelectionAction(
                                    icon = DsIconKind.More,
                                    label = stringResource(R.string.text_selection_more),
                                    onClick = { selMenuOpen = true }
                                )
                            )
                        )
                        Box(Modifier.align(Alignment.TopEnd)) {
                            DsAnchoredPopup(expanded = selMenuOpen, onDismissRequest = { selMenuOpen = false }, fitContent = true) {
                                DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_compress_to_zip)) }, leadingIcon = { Icon(DsRoundedIcons.FolderArchive, null) }, onClick = { selMenuOpen = false; compressTargets = sel })
                                DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_copy_to)) }, leadingIcon = { Icon(DsRoundedIcons.Copy, null) }, onClick = { selMenuOpen = false; destRequest = DestRequest(DestOp.COPY, sel, side) })
                                DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_move_to)) }, leadingIcon = { Icon(DsRoundedIcons.FolderMove, null) }, onClick = { selMenuOpen = false; destRequest = DestRequest(DestOp.MOVE, sel, side) })
                                if (sel.size == 1) {
                                    DsActionItem(text = { Text(stringResource(R.string.agy_cloud_ui_rename)) }, leadingIcon = { Icon(DsRoundedIcons.Edit, null) }, onClick = { selMenuOpen = false; renameTarget = sel.first() })
                                    DsActionItem(text = { Text(stringResource(R.string.explorer_dialogs_details)) }, leadingIcon = { Icon(DsRoundedIcons.About, null) }, onClick = { selMenuOpen = false; detailsFor = sel.first() })
                                }
                                DsActionItem(text = { Text(stringResource(R.string.file_explorer_copy_paths)) }, leadingIcon = { Icon(DsRoundedIcons.Link, null) }, onClick = {
                                    selMenuOpen = false; copyText(context, sel.joinToString("\n") { it.path }); snack(context.getString(R.string.workspace_file_paths_copied))
                                })
                            }
                        }
                    }
                }
                if (showClipboard && ExplorerClipboard.entries.isNotEmpty() && !selecting) {
                    // files from the other tab can be pasted here only where that tab exists (and not into a picker)
                    val clipSide = ExplorerClipboard.side
                    val pasteable = clipSide == side || phoneTab
                    ClipboardBar(
                        count = ExplorerClipboard.entries.size,
                        firstName = ExplorerClipboard.entries.first().name,
                        move = ExplorerClipboard.move,
                        enabled = busy == null && loaded && pasteable,
                        fromLabel = if (clipSide == side) null else if (clipSide == ExplorerSide.PHONE) stringResource(R.string.workspace_file_from_phone) else stringResource(R.string.workspace_file_from_bridge, bridgeTabName(context)),
                        onPaste = {
                            if (!ExplorerClipboard.isCurrent()) {
                                ExplorerClipboard.clear()
                                snack("剪贴板所属连接或 HOME 已切换，请重新选择文件。")
                            } else transfer(ExplorerClipboard.entries.toList(), path, ExplorerClipboard.move, null, from = clipSide, to = side)
                        },
                        onCancel = { ExplorerClipboard.clear() }
                    )
                }
                if (onSave != null && !selecting) {
                    SaveBar(
                        name = saveName,
                        folderName = folderName,
                        onName = { saveName = it },
                        enabled = loaded && saveName.isNotBlank() && !saveName.contains('/'),
                        onSave = {
                            val n = saveName.trim()
                            val folder = path
                            // checked now, not against the listing from when the folder was opened (a file may have
                            // been created there since: an earlier save, the agent, another app)
                            if (checkListing()) scope.launch {
                                val generation = listingGeneration
                                val result = if (side == ExplorerSide.BRIDGE)
                                    FileExplorerApi.listScoped(folder, listedConnection, listedMarker)
                                else PhoneSource.list(folder)
                                if (generation != listingGeneration || folder != path || !checkListing()) return@launch
                                result.onSuccess { listing ->
                                    if (listing.entries.any { it.name == n }) confirmOverwrite = n else onSave(folder, n)
                                }.onFailure { snack(it.message ?: "无法检查目标文件是否已存在。") }
                            }
                        }
                    )
                } else if (onConfirmFolder != null && !selecting) {
                    ConfirmFolderBar(
                        folderName = folderName,
                        path = path,
                        label = confirmLabel,
                        storageHint = localStorageHint(context, side),
                        enabled = loaded && busy == null
                    ) {
                        if (checkListing()) {
                            if (onConfirmFolderAt != null) onConfirmFolderAt(path, side) else onConfirmFolder(path)
                        }
                    }
                }
            }
        },
        floatingActionButton = {
            AnimatedVisibility(!selecting && !searching && loaded && !showFloatingBottomDock, enter = AppMotion.Transitions.selectionEnter(AgclioDesign.reducedMotion), exit = AppMotion.Transitions.selectionExit(AgclioDesign.reducedMotion)) {
                DsCircleIconButton(
                    icon = DsRoundedIcons.Add,
                    contentDescription = stringResource(R.string.workspace_folder_browser_dialog_create),
                    onClick = { createOpen = true },
                    size = 44.dp,
                    containerColor = dsHighContrastFill(),
                    contentColor = dsOnHighContrastFill(),
                    border = null
                )
            }
        }
    ) { padding ->
        CompositionLocalProvider(LocalExplorerSide provides side) {
        Box(Modifier.fillMaxSize().padding(padding)) {
            val storageGranted by rememberStoragePermission()
            val storageOk = side != ExplorerSide.PHONE || storageGranted
            var previousStorageAccess by remember(side) { mutableStateOf(storageOk) }
            LaunchedEffect(storageOk) {
                if (storageOk && !previousStorageAccess) reload(silent = false)
                previousStorageAccess = storageOk
            }
            when {
                !storageOk -> EmptyState(
                    DsRoundedIcons.Device, "允许访问这台手机的文件",
                    "Agclio 需要「所有文件访问权限」才能显示和复制这台手机的存储内容。"
                ) {
                    DsButton(
                        text = stringResource(R.string.app_permissions_dialog_allow),
                        onClick = { ai.antigem.data.local.AppStoragePermissionManager.requestStoragePermission(context) }
                    )
                }
                !loaded && loadError == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    DsLoadingRow(label = stringResource(R.string.explorer_dialogs_reading))
                }
                !loaded -> EmptyState(DsRoundedIcons.FolderOpen, "无法打开当前目录", loadError ?: "") {
                    DsButton(
                        text = stringResource(R.string.file_explorer_go_home),
                        onClick = { scope.launch { loadError = null; load("~", null) } },
                        kind = DsButtonKind.SECONDARY
                    )
                }
                searching && deep && deepLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    DsLoadingRow(label = stringResource(R.string.file_explorer_searching_all_subfolders_of, folderName.toString()))
                }
                searching && deep && deepSearchError != null -> Box(
                    Modifier.fillMaxWidth().padding(AgclioDesign.spacing.md)
                ) {
                    DsHintBanner(text = deepSearchError.orEmpty(), tone = DsStatusTone.DANGER)
                }
                searching && visible.isEmpty() && query.isNotBlank() -> EmptyState(
                    DsRoundedIcons.SearchOff, "没有匹配项",
                    if (deep) "在 $folderName 下面没有名为「$query」的内容。" else "这个文件夹里没有内容。按键盘上的搜索键可以在所有子文件夹里查找。",
                    kind = DsEmptyStateKind.SEARCH
                )
                visible.isEmpty() && !searching -> EmptyState(
                    DsRoundedIcons.FolderOpen,
                    if (entries.isEmpty()) "这个文件夹是空的" else "这里只有隐藏文件",
                    if (entries.isEmpty()) "点 + 新建文件或文件夹。" else "在菜单里打开「显示隐藏文件」就能看到它们。"
                )
                else -> Box(Modifier.fillMaxSize()) {
                    // iOS bounce at both ends, also when the folder fits on screen. Pull-to-refresh rides on it:
                    // pulling down past the top only bounces, until the pull passes refreshPullPx; letting go then refreshes.
                    val listBounce = ai.antigem.ui.components.rememberBouncyOverscrollEffect()
                    val refreshPullPx = with(LocalDensity.current) { 72.dp.toPx() }
                    val currentRefreshing by rememberUpdatedState(refreshing)
                    val currentReload by rememberUpdatedState { reload(silent = false) }
                    DisposableEffect(listBounce, refreshPullPx) {
                        listBounce.onPullReleased = { dy -> if (dy >= refreshPullPx && !currentRefreshing) currentReload() }
                        onDispose { listBounce.onPullReleased = null }
                    }
                    val pullArmed by remember(listBounce, refreshPullPx) { derivedStateOf { listBounce.offsetY >= refreshPullPx } }
                    val haptics = LocalHapticFeedback.current
                    LaunchedEffect(pullArmed) { if (pullArmed) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove) }

                    val folders = visible.count { it.isDir }
                    val files = visible.size - folders
                    val summary = buildString {
                        append(if (folders == 1) "1 个文件夹" else "$folders 个文件夹")
                        append("  ·  ")
                        append(if (files == 1) "1 个文件" else "$files 个文件")
                        val bytes = visible.filter { !it.isDir }.sumOf { it.size }
                        if (bytes > 0) append("  ·  ${FileKinds.formatSize(bytes)}")
                        if (searching && deep && deepTruncated) append("  ·  还有更多结果未显示")
                    }
                    val rowClick: (ExplorerEntry) -> Unit = { e -> if (selecting) toggle(e) else openEntry(e) }
                    val rowLong: (ExplorerEntry) -> Unit = { e -> toggle(e) }
                    if (settings.grid) {
                        val gridState = rememberLazyGridState()
                        val gridCanScroll by remember(gridState) { derivedStateOf { gridState.canScrollForward || gridState.canScrollBackward } }
                        LaunchedEffect(gridState.canScrollBackward) { contentScrolled = gridState.canScrollBackward }
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(108.dp),
                            state = gridState,
                            contentPadding = PaddingValues(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 120.dp),
                            modifier = Modifier.fillMaxSize().bounceWhenNotScrollable(!gridCanScroll, listBounce),
                            userScrollEnabled = gridCanScroll,
                            overscrollEffect = listBounce
                        ) {
                            // one continuous grid: folders come first through the sort order, no section headers
                            items(visible, key = { it.path }) { e ->
                                EntryTile(
                                    e, selected.containsKey(e.path), selecting, settings.thumbnails,
                                    dimmed = pickingFolder && !e.isDir, cut = e.path in cutPaths,
                                    onClick = { rowClick(e) }, onLongClick = { rowLong(e) }
                                )
                            }
                            item(span = { GridItemSpan(maxLineSpan) }, key = "summary") { SummaryFooter(summary) }
                        }
                    } else {
                        val rowsState = rememberLazyListState()
                        val rowsCanScroll by remember(rowsState) { derivedStateOf { rowsState.canScrollForward || rowsState.canScrollBackward } }
                        LaunchedEffect(rowsState.canScrollBackward) { contentScrolled = rowsState.canScrollBackward }
                        LazyColumn(
                            Modifier.fillMaxSize().bounceWhenNotScrollable(!rowsCanScroll, listBounce),
                            state = rowsState,
                            contentPadding = PaddingValues(top = 4.dp, bottom = 120.dp),
                            userScrollEnabled = rowsCanScroll,
                            overscrollEffect = listBounce
                        ) {
                            // one continuous list: folders come first through the sort order, no section headers
                            items(visible, key = { it.path }) { e ->
                                EntryRow(
                                    e, selected.containsKey(e.path), selecting, settings.thumbnails,
                                    dimmed = pickingFolder && !e.isDir, cut = e.path in cutPaths,
                                    subtitleOverride = if (searching && deep) e.path.removePrefix(path).trim('/').substringBeforeLast('/', "").let { rel -> if (rel.isBlank()) entrySubtitle(e) else stringResource(R.string.workspace_file_search_in, rel) } else null,
                                    onClick = { rowClick(e) }, onLongClick = { rowLong(e) }, onMore = { actionsFor = e }
                                )
                            }
                            item(key = "summary") { SummaryFooter(summary) }
                        }
                    }

                    // Refresh indicator: sits in the gap the pull opens above the list, fills as the pull nears the
                    // threshold (haptic tick when reached), and spins at the top while refreshing.
                    if (refreshing || listBounce.offsetY > 1f) {
                        val pullFraction = (listBounce.offsetY / refreshPullPx).coerceIn(0f, 1f)
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .graphicsLayer {
                                    val size = 36.dp.toPx()
                                    val centered = (listBounce.offsetY - size) / 2f
                                    translationY = if (refreshing) maxOf(12.dp.toPx(), centered) else centered
                                    val shown = if (refreshing) 1f else pullFraction
                                    alpha = shown
                                    scaleX = 0.6f + 0.4f * shown
                                    scaleY = 0.6f + 0.4f * shown
                                }
                                .size(36.dp)
                                .shadow(3.dp, CircleShape)
                                .clip(CircleShape)
                                .background(dsGroupedCardColor())
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (refreshing) {
                                    DsActivityIndicator(Modifier.size(20.dp), strokeWidth = 2.5.dp)
                                } else {
                                    DsProgressRing(
                                        progress = pullFraction,
                                        diameter = 20.dp,
                                        strokeWidth = 2.5.dp,
                                        color = if (pullArmed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (showFloatingBottomDock) {
                val dockHeight = 58.dp
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    DsFloatingPopover(
                        modifier = Modifier.height(dockHeight),
                        cornerRadius = 999.dp,
                        contentPadding = PaddingValues(4.dp),
                        backdrop = true
                    ) {
                        Row(
                            modifier = Modifier.fillMaxHeight(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            if (phoneTab) {
                                val bridgeSelected = side == ExplorerSide.BRIDGE
                                val phoneSelected = side == ExplorerSide.PHONE
                                val switchFloatingSide: (ExplorerSide) -> Unit = { target ->
                                    if (target != side && busy == null) {
                                        if (showTabs) {
                                            val existing = tabs.indexOfFirst { it.side == target }
                                            if (existing >= 0) openTab(existing) else addTab(target)
                                        } else {
                                            switchSide(target)
                                        }
                                    }
                                }
                                FloatingExplorerTab(
                                    icon = if (isRemote) DsRoundedIcons.Monitor else DsRoundedIcons.Terminal,
                                    label = bridgeTabName(context),
                                    selected = bridgeSelected,
                                    enabled = busy == null,
                                    onClick = { switchFloatingSide(ExplorerSide.BRIDGE) }
                                )
                                FloatingExplorerTab(
                                    icon = DsRoundedIcons.Device,
                                    label = phoneTabName(context),
                                    selected = phoneSelected,
                                    enabled = busy == null,
                                    onClick = { switchFloatingSide(ExplorerSide.PHONE) }
                                )
                            } else {
                                val atHome = path == home || path == "~"
                                FloatingExplorerTab(
                                    icon = DsRoundedIcons.Home,
                                    label = stringResource(R.string.workspace_file_home),
                                    selected = atHome,
                                    enabled = busy == null,
                                    onClick = { if (!atHome) go("~") }
                                )
                                FloatingExplorerTab(
                                    icon = DsRoundedIcons.Folder,
                                    label = stringResource(R.string.agy_cloud_ui_projects),
                                    selected = !atHome,
                                    enabled = busy == null,
                                    onClick = {
                                        placesOpen = true
                                        scope.launch { roots = src().roots().second }
                                    }
                                )
                            }
                        }
                    }
                    DsFloatingPopover(
                        modifier = Modifier.size(dockHeight),
                        cornerRadius = 999.dp,
                        contentPadding = PaddingValues(0.dp),
                        backdrop = true
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(CircleShape)
                                .clickable(role = androidx.compose.ui.semantics.Role.Button) { searching = true },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = DsRoundedIcons.Search,
                                contentDescription = stringResource(R.string.browser_screen_search),
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
            }
        }
        }
    }

    // ---------------- sheets & dialogs ----------------

    if (placesOpen) {
        PlacesSheet(
            roots = if (inDialog && !allowHomeDestination) roots.filter { it.kind !in setOf("guest-home", "termux-home") } else roots,
            projects = projects, recent = ExplorerPrefs.recentFolders().filterNot { inDialog && !allowHomeDestination &&
                (it.startsWith("/@agclio-guest/") || ai.antigem.data.local.RustPublicServices.isReadOnlyTermuxPath(it)) }, currentPath = path,
            onPick = { placesOpen = false; go(it) }, onDismiss = { placesOpen = false }
        )
    }

    if (createOpen) {
        CreateSheet(
            allowProject = onProjectCreated != null && side == ExplorerSide.BRIDGE,
            onFolder = { createOpen = false; newIsDir = true },
            onFile = { createOpen = false; newIsDir = false },
            onProject = { createOpen = false; newProjectOpen = true },
            onDismiss = { createOpen = false }
        )
    }

    newIsDir?.let { isDir ->
        NameDialog(
            title = if (isDir) stringResource(R.string.workspace_file_new_folder) else stringResource(R.string.workspace_file_new_file),
            icon = if (isDir) DsRoundedIcons.FolderAdd else DsRoundedIcons.Add,
            initial = "",
            confirmLabel = stringResource(R.string.workspace_file_create),
            selectStem = false,
            existingNames = existingNames,
            helper = if (isDir) {
                val scopeHint = localStorageHint(context, side)
                if (scopeHint != null) stringResource(R.string.workspace_file_created_in_folder_scoped, folderName, scopeHint)
                else stringResource(R.string.workspace_file_created_in_folder, folderName)
            } else stringResource(R.string.workspace_file_needs_extension),
            onConfirm = { name ->
                val r = if (checkListing()) src().create(path, name, isDir) else FsResult(false, error = "目录已切换")
                if (r.ok) {
                    newIsDir = null
                    reload()
                    if (isDir) {
                        snack(context.getString(R.string.workspace_file_folder_created, name))
                    } else if (ideAvailable && onSave == null && onPickFile == null) {
                        scope.launch {
                            val res = snackbar.showSnackbar(context.getString(R.string.workspace_file_created, name), actionLabel = context.getString(R.string.workspace_file_snackbar_edit), withDismissAction = true)
                            if (res == SnackbarResult.ActionPerformed) openInIde(ExplorerEntry(name, r.path ?: "$path/$name", false))
                        }
                    } else snack(context.getString(R.string.workspace_file_created, name))
                    null
                } else r.error
            },
            onDismiss = { newIsDir = null }
        )
    }

    if (newProjectOpen && onProjectCreated != null) {
        NewProjectDialog(
            locationHint = localStorageHint(context, side),
            onCreate = { name, template ->
                val created = IdeApiClient.createProject(name = name, template = template, path = path)
                if (created != null) {
                    newProjectOpen = false
                    onProjectCreated(created)
                    null
                } else context.getString(R.string.workspace_file_create_project_failed)
            },
            onDismiss = { newProjectOpen = false }
        )
    }

    actionsFor?.let { e ->
        val close = { actionsFor = null }
        EntryActionsSheet(
            entry = e,
            caps = ActionCaps(ide = ideAvailable, openFolderInIde = onOpenFolderInIde != null && side == ExplorerSide.BRIDGE, pickFolder = onConfirmFolder != null),
            onDismiss = close,
            onOpen = { close(); openEntry(e) },
            onOpenWith = { close(); openWithFor = e },
            onOpenInIde = { close(); openInIde(e) },
            onOpenFolderInIde = { close(); onOpenFolderInIde?.invoke(e.path) },
            onShare = { close(); shareEntries(listOf(e)) },
            onCopy = { close(); ExplorerClipboard.set(listOf(e), move = false, side); snack(if (phoneTab) context.getString(R.string.workspace_file_copied_tabs) else context.getString(R.string.workspace_file_copied)) },
            onCut = { close(); ExplorerClipboard.set(listOf(e), move = true, side); snack(if (phoneTab) context.getString(R.string.workspace_file_cut_tabs) else context.getString(R.string.workspace_file_cut)) },
            onCopyTo = { close(); destRequest = DestRequest(DestOp.COPY, listOf(e), side) },
            onMoveTo = { close(); destRequest = DestRequest(DestOp.MOVE, listOf(e), side) },
            onRename = { close(); renameTarget = e },
            onDuplicate = { close(); transfer(listOf(e), parentOf(e.path), move = false, policy = ConflictPolicy.RENAME) },
            onCompress = { close(); compressTargets = listOf(e) },
            onExtractHere = { close(); extract(e, null) },
            onExtractTo = { close(); destRequest = DestRequest(DestOp.EXTRACT, listOf(e), side) },
            onViewArchive = { close(); archiveFor = e },
            onCopyPath = { close(); copyText(context, e.path); snack(context.getString(R.string.workspace_file_path_copied)) },
            onDetails = { close(); detailsFor = e },
            onDelete = { close(); deleteTargets = listOf(e) }
        )
    }

    imageView?.let { (uri, name) ->
        ai.antigem.ui.components.FullScreenImageDialog(imageUrl = uri, title = name, onDismiss = { imageView = null })
    }

    nativePreview?.let { NativeArtifactPreviewDialog(it, onDismiss = { nativePreview = null }) }

    openWithFor?.let { e ->
        OpenWithSheet(
            entry = e,
            ideAvailable = ideAvailable,
            nativeDocumentPreview = true,
            onChoose = { choice, rememberIt ->
                openWithFor = null
                if (rememberIt) {
                    ExplorerPrefs.rememberChoice(FileKinds.extOf(e.name), choice)
                    snack(".${FileKinds.extOf(e.name)} 文件现在用「${choice.label}」打开。可在「排序与视图」里修改。")
                }
                perform(e, choice)
            },
            onDismiss = { openWithFor = null }
        )
    }

    deleteTargets?.let { targets ->
        DeleteConfirmDialog(
            entries = targets,
            onDismiss = { deleteTargets = null },
            onConfirm = {
                deleteTargets = null
                val noun = if (targets.size == 1) "「${targets.first().name}」" else context.getString(R.string.workspace_file_items, targets.size)
                runOp(context.getString(R.string.workspace_file_delete_progress, noun), { src().delete(targets.map { it.path }) }) { r ->
                    // Do not discard tabs or clipboard entries for a failed deletion.
                    val deleted = if (r.ok) targets else targets.filter { it.path in r.completedPaths }
                    val gone = IdeDaemonManager.openTabs.value.map { it.path }
                        .filter { tab -> deleted.any { t -> tab == t.path || (t.isDir && tab.startsWith(t.path.trimEnd('/') + "/")) } }
                    gone.forEach { IdeDaemonManager.closeTab(it) }
                    ExplorerClipboard.entries.removeAll { c -> deleted.any { c.path == it.path || c.path.startsWith(it.path + "/") } }
                    if (r.ok) snack(context.getString(R.string.workspace_file_deleted, noun))
                    else if (r.count > 0) snack(context.getString(R.string.workspace_file_delete_partial, r.count, r.failed, r.error))
                }
            }
        )
    }

    renameTarget?.let { e ->
        NameDialog(
            title = stringResource(R.string.workspace_file_rename),
            icon = DsRoundedIcons.Edit,
            initial = e.name,
            confirmLabel = stringResource(R.string.workspace_file_rename),
            selectStem = !e.isDir,
            existingNames = existingNames,
            onConfirm = { name ->
                if (name == e.name) { renameTarget = null; null } else {
                    val r = if (checkListing()) src().rename(e.path, name) else FsResult(false, error = "目录已切换")
                    if (r.ok) {
                        renameTarget = null
                        val newPath = r.path ?: "${parentOf(e.path)}/$name"
                        IdeDaemonManager.renameTab(e.path, newPath, name)
                        reload()
                        snack(context.getString(R.string.workspace_file_renamed, name))
                        null
                    } else r.error
                }
            },
            onDismiss = { renameTarget = null }
        )
    }

    compressTargets?.let { targets ->
        val suggested = if (targets.size == 1) targets.first().name.substringBeforeLast('.').ifBlank { targets.first().name } + ".zip" else "$folderName.zip"
        NameDialog(
            title = if (targets.size == 1) stringResource(R.string.workspace_file_compress_one, targets.first().name) else stringResource(R.string.workspace_file_compress_multiple, targets.size),
            icon = DsRoundedIcons.FolderArchive,
            initial = suggested,
            confirmLabel = stringResource(R.string.workspace_file_compress),
            selectStem = true,
            existingNames = emptySet(),
            helper = stringResource(R.string.workspace_file_archive_saved_location, folderName),
            onConfirm = { name ->
                compressTargets = null
                val source = src()
                val destination = "$path/$name"
                val streaming = rustFileProgress(side)
                runOp(context.getString(R.string.workspace_file_compressing), {
                    if (streaming) FileExplorerApi.compress(targets.map { it.path }, destination, fileProgress())
                    else source.compress(targets.map { it.path }, destination)
                }, cancelable = streaming) { r ->
                    if (r.ok) snack(context.getString(R.string.workspace_file_archive_created, r.path?.substringAfterLast('/') ?: name, r.count))
                }
                null
            },
            onDismiss = { compressTargets = null }
        )
    }

    detailsFor?.let { e ->
        DetailsSheet(entry = e, onCopyPath = { copyText(context, it); snack(context.getString(R.string.workspace_file_path_copied)) }, onDismiss = { detailsFor = null }, side = side)
    }

    archiveFor?.let { e ->
        ArchiveSheet(
            entry = e,
            onExtractHere = { archiveFor = null; extract(e, null) },
            onExtractTo = { archiveFor = null; destRequest = DestRequest(DestOp.EXTRACT, listOf(e), side) },
            onDismiss = { archiveFor = null },
            side = side
        )
    }

    conflict?.let { c ->
        ConflictDialog(names = c.names, move = c.move, onChoose = c.run, onDismiss = { conflict = null })
    }

    notText?.let { (e, mime) ->
        NotTextDialog(
            name = e.name, mime = mime,
            onOpenAnyway = { notText = null; openInIde(e, force = true) },
            onOpenElsewhere = { notText = null; openExternal(e) },
            onDismiss = { notText = null }
        )
    }

    markdownDoc?.let { (docPath, content) ->
        MarkdownDocViewerModal(
            filePath = docPath,
            content = content,
            onDismiss = { markdownDoc = null },
            onOpenInIde = { p ->
                markdownDoc = null
                if (ideAvailable) openInIde(ExplorerEntry(p.substringAfterLast('/'), p, false, size = content.length.toLong()))
            }
        )
    }

    confirmOverwrite?.let { name ->
        DsConfirmDialog(
            title = stringResource(R.string.file_explorer_replace, name.toString()),
            message = stringResource(R.string.file_explorer_a_file_with_this_name_already_exists, folderName.toString()),
            confirmLabel = stringResource(R.string.file_explorer_replace_2),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = true,
            onConfirm = { confirmOverwrite = null; if (checkListing()) onSave?.invoke(path, name) },
            onDismiss = { confirmOverwrite = null }
        )
    }

    destRequest?.let { req ->
        val n = req.entries.size
        val noun = if (n == 1) "\"${req.entries.first().name}\"" else context.getString(R.string.workspace_file_items, n)
        FileExplorerDialog(
            stateKey = "destination",
            initialPath = path,
            allowHomeDestination = req.side == ExplorerSide.BRIDGE && (
                req.op != DestOp.EXTRACT || req.entries.all {
                    it.path.startsWith("/@agclio-guest/") || ai.antigem.data.local.RustPublicServices.isReadOnlyTermuxPath(it.path)
                }
            ),
            // copy / move: the other tab is a destination too
            allowPhoneTab = phoneTab,
            initialSide = req.side,
            title = when (req.op) {
                DestOp.COPY -> stringResource(R.string.workspace_file_destination_copy, noun)
                DestOp.MOVE -> stringResource(R.string.workspace_file_destination_move, noun)
                DestOp.EXTRACT -> stringResource(R.string.workspace_file_destination_extract, noun)
            },
            confirmLabel = when (req.op) {
                DestOp.COPY -> stringResource(R.string.workspace_file_copy_here)
                DestOp.MOVE -> stringResource(R.string.workspace_file_move_here)
                DestOp.EXTRACT -> stringResource(R.string.workspace_file_extract_here)
            },
            showClipboard = false,
            onConfirmFolder = {},
            onConfirmFolderAt = { dest, destSide ->
                destRequest = null
                if (!checkListing() || (req.side == ExplorerSide.BRIDGE &&
                    (req.connection != ai.antigem.data.local.RustPublicServices.editorConnectionScope() ||
                    req.marker != ai.antigem.data.local.RustPublicServices.homeMutationMarker(req.entries.map { it.path })))) {
                    snack("源文件所属环境已切换，请重新选择。")
                } else if (req.op == DestOp.EXTRACT && destSide != req.side) {
                    snack("解压目标必须与压缩包位于同一设备。")
                } else when (req.op) {
                    DestOp.COPY -> transfer(req.entries, dest, move = false, policy = null, from = req.side, to = destSide)
                    DestOp.MOVE -> transfer(req.entries, dest, move = true, policy = null, from = req.side, to = destSide)
                    DestOp.EXTRACT -> extract(req.entries.first(), dest)
                }
            },
            onDismiss = { destRequest = null }
        )
    }
}

/** [FileExplorer] as a full-screen dialog, for pickers opened from other screens. */
@Composable
fun FileExplorerDialog(
    stateKey: String,
    onDismiss: () -> Unit,
    initialPath: String? = null,
    title: String? = null,
    confirmLabel: String = stringResource(R.string.workspace_file_choose_folder),
    onConfirmFolder: ((String) -> Unit)? = null,
    onPickFile: ((ExplorerEntry) -> Unit)? = null,
    onPickFiles: ((List<ExplorerEntry>) -> Unit)? = null,
    pickFilesLabel: String = stringResource(R.string.workspace_file_pick),
    saveFileName: String? = null,
    onSave: ((folder: String, name: String) -> Unit)? = null,
    onOpenedInIde: (() -> Unit)? = null,
    onOpenFolderInIde: ((String) -> Unit)? = null,
    onProjectCreated: ((ProjectItem) -> Unit)? = null,
    showClipboard: Boolean = true,
    allowPhoneTab: Boolean = false,
    initialSide: ExplorerSide = ExplorerSide.BRIDGE,
    onConfirmFolderAt: ((String, ExplorerSide) -> Unit)? = null,
    allowHomeDestination: Boolean = false
) {
    DsModalDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        val view = LocalView.current
        val window = (view.parent as? DialogWindowProvider)?.window
        val darkIcons = MaterialTheme.colorScheme.background.luminance() > 0.179f
        SideEffect {
            window?.let {
                WindowCompat.getInsetsController(it, view).apply {
                    isAppearanceLightStatusBars = darkIcons
                    isAppearanceLightNavigationBars = darkIcons
                }
            }
        }
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            FileExplorer(
                stateKey = stateKey,
                onClose = onDismiss,
                initialPath = initialPath,
                inDialog = true,
                title = title,
                confirmLabel = confirmLabel,
                onConfirmFolder = onConfirmFolder,
                onPickFile = onPickFile,
                onPickFiles = onPickFiles,
                pickFilesLabel = pickFilesLabel,
                saveFileName = saveFileName,
                onSave = onSave,
                onOpenedInIde = onOpenedInIde,
                onOpenFolderInIde = onOpenFolderInIde,
                onProjectCreated = onProjectCreated,
                showClipboard = showClipboard,
                allowPhoneTab = allowPhoneTab,
                initialSide = initialSide,
                onConfirmFolderAt = onConfirmFolderAt,
                allowHomeDestination = allowHomeDestination
            )
        }
    }
}

// ---------------- bars ----------------

/** Picking several files: what is selected and the button that picks them. */
@Composable
private fun PickSelectionBar(
    count: Int,
    label: String,
    allSelected: Boolean,
    onClear: () -> Unit,
    onSelectAll: () -> Unit,
    onPick: () -> Unit
) {
    DsTopBar(
        title = stringResource(R.string.file_explorer_selected, count.toString()),
        navigationIcon = DsRoundedIcons.Close,
        navigationDescription = stringResource(R.string.file_explorer_clear_selection),
        onNavigateBack = onClear
    ) {
        DsIconButton(
            icon = if (allSelected) DsRoundedIcons.Deselect else DsRoundedIcons.SelectAll,
            label = stringResource(R.string.file_explorer_select_all_files),
            onClick = onSelectAll,
            tint = MaterialTheme.colorScheme.onSurface
        )
        DsButton(
            text = "$label ($count)",
            onClick = onPick,
            enabled = count > 0,
            modifier = Modifier.padding(end = AgclioDesign.spacing.xs)
        )
    }
}

@Composable
private fun SelectionBar(
    count: Int,
    allSelected: Boolean,
    scrolled: Boolean,
    onClear: () -> Unit,
    onSelectAll: () -> Unit
) {
    DsTopBar(
        title = stringResource(R.string.file_explorer_selected, count.toString()),
        navigationIcon = DsRoundedIcons.Close,
        navigationDescription = stringResource(R.string.file_explorer_clear_selection),
        onNavigateBack = onClear,
        scrolled = scrolled
    ) {
        DsIconButton(
            icon = if (allSelected) DsRoundedIcons.Deselect else DsRoundedIcons.SelectAll,
            label = stringResource(R.string.claude_providers_page_select_all),
            onClick = onSelectAll,
            tint = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun SearchBar(
    query: String,
    folderName: String,
    deep: Boolean,
    onQuery: (String) -> Unit,
    onBack: () -> Unit,
    onDeep: (Boolean) -> Unit,
    onSubmit: () -> Unit
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Column {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            DsIconButton(
                icon = DsRoundedIcons.Back,
                label = stringResource(R.string.file_explorer_close_search),
                onClick = onBack,
                tint = LocalContentColor.current,
                iconSize = 24.dp
            )
            DsSearchField(
                value = query,
                onValueChange = onQuery,
                placeholder = stringResource(R.string.file_explorer_search_in, folderName.toString()),
                clearDescription = stringResource(R.string.custom_system_prompt_dialog_clear),
                onSearch = onSubmit,
                modifier = Modifier.weight(1f).padding(end = 8.dp).focusRequester(focus)
            )
        }
        Row(Modifier.padding(start = AgclioDesign.spacing.screenHorizontal, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DsPresetChip(label = stringResource(R.string.file_explorer_this_folder), selected = !deep, onClick = { onDeep(false) })
            DsPresetChip(label = stringResource(R.string.file_explorer_all_subfolders), selected = deep, onClick = { onDeep(true) })
        }
    }
}

@Composable
private fun ClipboardBar(count: Int, firstName: String, move: Boolean, enabled: Boolean, fromLabel: String? = null, onPaste: () -> Unit, onCancel: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(AgclioDesign.radii.cardGroup),
        color = dsGroupedCardColor(),
        border = androidx.compose.foundation.BorderStroke(AgclioDesign.borders.hairline, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        shadowElevation = 4.dp,
        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 6.dp).fillMaxWidth()
    ) {
        Row(Modifier.padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (move) DsRoundedIcons.Cut else DsRoundedIcons.Copy, null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "${if (move) "移动" else "复制"} ${if (count == 1) "「$firstName」" else "$count 项"}",
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.MiddleEllipsis
                )
                Text(
                    if (fromLabel != null) stringResource(R.string.file_explorer_open_the_destination_then_paste, (fromLabel.replaceFirstChar { it.uppercase() }).toString()) else stringResource(R.string.file_explorer_open_the_destination_then_paste_2),
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            DsButton(
                text = stringResource(R.string.accounts_ui_cancel),
                onClick = onCancel,
                kind = DsButtonKind.TEXT,
                size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT
            )
            Spacer(Modifier.width(AgclioDesign.spacing.xs))
            DsButton(
                text = stringResource(R.string.paste_text),
                leadingIcon = DsRoundedIcons.Paste,
                kind = DsButtonKind.PRIMARY,
                size = ai.antigem.ui.designsystem.DsButtonSize.COMPACT,
                enabled = enabled,
                onClick = onPaste
            )
        }
    }
}

@Composable
private fun ConfirmFolderBar(
    folderName: String,
    path: String,
    label: String,
    storageHint: String? = null,
    enabled: Boolean,
    onConfirm: () -> Unit
) {
    Box(Modifier.fillMaxWidth().background(dsGroupedCardColor())) {
        Column {
            DsHairlineDivider()
            Row(Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                ExplorerFolderIcon(24.dp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(folderName, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(path, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    if (!storageHint.isNullOrBlank()) {
                        Text(
                            storageHint,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(Modifier.width(10.dp))
                DsPrimaryPillButton(
                    text = label,
                    leadingIcon = DsRoundedIcons.Check,
                    enabled = enabled,
                    onClick = onConfirm
                )
            }
        }
    }
}

@Composable
private fun SaveBar(name: String, folderName: String, onName: (String) -> Unit, enabled: Boolean, onSave: () -> Unit) {
    Box(Modifier.fillMaxWidth().background(dsGroupedCardColor())) {
        Column {
            DsHairlineDivider()
            Column(Modifier.padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 10.dp)) {
                Text(stringResource(R.string.file_explorer_save_in, folderName.toString()), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DsTextField(
                        value = name,
                        onValueChange = onName,
                        singleLine = true,
                        placeholder = stringResource(R.string.file_explorer_file_name),
                        leadingIcon = { Icon(DsRoundedIcons.File, null) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { if (enabled) onSave() }),
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(10.dp))
                    DsButton(
                        text = stringResource(R.string.claude_providers_page_save),
                        onClick = onSave,
                        enabled = enabled,
                        leadingIcon = DsRoundedIcons.Save
                    )
                }
            }
        }
    }
}

@Composable
private fun SummaryFooter(text: String) {
    Text(
        text,
        fontSize = 12.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
        modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center
    )
}

/** The two tabs while the bridge is on another machine: its files, and this phone's. */
@Composable
private fun SideTabs(
    side: ExplorerSide,
    bridgeName: String,
    phoneName: String,
    bridgeIcon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean,
    onSide: (ExplorerSide) -> Unit
) {
    Row(Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        @Composable
        fun Tab(s: ExplorerSide, label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier) {
            val on = s == side
            val tabShape = RoundedCornerShape(AgclioDesign.radii.md)
            Box(
                modifier = modifier
                    .height(AgclioDesign.sizes.topBarCircleButton)
                    .clip(tabShape)
                    .background(if (on) dsSoftSelectedFill() else dsGroupedCardColor())
                    .border(
                        width = if (on) 1.dp else AgclioDesign.borders.hairline,
                        color = if (on) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        shape = tabShape
                    )
                    .selectable(selected = on, enabled = enabled || on, role = Role.Tab) { onSide(s) },
                contentAlignment = Alignment.Center
            ) {
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    Icon(icon, null, tint = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(7.dp))
                    Text(label, fontSize = 13.5.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Tab(ExplorerSide.BRIDGE, bridgeName, bridgeIcon, Modifier.weight(1f))
        Tab(ExplorerSide.PHONE, phoneName, DsRoundedIcons.Device, Modifier.weight(1f))
    }
}

private data class FolderTab(val id: Long, val label: String, val side: ExplorerSide)

/**
 * The Files screen's tabs: one folder each (tap to show it, × to close, + for a new one; with this phone and the bridge's
 * machine both there, + asks which).
 */
@Composable
private fun FolderTabs(
    tabs: List<FolderTab>,
    active: Int,
    showSides: Boolean,
    bridgeName: String,
    onOpen: (Int) -> Unit,
    onClose: (Int) -> Unit,
    onAdd: (ExplorerSide) -> Unit
) {
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(active, tabs.size) { if (active in tabs.indices) listState.animateScrollToItem(active) }
    var addMenu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.foundation.lazy.LazyRow(
            state = listState,
            modifier = Modifier.weight(1f).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(horizontal = 4.dp)
        ) {
            items(tabs.size, key = { tabs[it].id }) { i ->
                val t = tabs[i]
                val on = i == active
                val tabShape = RoundedCornerShape(AgclioDesign.radii.md)
                Box(
                    modifier = Modifier
                        .height(AgclioDesign.sizes.topBarCircleButton)
                        .clip(tabShape)
                        .background(if (on) dsSoftSelectedFill() else dsGroupedCardColor())
                        .border(
                            width = if (on) 1.dp else AgclioDesign.borders.hairline,
                            color = if (on) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f) else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            shape = tabShape
                        )
                        .selectable(selected = on, role = Role.Tab) { onOpen(i) },
                    contentAlignment = Alignment.Center
                ) {
                    Row(Modifier.padding(start = 10.dp, end = if (tabs.size > 1) 2.dp else 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            when {
                                showSides && t.side == ExplorerSide.PHONE -> DsRoundedIcons.Device
                                showSides -> DsRoundedIcons.Monitor
                                else -> DsRoundedIcons.Folder
                            },
                            null,
                            tint = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            t.label, fontSize = 13.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp)
                        )
                        if (tabs.size > 1) {
                            DsIconButton(
                                icon = DsRoundedIcons.Close,
                                label = stringResource(R.string.browser_screen_close_tab),
                                onClick = { onClose(i) },
                                modifier = Modifier.size(AgclioDesign.sizes.composerActionButton),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                iconSize = AgclioDesign.iconSizes.xs
                            )
                        }
                    }
                }
            }
        }
        Box {
            DsIconButton(
                icon = DsRoundedIcons.Add,
                label = stringResource(R.string.browser_screen_new_tab_2),
                onClick = { if (showSides) addMenu = true else onAdd(ExplorerSide.BRIDGE) },
                tint = LocalContentColor.current,
                iconSize = 24.dp
            )
            DsAnchoredPopup(expanded = addMenu, onDismissRequest = { addMenu = false }, fitContent = true) {
                DsActionItem(text = { Text(stringResource(R.string.file_explorer_new_tab_on, bridgeName.toString())) }, leadingIcon = { Icon(DsRoundedIcons.Monitor, null) },
                    onClick = { addMenu = false; onAdd(ExplorerSide.BRIDGE) })
                DsActionItem(text = { Text(stringResource(R.string.file_explorer_new_tab_on_this_phone)) }, leadingIcon = { Icon(DsRoundedIcons.Device, null) },
                    onClick = { addMenu = false; onAdd(ExplorerSide.PHONE) })
            }
        }
    }
}

@Composable
private fun FloatingExplorerTab(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val bg = if (selected) dsSoftSelectedFill() else androidx.compose.ui.graphics.Color.Transparent
    val fg = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = Modifier
            .widthIn(min = 82.dp)
            .fillMaxHeight()
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(2.dp))
        Text(
            text = label,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
