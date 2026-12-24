package ai.antigem.ui.ide

import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.local.LocalEditorWorkspace
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal data class EditorBookmark private constructor(val relative: String, val line: Int, val column: Int) {
    companion object {
        fun checked(relative: String, line: Int, column: Int): EditorBookmark? =
            if (relative.length in 1..1024 && relative.none { it.isISOControl() || it == ':' || it == '\\' } &&
                relative.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
                line > 0 && column > 0
            ) EditorBookmark(relative, line, column) else null
    }
}

internal fun mayRestoreEditorBookmark(
    sameWorkspace: Boolean, currentTab: String?, previousTab: String?, explicitLocation: Boolean
): Boolean = sameWorkspace && !explicitLocation && currentTab == previousTab

internal fun canRestoreRetainedEditorTab(
    hadWorkspaceBinding: Boolean, activeTab: String?, savedOpenTab: String?,
): Boolean = !hadWorkspaceBinding && activeTab != null && activeTab == savedOpenTab

/** Metadata only. Never stores editor text, terminal output, credentials or a command to replay. */
private val bookmarkIo = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
private const val BOOKMARK_LIMIT = 48

@Composable
internal fun EditorWorkspaceResume(
    project: ProjectItem?, visible: Boolean, activePath: String?, editor: CodeEditorView?
): LocalEditorWorkspace? {
    val app = LocalContext.current.applicationContext
    val prefs = remember(app) { app.getSharedPreferences("ide_workspace_position", 0) }
    val auth = remember(app) { AuthPreferences.getInstance(app) }
    val environment by remember(app) { RuntimeEnvironments.observeCurrent(app) }
        .collectAsStateWithLifecycle(initialValue = null)
    val remote by remember(auth) { auth.observeRemoteMode() }.collectAsStateWithLifecycle(initialValue = AuthPreferences.currentRemoteMode)
    var binding by remember { mutableStateOf<Pair<String, LocalEditorWorkspace>?>(null) }
    var lastProject by remember { mutableStateOf<String?>(null) }
    var saveJob by remember { mutableStateOf<Pair<String, Job>?>(null) }

    LaunchedEffect(project?.path, visible, environment, remote) {
        val path = project?.path ?: return@LaunchedEffect
        if (!visible) return@LaunchedEffect
        val previousTab = IdeDaemonManager.activeTabPath.value
        val previousBinding = binding?.second
        val owner = withContext(Dispatchers.IO) { LocalEditorWorkspace.capture(app, path) }
        if (IdeDaemonManager.activeProject.value?.path != path) return@LaunchedEffect
        if (owner == null) {
            binding = null
            return@LaunchedEffect
        }
        if (lastProject == path && previousBinding == owner) return@LaunchedEffect
        val connection = RustPublicServices.editorConnectionScope()
        val opening = if (mayRestoreEditorBookmark(true, IdeDaemonManager.activeTabPath.value, previousTab,
                IdeDaemonManager.sourceLocation.value != null)) withContext(Dispatchers.IO) {
            val saved = runCatching {
                val raw = prefs.getString(owner.key, null)?.let(::JSONObject) ?: return@runCatching null
                EditorBookmark.checked(raw.getString("file"), raw.getInt("line"), raw.getInt("column"))
            }.getOrNull() ?: return@withContext null
            val target = owner.editorPath(app, saved.relative) ?: return@withContext null
            val tab = IdeDaemonManager.openTabs.value.find { it.path == target }
            // An Activity can be recreated while its process still owns the same open tab.
            val retainedTab = canRestoreRetainedEditorTab(previousBinding != null, previousTab, tab?.path)
            if (previousTab != null && !retainedTab &&
                (previousBinding?.relativeFile(app, previousTab) == null ||
                    owner.relativeFile(app, previousTab) != null)) return@withContext null
            if (tab != null && (tab.isExternal || tab.isDiff || tab.editorScope != connection)) return@withContext null
            val file = if (tab == null) IdeApiClient.readFileDetailed(target) else null
            if (tab == null && (file?.category != "text" || file.editorScope != connection)) return@withContext null
            if (LocalEditorWorkspace.capture(app, path) != owner || owner.editorPath(app, saved.relative) != target)
                return@withContext null
            Triple(target, saved, file)
        } else null
        if (IdeDaemonManager.activeProject.value?.path != path ||
            RustPublicServices.editorConnectionScope() != connection) return@LaunchedEffect
        // Do not let the new editor's initial caret replace the bookmark before it is read.
        binding = path to owner
        lastProject = path
        if (opening == null || !mayRestoreEditorBookmark(
                true, IdeDaemonManager.activeTabPath.value, previousTab, IdeDaemonManager.sourceLocation.value != null
            )) return@LaunchedEffect
        val (target, saved, file) = opening
        val live = IdeDaemonManager.openTabs.value.find { it.path == target }
        if (live != null) {
            if (live.isExternal || live.isDiff || live.editorScope != connection) return@LaunchedEffect
            IdeDaemonManager.setActiveTabPath(target)
        } else {
            val result = file ?: return@LaunchedEffect
            IdeDaemonManager.openOrSelectTab(target, target.substringAfterLast('/'), result.content,
                result.hash, homeMarker = result.homeMarker, editorScope = result.editorScope)
        }
        IdeDaemonManager.requestSourceLocation(target, saved.line, saved.column)
    }

    // Clear only a bookmark the user actually closed; merely leaving the IDE never closes it.
    LaunchedEffect(app) {
        IdeDaemonManager.closedEditorTabs.collect { closed ->
            val (path, owner) = binding ?: return@collect
            if (saveJob?.first == closed) saveJob?.second?.cancel()
            bookmarkIo.launch {
                if (LocalEditorWorkspace.capture(app, path) != owner) return@launch
                val relative = owner.relativeFile(app, closed) ?: return@launch
                val saved = prefs.getString(owner.key, null)?.let { runCatching { JSONObject(it).optString("file") }.getOrNull() }
                if (saved == relative) prefs.edit().remove(owner.key).apply()
            }
        }
    }

    val owner = binding?.takeIf { it.first == project?.path }?.second
    val position = editor?.editorBookmark
    LaunchedEffect(owner, activePath, position, visible) {
        val projectPath = project?.path ?: return@LaunchedEffect
        val value = position ?: return@LaunchedEffect
        if (!visible || owner == null || value.path != activePath) return@LaunchedEffect
        val tab = IdeDaemonManager.openTabs.value.find { it.path == value.path } ?: return@LaunchedEffect
        if (tab.isExternal || tab.isDiff || tab.editorScope != RustPublicServices.editorConnectionScope() ||
            IdeDaemonManager.sourceLocation.value?.path == value.path) return@LaunchedEffect
        saveJob?.second?.cancel()
        saveJob = value.path to bookmarkIo.launch {
            delay(250)
            // Do not save a bookmark from an old/restored editor on a fast tab switch.
            if (IdeDaemonManager.activeTabPath.value != value.path ||
                IdeDaemonManager.activeProject.value?.path != projectPath ||
                LocalEditorWorkspace.capture(app, projectPath) != owner) return@launch
            val relative = owner.relativeFile(app, value.path) ?: return@launch
            val safe = EditorBookmark.checked(relative, value.line, value.column) ?: return@launch
            val stored = JSONObject().put("file", safe.relative).put("line", safe.line).put("column", safe.column)
                .put("usedAt", System.currentTimeMillis()).toString()
            val edit = prefs.edit().putString(owner.key, stored)
            if (prefs.all.size >= BOOKMARK_LIMIT && !prefs.contains(owner.key)) {
                val oldest = prefs.all.entries.minByOrNull { (_, encoded) ->
                    runCatching { JSONObject(encoded.toString()).optLong("usedAt") }.getOrDefault(0)
                }
                oldest?.let { edit.remove(it.key) }
            }
            edit.apply()
        }
    }
    return owner
}
