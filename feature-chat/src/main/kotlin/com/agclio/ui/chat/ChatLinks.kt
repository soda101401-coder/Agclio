package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.adb.ShizukuDocuments
import com.agclio.data.daemon.IdeApiClient
import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.data.local.ChatDocumentRequired
import com.agclio.data.preferences.AuthPreferences
import com.agclio.ui.components.AppToastHelper
import com.agclio.ui.components.ChatToastType
import com.agclio.ui.components.FileLinkHandler
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.DrawerState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.launch

@Stable
internal class ChatLinkHandlers(
    val fileLinkOpener: com.agclio.ui.files.FileLinkOpener,
    val fileLinkHandler: FileLinkHandler,
    val safeUriHandler: androidx.compose.ui.platform.UriHandler,
)

@Composable
internal fun rememberChatLinkHandlers(
    viewModel: ChatViewModel,
    conversations: List<com.agclio.domain.model.Conversation>,
    currentConv: com.agclio.domain.model.Conversation?,
    drawerState: DrawerState,
    listState: LazyListState,
    feedSize: Int,
    isAtBottom: Boolean,
    conversationBackStack: MutableList<String>,
    onNavigateToIde: () -> Unit,
    onNavigateToFiles: (() -> Unit)?,
    onPreviewMarkdown: (Pair<String, String>) -> Unit,
    onShowFileDetails: (String) -> Unit,
): ChatLinkHandlers {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentUriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val linkWorkspace = currentConv?.workingDirectory?.takeIf { it.isNotBlank() } ?: currentConv?.workspaceUri
    val activeIdeProject by IdeDaemonManager.activeProject.collectAsStateWithLifecycle()
    val cloudProjectsForLinks by com.agclio.data.session.RustBridgeControlStore.agyCloudProjects.collectAsStateWithLifecycle()
    val linkRuntimeId = currentConv?.let { conversation ->
        viewModel.workspaceRuntimeId(conversation)
    }
    val localFileLinks = currentConv?.let { !it.isCloud } == true &&
        !AuthPreferences.isRemoteEndpoint()
    val fileConnection = com.agclio.data.local.RustPublicServices.editorConnectionScope()
    val remoteFiles = AuthPreferences.isRemoteEndpoint()
    val currentOwner by rememberUpdatedState(Triple(currentConv?.id, linkWorkspace, linkRuntimeId))
    val owner = currentOwner
    val openDocument = key(owner, fileConnection) {
        rememberChatDocumentAccess {
            owner == currentOwner && fileConnection == com.agclio.data.local.RustPublicServices.editorConnectionScope()
        }
    }
    val fileLinkOpener = key(owner, fileConnection) {
        val previewScope = rememberCoroutineScope()
        com.agclio.ui.files.rememberFileLinkOpener(
            onOpenedInIde = onNavigateToIde,
            onPreviewMarkdown = { mdPath ->
                val connection = com.agclio.data.local.RustPublicServices.editorConnectionScope()
                previewScope.launch {
                    val content = try {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            if (connection != com.agclio.data.local.RustPublicServices.editorConnectionScope()) return@withContext null
                            if (!AuthPreferences.isRemoteEndpoint() && !com.agclio.data.local.RustPublicServices.isManagedFilePath(mdPath))
                                File(mdPath).readText()
                            else IdeApiClient.readFile(mdPath)
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) { null }
                    if (connection != com.agclio.data.local.RustPublicServices.editorConnectionScope()) return@launch
                    if (content != null) onPreviewMarkdown(mdPath to content)
                    else AppToastHelper.showToast(context.getString(R.string.workspace_file_cannot_read, File(mdPath).name), ChatToastType.ERROR)
                }
            },
            onShowFolder = onNavigateToFiles?.let { showFiles ->
                { folder: String ->
                    com.agclio.data.files.ExplorerNav.open("screen", folder)
                    showFiles()
                }
            }
        )
    }
    fun currentFileOwner() = owner == currentOwner &&
        fileConnection == com.agclio.data.local.RustPublicServices.editorConnectionScope()
    fun validateOwner() {
        if (!currentFileOwner()) throw java.io.IOException(context.getString(R.string.chat_reference_owner_changed))
    }
    val isNativeDshLink = currentConv?.agent == com.agclio.domain.model.AgentKind.DSH &&
        currentConv.acpProvider == null && !currentConv.isCloud

    suspend fun resolveFileReference(
        reference: ChatSourceReference,
        directoryHint: String? = null,
        clicked: Boolean = false,
        messageId: String? = null,
    ): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            validateOwner()
            if (!localFileLinks && (!remoteFiles || currentConv?.isCloud == true))
                throw java.io.IOException(context.getString(R.string.chat_reference_different_host))
            if (clicked && isNativeDshLink && viewModel.dshRemoteBaseUrl.value.isNotBlank())
                throw java.io.IOException(context.getString(R.string.chat_reference_different_host))
            val dshClick = localFileLinks && clicked && isNativeDshLink
            val origin = if (dshClick && messageId != null && currentConv != null) {
                viewModel.dshFileLinkOrigin(currentConv.id, messageId)
            } else null
            val fileRuntimeId = if (dshClick) origin?.runtimeId else linkRuntimeId
            val runtime = if (localFileLinks) fileRuntimeId?.let {
                com.agclio.data.local.RuntimeEnvironments.byId(context, it)
            } else null
            val home = runtime?.homePath
            val directory = if (dshClick && origin != null) chatBaseDirectory(origin.directory)
                else chatBaseDirectory(linkWorkspace) ?: home
            fun route(path: String): String {
                if (!localFileLinks) return path
                return com.agclio.data.local.RustPublicServices.chatFilePath(context, path, fileRuntimeId)
            }
            val raw = reference.path
            if (raw.isBlank()) throw java.io.IOException(context.getString(R.string.chat_reference_blank))
            if (directoryHint != null && localFileLinks && directory == home &&
                '/' !in raw && raw !in setOf(".", "..", "~")) {
                val hinted = resolveChatFileLink(raw, directoryHint, home)
                if (com.agclio.data.local.RustPublicServices.sharedReadableFile(hinted) != null)
                    return@withContext route(hinted)
            }
            val direct = route(resolveChatFileLink(raw, directory, home))
            if (raw.startsWith("/") || raw.startsWith("~") || ".." in raw.split('/') || directory == null)
                return@withContext direct
            if (localFileLinks && !com.agclio.data.local.RustPublicServices.isManagedFilePath(direct))
                return@withContext direct
            val root = route(directory).trimEnd('/')
            if (root.isBlank() || !direct.startsWith("$root/") ||
                localFileLinks && !com.agclio.data.local.RustPublicServices.isManagedFilePath(root))
                return@withContext direct
            if (com.agclio.data.files.FileProbe.probe(direct) !is com.agclio.data.files.FileProbe.Result.Unavailable)
                return@withContext direct
            val query = raw.removePrefix("./").trimEnd('/')
            if (query.isBlank()) return@withContext direct
            val rootName = root.substringAfterLast('/')
            if (query.startsWith("$rootName/")) {
                val stripped = route("$root/" + query.substringAfter('/'))
                if (com.agclio.data.files.FileProbe.probe(stripped) !is com.agclio.data.files.FileProbe.Result.Unavailable)
                    return@withContext stripped
            }
            val wantDir = raw.endsWith("/")
            val results = com.agclio.data.files.FileExplorerApi.searchFileNames(root, query.substringAfterLast('/'), 50, !wantDir)
            if (results.size >= 50) throw java.io.IOException(context.getString(R.string.chat_reference_many))
            val paths = results.filter { it.isDir == wantDir }.map { it.path }
            uniqueChatMatch(root, query, paths)?.let(::route) ?: direct
        }

    fun withChatFile(
        rawUrl: String,
        directoryHint: String? = null,
        messageId: String? = null,
        onPhoneCopy: ((File) -> Unit)? = null,
        action: (String, ChatSourceReference) -> Unit,
    ) {
        scope.launch {
            try {
                val reference = parseChatSourceReference(rawUrl)
                val path = try {
                    resolveFileReference(reference, directoryHint, clicked = true, messageId = messageId)
                } catch (e: ChatDocumentRequired) {
                    if (!currentFileOwner()) return@launch
                    if (onPhoneCopy == null) {
                        openDocument(null, e.displayName)
                        return@launch
                    }
                    val focus = viewModel.attachmentFocus()
                    val origin = viewModel.currentSendOrigin().snapshot()
                    fun sameFocus() = currentFileOwner() && viewModel.attachmentFocus() == focus
                    val copy = ShizukuDocuments.copySelectedFile(context, e, ::sameFocus)
                    if (!sameFocus() || !origin.matchesDestination(viewModel.currentSendOrigin().snapshot())) return@launch
                    if (copy != null) onPhoneCopy(copy) else openDocument(null, e.displayName)
                    return@launch
                }
                validateOwner()
                if (path.isNotBlank()) action(path, reference)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val fallback = context.getString(R.string.workspace_file_cannot_read, rawUrl)
                AppToastHelper.showToast(com.agclio.data.files.FileExplorerApi.localizeError(e.message, fallback), ChatToastType.ERROR)
            }
        }
    }
    val cloudCommitBaseUrl = remember(currentConv?.isCloud, currentConv?.cloudProjectId, cloudProjectsForLinks) {
        if (currentConv?.isCloud != true) return@remember null
        val targetId = currentConv.cloudProjectId?.takeIf { it.isNotBlank() }
            ?: com.agclio.data.session.RustBridgeControlStore.selectedAgyCloudProjectId.value
        val project = cloudProjectsForLinks.firstOrNull { it.id == targetId } ?: cloudProjectsForLinks.firstOrNull()
        val rawUrl = project?.repositoryUrl?.trim().orEmpty()
        when {
            rawUrl.startsWith("https://", ignoreCase = true) || rawUrl.startsWith("http://", ignoreCase = true) ->
                rawUrl.removeSuffix(".git").trimEnd('/')
            rawUrl.contains('/') && !rawUrl.contains(' ') ->
                "https://github.com/${rawUrl.removePrefix("/").removeSuffix(".git")}"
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
        val candidateExists = candidate != null && File(com.agclio.data.local.RuntimeEnvironments.hostProjectPath(context, candidate)).isDirectory
        val activeExists = activePath != null && File(com.agclio.data.local.RuntimeEnvironments.hostProjectPath(context, activePath)).isDirectory
        when {
            candidateExists -> candidate
            activeExists -> activePath
            else -> candidate ?: activePath
        }
    }
    val gitLinkScope = com.agclio.data.local.RustPublicServices.gitConnectionScope()
    val latestConversations by rememberUpdatedState(conversations)
    val latestBackStack by rememberUpdatedState(conversationBackStack)
    val latestUriHandler by rememberUpdatedState(currentUriHandler)
    val latestOnNavigateToIde by rememberUpdatedState(onNavigateToIde)
    val latestOnShowFileDetails by rememberUpdatedState(onShowFileDetails)
    // Keep the resolver stable on scroll/stream updates, but invalidate on ownership changes.
    val fileLinkHandler = remember(
        scope, viewModel, fileLinkOpener, fileConnection, owner, currentConv?.acpProvider,
        currentConv?.isCloud, localFileLinks, remoteFiles, commitWorkspace,
        cloudCommitBaseUrl, gitLinkScope, drawerState, isNativeDshLink,
    ) {
        fun openPhoneCopy(file: File) {
            val focus = viewModel.attachmentFocus()
            val destination = viewModel.currentSendOrigin().snapshot()
            val sameDestination = {
                currentFileOwner() && viewModel.attachmentFocus() == focus &&
                    destination.matchesDestination(viewModel.currentSendOrigin().snapshot())
            }
            fileLinkOpener.openWith(file.absolutePath, onAttach = {
                if (sameDestination()) {
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    viewModel.addAttachmentsFromUrisImpl(listOf(uri), context, sameDestination)
                }
            })
        }
        fun openFile(rawUrl: String, messageId: String? = null) {
            try {
                if (rawUrl.startsWith("content://", true)) {
                    openDocument(Uri.parse(rawUrl), "")
                } else if (rawUrl.startsWith("https://", true) || rawUrl.startsWith("http://", true)) {
                    latestUriHandler.openUri(rawUrl)
                } else {
                    withChatFile(rawUrl, messageId = messageId, onPhoneCopy = ::openPhoneCopy) { path, reference ->
                        fileLinkOpener.open(path, reference.line, reference.column)
                    }
                }
            } catch (e: Exception) {
                AppToastHelper.showToast(context.getString(R.string.chat_reference_open), ChatToastType.ERROR)
            }
        }
        val handler = FileLinkHandler(
            previewWorkspace = if (localFileLinks) linkWorkspace else null,
            previewWorkspaceRequired = true,
            preparePreviewScreenshotAttachment = {
                val focus = viewModel.attachmentFocus()
                val destination = viewModel.currentSendOrigin().snapshot()
                val sameDestination = {
                    currentFileOwner() && viewModel.currentConversation.value?.readOnly != true &&
                        viewModel.attachmentFocus() == focus &&
                        destination.matchesDestination(viewModel.currentSendOrigin().snapshot())
                }
                val attach: (Uri) -> Boolean = { uri ->
                    sameDestination().also { current ->
                        if (current) viewModel.addAttachmentsFromUrisImpl(listOf(uri), context, sameDestination)
                    }
                }
                attach
            },
            resolveMediaPath = if (localFileLinks) { raw -> resolveFileReference(parseChatSourceReference(raw)) } else null,
            onOpenCommit = when {
                currentConv?.isCloud == true -> cloudCommitBaseUrl?.let { repoBase ->
                    { hash: String ->
                        runCatching { latestUriHandler.openUri("$repoBase/commit/$hash") }
                            .onFailure { AppToastHelper.showToast(context.getString(R.string.chat_reference_commit), ChatToastType.ERROR) }
                    }
                }
                commitWorkspace != null -> { hash: String ->
                    if (gitLinkScope == com.agclio.data.local.RustPublicServices.gitConnectionScope()) {
                        IdeDaemonManager.requestCommitReference(commitWorkspace, hash)
                        latestOnNavigateToIde()
                    } else AppToastHelper.showToast(context.getString(R.string.chat_reference_git), ChatToastType.ERROR)
                }
                else -> null
            },
            onOpenAgentDiff = { eventId, entry ->
                if (entry.diffPreview.isNotBlank()) {
                    scope.launch {
                        val resolvedPath = runCatching {
                            resolveFileReference(parseChatSourceReference(entry.path))
                        }.getOrNull()?.takeIf { it.isNotBlank() } ?: entry.path
                        IdeDaemonManager.openDiffTab(resolvedPath, entry.diffPreview, isStaged = false,
                            agentEventId = "${currentConv?.id.orEmpty()}:$eventId",
                            diffReviewOrigin = currentConv?.id?.takeIf { it.isNotBlank() },
                            diffReviewWorkspace = linkWorkspace?.takeIf { it.isNotBlank() })
                        latestOnNavigateToIde()
                    }
                }
            },
            onOpenConversation = { convId ->
                val cleanId = convId.trim()
                val target = latestConversations.find { it.id.equals(cleanId, ignoreCase = true) }
                if (target != null) {
                    val currentId = currentConv?.id
                    if (!currentId.isNullOrBlank() && !currentId.equals(target.id, ignoreCase = true)) {
                        latestBackStack.add(currentId)
                    }
                    viewModel.selectConversation(target.id)
                    if (drawerState.isOpen) scope.launch { drawerState.close() }
                } else {
                    AppToastHelper.showToast(context.getString(R.string.main_ui_this_conversation_doesn_t_exist), ChatToastType.ERROR)
                }
            }
        )
        fun atMessage(messageId: String?) = handler.copy(
            onOpenFile = { openFile(it, messageId) },
            onOpenFileInDirectory = { raw, directory ->
                withChatFile(raw, directory, messageId, onPhoneCopy = ::openPhoneCopy) { path, ref ->
                    fileLinkOpener.open(path, ref.line, ref.column)
                }
            },
            onOpenWith = { raw ->
                withChatFile(raw, messageId = messageId, onPhoneCopy = ::openPhoneCopy) { path, _ -> fileLinkOpener.openWith(path) }
            },
            onShowDetails = { raw ->
                withChatFile(raw, messageId = messageId) { path, _ -> latestOnShowFileDetails(path) }
            },
        )
        val unscoped = atMessage(null)
        if (localFileLinks && isNativeDshLink) unscoped.copy(forMessage = { atMessage(it) })
        else unscoped
    }
    LaunchedEffect(fileLinkHandler) {
        com.agclio.ui.components.ActiveFileLinkHandlerHolder.current = fileLinkHandler
    }
    val safeUriHandler = remember(currentUriHandler, fileLinkHandler) {
        object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) {
                if (uri.startsWith("file://", true) || uri.startsWith("content://", true) || uri.startsWith("/")) {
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
