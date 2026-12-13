package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.AppToastHelper
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import ai.antigem.data.preferences.AuthPreferences
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import ai.antigem.ui.components.FileLinkHandler
import ai.antigem.ui.components.ToolCallExpansionCache
import ai.antigem.ui.components.CodeBlockExpansionCache
import android.app.Activity
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

@Stable
internal class ChatDraftState(
    val activeConversationKey: String,
    val inputState: TextFieldState,
    val slashTrigger: SlashTrigger?,
    val mentionTrigger: MentionTrigger?,
)

@Composable
internal fun rememberChatDraftState(
    viewModel: ChatViewModel,
    conversationId: String?,
): ChatDraftState {
    val lifecycleOwner = LocalLifecycleOwner.current
    var activeConversationKey by remember { mutableStateOf(conversationId ?: "new") }
    val inputState = remember {
        viewModel.getDraft(conversationId ?: "new").let { TextFieldState(it.text, it.selection) }
    }
    LaunchedEffect(conversationId) {
        val newKey = conversationId ?: "new"
        if (newKey != activeConversationKey) {
            viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection))
            val draft = viewModel.getDraft(newKey)
            androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot {
                activeConversationKey = newKey
                inputState.edit {
                    replace(0, length, draft.text)
                    selection = draft.selection
                }
            }
            ToolCallExpansionCache.setChat(newKey)
            CodeBlockExpansionCache.setChat(newKey)
        }
    }
    LaunchedEffect(inputState) {
        snapshotFlow {
            val key = activeConversationKey
            Triple(key, viewModel.draftVersion(key), TextFieldValue(inputState.text.toString(), inputState.selection))
        }
            .distinctUntilChanged()
            .collectLatest { (key, expectedVersion, value) ->
                delay(180L)
                if (key == activeConversationKey) {
                    viewModel.setDraftIfVersionMatches(key, value, expectedVersion)
                }
            }
    }
    DisposableEffect(lifecycleOwner, inputState) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection))
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.setDraft(activeConversationKey, TextFieldValue(inputState.text.toString(), inputState.selection))
        }
    }
    val runHandoff by ai.antigem.data.run.RunPanel.chatHandoff.collectAsStateWithLifecycle()
    LaunchedEffect(runHandoff) {
        val text = runHandoff ?: return@LaunchedEffect
        val current = inputState.text.toString()
        inputState.setTextAndPlaceCursorAtEnd(if (current.isBlank()) text else current.trimEnd() + "\n\n" + text)
        ai.antigem.data.run.RunPanel.chatHandoff.value = null
    }
    val slashTrigger by remember { derivedStateOf { findSlashTrigger(inputState.text) } }
    val mentionTrigger by remember {
        derivedStateOf {
            val text = inputState.text
            val index = text.lastIndexOf('@')
            if (index >= 0 && !text.subSequence(index + 1, text.length).contains(' ')) {
                MentionTrigger(index, text.subSequence(index + 1, text.length).toString())
            } else null
        }
    }
    return ChatDraftState(activeConversationKey, inputState, slashTrigger, mentionTrigger)
}

@Stable
internal class ChatAttachmentActions(
    val pickerLauncher: androidx.activity.compose.ManagedActivityResultLauncher<String, List<Uri>>,
    val onTakePhotoClick: () -> Unit,
)

@Composable
internal fun rememberChatAttachmentActions(viewModel: ChatViewModel): ChatAttachmentActions {
    val context = LocalContext.current
    val attachmentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.addAttachmentsFromUris(uris, context)
        }
    }
    var tempCameraUri by remember { mutableStateOf<Uri?>(null) }
    val cameraPhotoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        if (success) {
            tempCameraUri?.let { uri -> viewModel.addAttachmentsFromUris(listOf(uri), context) }
        }
    }
    val launchCamera: () -> Unit = {
        try {
            val photoFile = File.createTempFile("camera_", ".jpg", context.cacheDir)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photoFile)
            tempCameraUri = uri
            cameraPhotoLauncher.launch(uri)
        } catch (e: Exception) {
            Log.e("ChatScreen", "Failed to launch camera", e)
        }
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { launchCamera() }
    val onTakePhotoClick: () -> Unit = {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            launchCamera()
        } else {
            cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
        }
    }
    return ChatAttachmentActions(attachmentPickerLauncher, onTakePhotoClick)
}

@Stable
internal class ChatListScrollState(
    val listState: LazyListState,
    val emptyScrollState: androidx.compose.foundation.ScrollState,
    val chatInputFocusRequester: androidx.compose.ui.focus.FocusRequester,
    val isAtBottom: Boolean,
    val showScrollButton: Boolean,
    val showWorkspaceCapsule: Boolean,
    val shouldAutoScroll: Boolean,
    val isUserDragging: Boolean,
    val onResumeFollowTail: () -> Unit,
    val onPauseFollowTail: () -> Unit,
    val onUserSentMessage: () -> Unit,
)

@Composable
internal fun rememberChatListScrollState(
    convKey: String,
    feedItems: List<ChatFeedItem>,
): ChatListScrollState {
    val focusManager = LocalFocusManager.current
    val hasFeedItems = feedItems.isNotEmpty()
    val initialSavedPos = remember(convKey) { ConversationScrollCache.get(convKey) }
    // Keep the same scroll state while the asynchronous feed is prepared. The first real
    // layout clamps a restored index; the timeline owns any subsequent tail positioning.
    val listState = remember(convKey) {
        LazyListState(
            firstVisibleItemIndex = initialSavedPos?.index?.coerceAtLeast(0) ?: 0,
            firstVisibleItemScrollOffset = initialSavedPos?.offset?.coerceAtLeast(0) ?: 0
        )
    }
    val density = LocalDensity.current
    val scrollAwayThresholdPx = remember(density) { with(density) { 120.dp.toPx() } }
    val isAtBottom by remember(listState) {
        computedStateOf { listState.layoutInfo.totalItemsCount > 0 && !listState.canScrollForward }
    }
    val isAwayFromBottom by remember(listState, scrollAwayThresholdPx) {
        computedStateOf {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            if (total <= 0 || !listState.canScrollForward) return@computedStateOf false
            val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return@computedStateOf false
            if (lastVisible.index < total - 2) return@computedStateOf true
            val contentEnd = info.viewportEndOffset - info.afterContentPadding
            val overflowPx = (lastVisible.offset + lastVisible.size) - contentEnd
            overflowPx > scrollAwayThresholdPx
        }
    }
    var showWorkspaceCapsule by remember(convKey) { mutableStateOf(true) }
    var shouldAutoScroll by remember(convKey) { mutableStateOf(initialSavedPos?.isNearBottom ?: true) }
    val hideWorkspaceThresholdPx = remember(density) { with(density) { 80.dp.toPx() } }
    val showWorkspaceThresholdPx = remember(density) { with(density) { 36.dp.toPx() } }
    var isUserDragging by remember(convKey) { mutableStateOf(false) }
    var pendingSendFeed by remember(convKey) {
        mutableStateOf<List<ChatFeedItem>?>(null, referentialEqualityPolicy())
    }
    val latestFeed by rememberUpdatedState(feedItems)
    LaunchedEffect(feedItems) {
        if (pendingSendFeed !== feedItems) pendingSendFeed = null
    }

    val focusCoordinator = ai.antigem.ui.components.LocalAppFocusCoordinator.current
    val chatInputFocusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    val emptyScrollState = rememberScrollState()

    DisposableEffect(focusCoordinator) {
        focusCoordinator.registerScreen(
            mode = ai.antigem.AppViewMode.CHAT,
            isNativeViewHost = false,
            onRequestFocus = { runCatching { chatInputFocusRequester.requestFocus(); true }.getOrDefault(false) },
            onClearFocus = { focusManager.clearFocus(force = true) }
        )
        onDispose { focusCoordinator.unregisterScreen(ai.antigem.AppViewMode.CHAT) }
    }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    isUserDragging = true
                    shouldAutoScroll = false
                    pendingSendFeed = null
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> isUserDragging = false
            }
        }
    }
    LaunchedEffect(listState, hideWorkspaceThresholdPx, showWorkspaceThresholdPx) {
        var prevIndex = listState.firstVisibleItemIndex
        var prevOffset = listState.firstVisibleItemScrollOffset
        var accumUpPx = 0f
        var accumDownPx = 0f
        snapshotFlow {
            Triple(
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
                listState.canScrollForward
            )
        }.collect { (index, offset, canScrollForward) ->
            if (!canScrollForward) {
                showWorkspaceCapsule = true
                accumUpPx = 0f
                accumDownPx = 0f
            } else if (index < prevIndex || (index == prevIndex && offset < prevOffset)) {
                val delta = if (index < prevIndex) hideWorkspaceThresholdPx else (prevOffset - offset).toFloat()
                accumUpPx += delta
                accumDownPx = 0f
                if (accumUpPx >= hideWorkspaceThresholdPx) {
                    showWorkspaceCapsule = false
                }
            } else if (index > prevIndex || (index == prevIndex && offset > prevOffset)) {
                val delta = if (index > prevIndex) showWorkspaceThresholdPx else (offset - prevOffset).toFloat()
                accumDownPx += delta
                accumUpPx = 0f
                if (accumDownPx >= showWorkspaceThresholdPx) {
                    showWorkspaceCapsule = true
                }
            }
            prevIndex = index
            prevOffset = offset
        }
    }
    // Do not resume while a drag or its fling is still moving the viewport.
    LaunchedEffect(isAtBottom, isUserDragging, listState.isScrollInProgress) {
        if (isAtBottom && !isUserDragging && !listState.isScrollInProgress) {
            shouldAutoScroll = true
            showWorkspaceCapsule = true
        }
    }
    LaunchedEffect(listState.isScrollInProgress) {
        if (!listState.isScrollInProgress) {
            isUserDragging = false
        }
    }
    DisposableEffect(convKey, listState, hasFeedItems) {
        onDispose {
            if (convKey != "empty") saveVisibleConversationScroll(convKey, hasFeedItems, listState, isAtBottom)
        }
    }
    return ChatListScrollState(
        listState = listState,
        emptyScrollState = emptyScrollState,
        chatInputFocusRequester = chatInputFocusRequester,
        isAtBottom = isAtBottom,
        showScrollButton = isAwayFromBottom && !shouldAutoScroll,
        showWorkspaceCapsule = showWorkspaceCapsule,
        shouldAutoScroll = shouldAutoScroll && pendingSendFeed !== feedItems,
        isUserDragging = isUserDragging,
        onResumeFollowTail = {
            pendingSendFeed = null
            shouldAutoScroll = true
            showWorkspaceCapsule = true
        },
        onPauseFollowTail = {
            pendingSendFeed = null
            shouldAutoScroll = false
        },
        // When sending from history, wait for the projected message rather than jumping
        // to the old tail first. Already-following and empty chats need no extra request.
        onUserSentMessage = {
            if (!shouldAutoScroll && latestFeed.isNotEmpty()) pendingSendFeed = latestFeed
            shouldAutoScroll = true
            showWorkspaceCapsule = true
        },
    )
}

@Stable
internal class ChatLinkHandlers(
    val fileLinkOpener: ai.antigem.ui.files.FileLinkOpener,
    val fileLinkHandler: FileLinkHandler,
    val safeUriHandler: androidx.compose.ui.platform.UriHandler,
)

@Composable
internal fun rememberChatLinkHandlers(
    viewModel: ChatViewModel,
    conversations: List<ai.antigem.domain.model.Conversation>,
    currentConv: ai.antigem.domain.model.Conversation?,
    drawerState: DrawerState,
    listState: LazyListState,
    feedSize: Int,
    isAtBottom: Boolean,
    conversationBackStack: MutableList<String>,
    saveCurrentScroll: () -> Unit,
    onNavigateToIde: () -> Unit,
    onNavigateToFiles: (() -> Unit)?,
    onPreviewMarkdown: (Pair<String, String>) -> Unit,
    onShowFileDetails: (String) -> Unit,
): ChatLinkHandlers {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentUriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val fileLinkOpener = ai.antigem.ui.files.rememberFileLinkOpener(
        onOpenedInIde = onNavigateToIde,
        onPreviewMarkdown = { mdPath ->
            scope.launch {
                val content = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val f = File(mdPath)
                    if (f.isFile && f.canRead()) runCatching { f.readText() }.getOrNull()
                    else IdeApiClient.readFile(mdPath)
                }
                if (content != null) onPreviewMarkdown(mdPath to content)
                else AppToastHelper.showToast(context.getString(R.string.workspace_file_cannot_read, File(mdPath).name), ChatToastType.ERROR)
            }
        },
        onShowFolder = onNavigateToFiles?.let { showFiles ->
            { folder: String ->
                ai.antigem.data.files.ExplorerNav.open("screen", folder)
                showFiles()
            }
        }
    )
    val linkWorkspace = currentConv?.workingDirectory?.takeIf { it.isNotBlank() } ?: currentConv?.workspaceUri
    val activeIdeProject by IdeDaemonManager.activeProject.collectAsState()
    val cloudProjectsForLinks by ai.antigem.data.agent.agy.AgyCloud.projects.collectAsState()
    val linkRuntimeId = currentConv?.let { conversation ->
        if (conversation.paseo) viewModel.paseoBackend.fileRuntimeId(conversation.id)
        else viewModel.workspaceRuntimeId(conversation)
    }
    val localFileLinks = currentConv?.let { !it.isCloud && (!it.paseo || linkRuntimeId != null) } == true &&
        !AuthPreferences.isRemoteEndpoint()
    // 当模型只输出文件名或相对子路径（如 ChatStyle.kt、ui/chat/ChatScreen.kt）时，
    // 先检查直接拼接路径；若不存在则在当前工作区中按路径后缀/文件名自动定位真实文件。
    suspend fun resolveRelativeFallback(rawPath: String, directPath: String, searchRoot: String?): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.startsWith("~")) return directPath
        if (ai.antigem.data.files.FileProbe.probe(directPath) !is ai.antigem.data.files.FileProbe.Result.Unavailable) {
            return directPath
        }
        val rootDir = searchRoot?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return directPath
        val wantDir = trimmed.endsWith("/")
        val normalized = trimmed.removePrefix("./").trimEnd('/')
        if (normalized.isEmpty()) return directPath
        val rootName = rootDir.substringAfterLast('/')
        if (rootName.isNotEmpty() && normalized.startsWith("$rootName/", ignoreCase = true)) {
            val stripped = "$rootDir/${normalized.substring(rootName.length + 1)}"
            if (ai.antigem.data.files.FileProbe.probe(stripped) !is ai.antigem.data.files.FileProbe.Result.Unavailable) {
                return stripped
            }
        }
        val candidates = ai.antigem.data.files.FileExplorerApi.searchFileNames(
            dir = rootDir,
            query = normalized,
            limit = 50,
            filesOnly = !wantDir
        )
        val suffix = "/$normalized"
        val best = candidates
            .filter { if (wantDir) it.isDir else !it.isDir }
            .mapNotNull { entry ->
                val clean = entry.path.trimEnd('/')
                val score = when {
                    clean.endsWith(suffix, ignoreCase = false) -> 0
                    clean.endsWith(suffix, ignoreCase = true) -> 1
                    !normalized.contains('/') && entry.name.equals(normalized, ignoreCase = false) -> 2
                    !normalized.contains('/') && entry.name.equals(normalized, ignoreCase = true) -> 3
                    else -> return@mapNotNull null
                }
                Triple(score, clean.length, entry.path)
            }
            .minWithOrNull(compareBy<Triple<Int, Int, String>>({ it.first }, { it.second }))
        return best?.third ?: directPath
    }

    fun localDirExists(rawDir: String?, runtime: ai.antigem.data.local.RuntimeEnvironment?): Boolean {
        val clean = rawDir?.removePrefix("file://")?.trim()?.takeIf { it.isNotBlank() } ?: return false
        val hostMapped = ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, clean)
        if (File(hostMapped).isDirectory) return true
        if (runtime != null) {
            val guestHost = ai.antigem.data.local.RuntimeEnvironments.guestHostFile(context, runtime, clean)
            if (guestHost?.isDirectory == true) return true
        }
        return false
    }

    fun rebaseStaleProjectPath(rawAbsPath: String, activeProjectPath: String?): String? {
        val activeClean = activeProjectPath?.removePrefix("file://")?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
        val hostDirect = ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, rawAbsPath)
        if (File(hostDirect).exists()) return null
        val hostRoot = ai.antigem.data.local.LocalEnvironmentManager.getProjectsDir(context).absolutePath.trimEnd('/') + "/"
        if (!hostDirect.startsWith(hostRoot)) return null
        val relAfterRoot = hostDirect.removePrefix(hostRoot)
        val slash = relAfterRoot.indexOf('/')
        if (slash <= 0 || slash >= relAfterRoot.length - 1) return null
        val relInsideProject = relAfterRoot.substring(slash + 1)
        val rebased = "$activeClean/$relInsideProject"
        val rebasedHost = ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, rebased)
        return if (File(rebasedHost).exists()) rebased else null
    }

    // All file-reference actions use the same session directory and runtime binding.
    suspend fun resolveFileReference(reference: ChatSourceReference, directoryHint: String? = null): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (!localFileLinks) {
                val direct = resolveChatFileLink(reference.path, linkWorkspace)
                val root = linkWorkspace?.removePrefix("file://")?.takeIf { it.isNotBlank() }
                return@withContext resolveRelativeFallback(reference.path, direct, root)
            }
            val runtimeId = linkRuntimeId
                ?: ai.antigem.data.local.RuntimeEnvironments.current(context).takeIf { it.isInstalled }?.id
            val runtime = runtimeId?.let { ai.antigem.data.local.RuntimeEnvironments.byId(context, it) }
            val home = runtime?.homePath
            val activeProjectPath = activeIdeProject?.path?.removePrefix("file://")?.takeIf { it.isNotBlank() }
            val sessionWorkspace = linkWorkspace?.takeIf { it.isNotBlank() }
            val baseDir = when {
                sessionWorkspace != null && localDirExists(sessionWorkspace, runtime) -> sessionWorkspace
                activeProjectPath != null && localDirExists(activeProjectPath, runtime) -> activeProjectPath
                sessionWorkspace != null -> sessionWorkspace
                !home.isNullOrBlank() -> home
                else -> ai.antigem.data.local.LocalEnvironmentManager.getProjectsDir(context).absolutePath
            }
            if (home == null && (reference.path == "~" || reference.path.startsWith("~/"))) {
                throw java.io.IOException("无法确认主目录所属的运行环境。")
            }
            // An unbound chat may list the children of a project explicitly named in this paragraph.
            if (directoryHint != null && (baseDir.isBlank() || baseDir.removePrefix("file://").trimEnd('/') == home) &&
                reference.path.isNotBlank() && '/' !in reference.path && reference.path !in setOf(".", "..", "~")
            ) {
                val hinted = resolveChatFileLink(reference.path, directoryHint, home)
                val host = ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, hinted)
                if (host != hinted && File(host).exists()) {
                    return@withContext ai.antigem.data.local.RustPublicServices.chatFilePath(context, hinted, runtimeId)
                }
            }
            val rebasedAbs = if (reference.path.startsWith("/")) rebaseStaleProjectPath(reference.path, activeProjectPath) else null
            val resolved = rebasedAbs ?: resolveChatFileLink(reference.path, baseDir, home)
            val mapped = ai.antigem.data.local.RustPublicServices.chatFilePath(context, resolved, runtimeId)
            val searchRoot = runCatching {
                ai.antigem.data.local.RustPublicServices.chatFilePath(context, baseDir.removePrefix("file://"), runtimeId)
            }.getOrNull()
            val primary = resolveRelativeFallback(reference.path, mapped, searchRoot)
            if (primary != mapped || activeProjectPath == null) return@withContext primary
            val activeRoot = runCatching {
                ai.antigem.data.local.RustPublicServices.chatFilePath(context, activeProjectPath, runtimeId)
            }.getOrNull()
            if (activeRoot != null && activeRoot != searchRoot &&
                ai.antigem.data.files.FileProbe.probe(primary) is ai.antigem.data.files.FileProbe.Result.Unavailable
            ) {
                val altDirect = runCatching {
                    ai.antigem.data.local.RustPublicServices.chatFilePath(
                        context,
                        resolveChatFileLink(reference.path, activeProjectPath, home),
                        runtimeId
                    )
                }.getOrNull() ?: primary
                resolveRelativeFallback(reference.path, altDirect, activeRoot)
            } else primary
        }

    fun withChatFile(rawUrl: String, directoryHint: String? = null, action: (String, ChatSourceReference) -> Unit) {
        scope.launch {
            try {
                val reference = parseChatSourceReference(rawUrl)
                val path = resolveFileReference(reference, directoryHint)
                if (path.isNotBlank()) action(path, reference)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ChatScreen", "Unable to resolve chat file link", e)
                val fallback = context.getString(R.string.workspace_file_cannot_read, rawUrl)
                AppToastHelper.showToast(ai.antigem.data.files.FileExplorerApi.localizeError(e.message, fallback), ChatToastType.ERROR)
            }
        }
    }
    val cloudCommitBaseUrl = remember(currentConv?.isCloud, currentConv?.cloudProjectId, cloudProjectsForLinks) {
        if (currentConv?.isCloud != true) return@remember null
        val targetId = currentConv.cloudProjectId?.takeIf { it.isNotBlank() }
            ?: ai.antigem.data.agent.agy.AgyCloud.selectedProjectId.value
        val project = cloudProjectsForLinks.firstOrNull { it.id == targetId } ?: cloudProjectsForLinks.firstOrNull()
        val repo = project?.repos?.firstOrNull {
            it.type.startsWith("github", ignoreCase = true) || it.url.contains("github.com", ignoreCase = true)
        } ?: project?.repos?.firstOrNull()
        val rawUrl = repo?.url?.trim().orEmpty()
        when {
            rawUrl.startsWith("https://", ignoreCase = true) || rawUrl.startsWith("http://", ignoreCase = true) ->
                rawUrl.removeSuffix(".git").trimEnd('/')
            repo?.resource_id?.contains('/') == true && !repo.resource_id.contains(' ') ->
                "https://github.com/${repo.resource_id.trim().removePrefix("/").removeSuffix(".git")}"
            repo?.display_name?.contains('/') == true && !repo.display_name.contains(' ') ->
                "https://github.com/${repo.display_name.trim().removePrefix("/").removeSuffix(".git")}"
            else -> null
        }
    }
    val commitWorkspace = remember(currentConv?.isCloud, currentConv?.workspaceUri, linkWorkspace, activeIdeProject?.path, localFileLinks) {
        if (currentConv?.isCloud == true) return@remember null
        val candidate = currentConv?.let { it.workingDirectory?.takeIf { d -> d.isNotBlank() } ?: it.workspaceUri }
            ?.ifBlank { linkWorkspace.orEmpty() }
            ?.removePrefix("file://")?.takeIf { it.startsWith("/") }
        val activePath = activeIdeProject?.path?.removePrefix("file://")?.takeIf { it.startsWith("/") }
        if (!localFileLinks) return@remember candidate ?: activePath
        val candidateExists = candidate != null && File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, candidate)).isDirectory
        val activeExists = activePath != null && File(ai.antigem.data.local.RuntimeEnvironments.hostProjectPath(context, activePath)).isDirectory
        when {
            candidateExists -> candidate
            activeExists -> activePath
            else -> candidate ?: activePath
        }
    }
    val gitLinkScope = ai.antigem.data.local.RustPublicServices.gitConnectionScope()
    val fileLinkHandler = remember(scope, conversations, currentConv?.id, currentConv?.isCloud, linkWorkspace, linkRuntimeId, localFileLinks, activeIdeProject?.path, commitWorkspace, cloudCommitBaseUrl, gitLinkScope, listState, feedSize, isAtBottom) {
        FileLinkHandler(
            previewWorkspace = if (localFileLinks) linkWorkspace else null,
            resolveMediaPath = if (localFileLinks) { raw -> resolveFileReference(parseChatSourceReference(raw)) } else null,
            onOpenCommit = when {
                currentConv?.isCloud == true -> cloudCommitBaseUrl?.let { repoBase ->
                    { hash: String ->
                        runCatching { currentUriHandler.openUri("$repoBase/commit/$hash") }
                            .onFailure { AppToastHelper.showToast("无法打开云端提交链接", ChatToastType.ERROR) }
                    }
                }
                commitWorkspace != null -> { hash: String ->
                    if (gitLinkScope == ai.antigem.data.local.RustPublicServices.gitConnectionScope()) {
                        IdeDaemonManager.requestCommitReference(commitWorkspace, hash)
                        onNavigateToIde()
                    } else AppToastHelper.showToast("Git 连接或运行环境已变化，请重新打开引用。", ChatToastType.ERROR)
                }
                else -> null
            },
            onOpenFile = { rawUrl ->
                try {
                    if (rawUrl.startsWith("https://", true) || rawUrl.startsWith("http://", true) || rawUrl.startsWith("content://", true)) {
                        currentUriHandler.openUri(rawUrl)
                    } else {
                        withChatFile(rawUrl) { path, reference -> fileLinkOpener.open(path, reference.line, reference.column) }
                    }
                } catch (e: Exception) {
                    Log.e("ChatScreen", "Error opening file link $rawUrl", e)
                }
            },
            onOpenFileInDirectory = { rawUrl, directory ->
                withChatFile(rawUrl, directory) { path, ref -> fileLinkOpener.open(path, ref.line, ref.column) }
            },
            onOpenWith = { rawUrl -> withChatFile(rawUrl) { path, _ -> fileLinkOpener.openWith(path) } },
            onShowDetails = { rawUrl -> withChatFile(rawUrl) { path, _ -> onShowFileDetails(path) } },
            onOpenAgentDiff = { eventId, entry ->
                if (entry.diffPreview.isNotBlank()) {
                    scope.launch {
                        val resolvedPath = runCatching {
                            resolveFileReference(parseChatSourceReference(entry.path))
                        }.getOrNull()?.takeIf { it.isNotBlank() } ?: entry.path
                        IdeDaemonManager.openDiffTab(resolvedPath, entry.diffPreview, isStaged = false,
                            agentEventId = "${currentConv?.id.orEmpty()}:$eventId")
                        onNavigateToIde()
                    }
                }
            },
            onOpenConversation = { convId ->
                val cleanId = convId.trim()
                val target = conversations.find { it.id.equals(cleanId, ignoreCase = true) }
                if (target != null) {
                    val currentId = currentConv?.id
                    if (!currentId.isNullOrBlank() && !currentId.equals(target.id, ignoreCase = true)) {
                        saveCurrentScroll()
                        conversationBackStack.add(currentId)
                    }
                    viewModel.selectConversation(target.id)
                    if (drawerState.isOpen) scope.launch { drawerState.close() }
                } else {
                    AppToastHelper.showToast(context.getString(R.string.main_ui_this_conversation_doesn_t_exist), ChatToastType.ERROR)
                }
            }
        )
    }
    LaunchedEffect(fileLinkHandler) {
        ai.antigem.ui.components.ActiveFileLinkHandlerHolder.current = fileLinkHandler
    }
    val safeUriHandler = remember(currentUriHandler, fileLinkHandler) {
        object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) {
                if (uri.startsWith("file://", ignoreCase = true) || uri.startsWith("/")) {
                    fileLinkHandler.onOpenFile(uri)
                } else if (uri.startsWith("conversation://", ignoreCase = true)) {
                    val convId = uri.removePrefix("conversation://").substringBefore("#").substringBefore("/").trim()
                    fileLinkHandler.onOpenConversation(convId)
                } else {
                    try {
                        currentUriHandler.openUri(uri)
                    } catch (e: Exception) {
                        Log.e("ChatScreen", "Failed to open external URI: $uri", e)
                    }
                }
            }
        }
    }
    return ChatLinkHandlers(fileLinkOpener, fileLinkHandler, safeUriHandler)
}

@Composable
internal fun ChatScreenGlobalEffects(
    viewModel: ChatViewModel,
    drawerState: DrawerState,
    isVisible: Boolean,
    conversations: List<ai.antigem.domain.model.Conversation>,
    systemCanSend: Boolean,
    cloudEnabled: Boolean,
    onOpenOpenCodeProviders: () -> Unit,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isAnyGenerationOrTaskActive by viewModel.isAnyGenerationOrTaskActive.collectAsStateWithLifecycle()

    LaunchedEffect(isVisible) {
        if (!isVisible) drawerState.snapTo(DrawerValue.Closed)
    }
    val drawerScreenWidthDp = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val drawerValueBeforeResize = remember(drawerScreenWidthDp) { drawerState.targetValue }
    LaunchedEffect(drawerScreenWidthDp) {
        withFrameNanos { }
        withFrameNanos { }
        if (drawerState.currentValue != drawerValueBeforeResize && !drawerState.isAnimationRunning) {
            drawerState.snapTo(drawerValueBeforeResize)
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.onAppForegrounded()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(isAnyGenerationOrTaskActive) {
        val window = (context as? Activity)?.window
        if (isAnyGenerationOrTaskActive) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    val drawerKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(drawerState.targetValue) {
        if (drawerState.targetValue == DrawerValue.Open) {
            focusManager.clearFocus(force = true)
            drawerKeyboard?.hide()
        }
    }
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) viewModel.onDrawerOpened()
    }
    val enabledAgents by viewModel.enabledAgents.collectAsStateWithLifecycle()
    val isActiveAgent: (ai.antigem.domain.model.AgentKind) -> Boolean = { kind ->
        kind in viewModel.enabledAgents.value &&
            (viewModel.currentConversation.value?.agent ?: viewModel.newChatAgent.value) == kind
    }
    LaunchedEffect(Unit) {
        viewModel.openCodeBackend.toasts.collect {
            if (isActiveAgent(ai.antigem.domain.model.AgentKind.OPENCODE)) {
                AppToastHelper.showToast(it, null)
            }
        }
    }
    LaunchedEffect(Unit) {
        viewModel.codexBackend.toasts.collect {
            if (isActiveAgent(ai.antigem.domain.model.AgentKind.CODEX)) {
                AppToastHelper.showToast(it, null)
            }
        }
    }
    LaunchedEffect(Unit) {
        viewModel.claudeAccount.messages.collect {
            if (isActiveAgent(ai.antigem.domain.model.AgentKind.CLAUDE)) {
                AppToastHelper.showToast(it, null)
            }
        }
    }
    LaunchedEffect(Unit) {
        viewModel.dshBackend.toasts.collect {
            if (isActiveAgent(ai.antigem.domain.model.AgentKind.DSH)) {
                AppToastHelper.showToast(it, null)
            }
        }
    }
    LaunchedEffect(Unit) {
        ai.antigem.ui.opencode.OpenCodeUiEvents.openProviders.collect { onOpenOpenCodeProviders() }
    }
    LaunchedEffect(enabledAgents) {
        if (ai.antigem.domain.model.AgentKind.AGY in enabledAgents) {
            ai.antigem.data.agent.agy.AgyCloud.init(context)
        }
    }
    LaunchedEffect(systemCanSend, cloudEnabled, enabledAgents) {
        if (ai.antigem.domain.model.AgentKind.AGY in enabledAgents && systemCanSend && cloudEnabled) {
            ai.antigem.data.agent.agy.AgyCloud.refreshProjects()
        }
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            viewModel.authFeedbackMessage.collect { msg ->
                if (ai.antigem.domain.model.AgentKind.AGY in viewModel.enabledAgents.value) {
                    AppToastHelper.showToast(msg)
                }
            }
        }
    }
    LaunchedEffect(Unit) { IdeDaemonManager.loadProjects(conversations) }
    LaunchedEffect(Unit) {
        IdeDaemonManager.serverReconnectedEvent.collect { IdeDaemonManager.loadProjects(conversations) }
    }
}
