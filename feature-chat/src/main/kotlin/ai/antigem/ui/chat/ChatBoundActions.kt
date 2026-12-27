package ai.antigem.ui.chat

import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.local.hasSharedBridgeCapability
import ai.antigem.data.local.sharedBridgeScope
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.ui.cloud.CloudRunCommandDialog
import ai.antigem.ui.cloud.cloudRunCommandPrompt
import ai.antigem.ui.git.GitWorkbenchSheet
import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/** The Cloud prompt uses the selected AGY Hub, including when the hub itself is local. */
internal fun agyCloudExecutionRoute(): String {
    val owner = ai.antigem.data.session.RustBridgeControlStore.currentAgyCloudOwner()
    if (owner != null) return "${owner.host}:${owner.runtimeId}:${owner.generation}:${owner.profile}:${owner.account}"
    val status = LocalServerManager.agyHubPreviewStatus.value
    return "${ai.antigem.data.local.RustPublicServices.sharedBridgeScope()}:${status.runtimeId}:${status.hostGeneration}:${status.generation}:${status.accountRevision}:${ai.antigem.data.remote.AgyAccounts.executionGeneration}"
}

private fun ChatViewModel.chatActionTarget(
    gitPath: String? = null,
): ChatActionTarget? {
    val conversation = currentConversation.value
    val chat = conversation?.let(ChatActionConversation::from)
    val app = getApplication<Application>()
    val destination = currentSendOrigin().snapshot().copy(attachmentIds = emptySet())
    return if (gitPath == null) {
        if (chat == null || chat.readOnly || chat.agent != AgentKind.AGY || chat.acpProvider != null || chat.paseo || chat.cloudProjectId == null) return null
        ChatActionTarget(chat, destination)
    } else {
        if (conversation?.isCloud == true || chat?.cloudProjectId != null || chat?.paseo == true || currentConversation.value?.readOnly == true) return null
        val remote=AuthPreferences.isRemoteEndpoint()
        if(remote&&!ai.antigem.data.local.RustPublicServices.hasSharedBridgeCapability("workspace-worktrees-v1"))return null
        fun appPath(raw:String?):String=if(remote)raw.orEmpty().removePrefix("file://").trimEnd('/') else RuntimeEnvironments.appWorkspacePath(app,raw)
        val workspace = appPath(chat?.workspaceUri).ifBlank { appPath(IdeDaemonManager.activeProject.value?.path) }
        if (workspace.isBlank() || appPath(gitPath) != workspace) return null
        val runtimeId = if (remote || conversation == null) RuntimeEnvironments.current(app).id
            else workspaceRuntimeId(conversation) ?: return null
        if (RuntimeEnvironments.byId(app, runtimeId) == null) return null
        ChatActionTarget(chat, destination, ChatActionTarget.GitRuntime(
            runtimeId, LinuxEnvironmentManager.executorChanges.value, gitPath,
        ))
    }
}

internal fun ChatViewModel.openChatCloudCommand(expected: Conversation?) {
    val target = chatActionTarget() ?: return
    if (expected?.let(ChatActionConversation::from) == target.chat) {
        chatBoundActions.open(ChatBoundAction.CloudCommand(target))
    }
}

internal fun ChatViewModel.openChatGitWorkbench(expected: Conversation?, path: String, openWorktrees: Boolean = false) {
    val target = chatActionTarget(path) ?: return
    if (expected?.let(ChatActionConversation::from) == target.chat) {
        chatBoundActions.open(ChatBoundAction.GitWorkbench(target, openWorktrees))
    }
}

internal fun ChatViewModel.selectChatGitWorktree(expected: Conversation?, path: String, target: String, name: String) {
    val scope = chatActionTarget(path) ?: return
    if(expected?.let(ChatActionConversation::from)==scope.chat){
        val app=getApplication<Application>();val runtime=RuntimeEnvironments.byId(app,scope.gitRuntime?.id ?: return) ?: return
        viewModelScope.launch{
            ai.antigem.data.git.WorkspaceGitRepository.selectWorktree(app,path,target,runtime).onSuccess{confirmed->
                if(chatActionTarget(path)==scope)selectVerifiedWorktree(ProjectItem(name,confirmed.path),runtime.id)
            }.onFailure{if(chatActionTarget(path)==scope)agentUiHooks.onErrorMessage(it.message?:"Worktree selection unavailable")}
        }
    }
}

@Composable
internal fun ChatBoundActionDialogs(viewModel: ChatViewModel, onUserSentMessage: () -> Unit) {
    val shown by viewModel.chatBoundActions.state.collectAsStateWithLifecycle()
    val action = shown ?: return
    val app = viewModel.getApplication<Application>()
    val gitPath = action.target.gitRuntime?.path
    fun isCurrent(): Boolean = viewModel.chatBoundActions.isCurrent(action, viewModel.chatActionTarget(gitPath))
    fun close() = viewModel.chatBoundActions.close(action)

    LaunchedEffect(viewModel, action) {
        merge(
            viewModel.currentConversation.map { it?.let(ChatActionConversation::from) }.distinctUntilChanged().map { Unit },
            viewModel.authPreferences.observeRemoteMode().map { Unit },
            viewModel.authPreferences.agyBridgeHttpUrl.map { Unit },
            viewModel.authPreferences.agyHubUrl.map { Unit },
            RuntimeEnvironments.observeCurrent(app).map { Unit },
            LocalServerManager.agyHubPreviewStatus.map { Unit },
            IdeDaemonManager.activeProject.map { Unit },
        ).collect { if (!isCurrent()) close() }
    }

    key(action) {
        when (action) {
            is ChatBoundAction.CloudCommand -> CloudRunCommandDialog(
                onRun = { command ->
                    if (isCurrent()) {
                        close()
                        val result = viewModel.sendMessage(cloudRunCommandPrompt(command))
                        if (result == SendMessageResult.SUBMITTED || result == SendMessageResult.QUEUED_FOR_UPLOAD) {
                            onUserSentMessage()
                        }
                    }
                },
                onDismiss = ::close,
            )
            is ChatBoundAction.GitWorkbench -> GitWorkbenchSheet(
                workspacePath = checkNotNull(gitPath),
                openWorktreesInitially = action.openWorktrees||AuthPreferences.isRemoteEndpoint(),
                worktreesOnly=AuthPreferences.isRemoteEndpoint(),
                isTargetCurrent = ::isCurrent,
                boundRuntime = remember(action) { RuntimeEnvironments.byId(app, checkNotNull(action.target.gitRuntime).id) },
                onSelectWorkspace = { targetPath, targetName ->
                    isCurrent() && viewModel.selectVerifiedWorktree(ProjectItem(targetName, targetPath),checkNotNull(action.target.gitRuntime).id)
                },
                onOpenComparisonSession = { key, path, runtimeId ->
                    if (!isCurrent() || key.profile != viewModel.rustSessionHub.chatStorageProfile() ||
                        (!AuthPreferences.isRemoteEndpoint() && runtimeId != RuntimeEnvironments.current(app).id)) false
                    else {
                        val backend = viewModel.backendRegistry.rustBackend(key.provider)
                        if (backend == null || backend.currentRunHost().scope != ai.antigem.data.local.RustPublicServices.sharedBridgeScope()) false else {
                            // The exact native key was checked against Rust's canonical workspace receipt by the comparison UI.
                            viewModel.saveCurrentAttachments()
                            viewModel.clearPendingThreadContexts()
                            viewModel.backendRegistry.detachAllExceptProvider(key.provider)
                            backend.selectConversation(key.conversationId)
                            viewModel.restoreAttachmentsFor(key.conversationId)
                            IdeDaemonManager.setActiveProject(ProjectItem(path.substringAfterLast('/'), path))
                            close()
                            true
                        }
                    }
                },
                onDismiss = ::close,
            )
        }
    }
}
