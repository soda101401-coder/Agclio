package ai.antigem.ui.chat

import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.daemon.ProjectItem
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AgyAccounts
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/** The Cloud prompt uses the selected AGY Hub, including when the hub itself is local. */
internal fun agyCloudExecutionRoute(): String {
    val status = LocalServerManager.agyHubPreviewStatus.value
    return "${status.runtimeId}:${status.hostGeneration}:${status.generation}:${status.accountRevision}:${AgyAccounts.executionGeneration}"
}

private fun ChatViewModel.chatActionTarget(
    gitPath: String? = null,
): ChatActionTarget? {
    val chat = currentConversation.value?.let(ChatActionConversation::from)
    val app = getApplication<Application>()
    val destination = currentSendOrigin().snapshot().copy(attachmentIds = emptySet())
    return if (gitPath == null) {
        if (chat == null || chat.readOnly || chat.agent != AgentKind.AGY || chat.acpProvider != null || chat.paseo || chat.cloudProjectId == null) return null
        ChatActionTarget(chat, destination)
    } else {
        if (chat?.cloudProjectId != null || chat?.paseo == true || AuthPreferences.isRemoteEndpoint()) return null
        fun appPath(raw: String?): String = RuntimeEnvironments.appWorkspacePath(app, raw)
        val workspace = appPath(chat?.workspaceUri).ifBlank { appPath(IdeDaemonManager.activeProject.value?.path) }
        if (workspace.isBlank() || appPath(gitPath) != workspace) return null
        ChatActionTarget(chat, destination, ChatActionTarget.GitRuntime(
            RuntimeEnvironments.current(app).id, LinuxEnvironmentManager.executorChanges.value, gitPath,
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
    if (expected != null && ChatActionConversation.from(expected) == scope.chat) selectChatWorkspace(ProjectItem(name, target))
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
                openWorktreesInitially = action.openWorktrees,
                isTargetCurrent = ::isCurrent,
                boundRuntime = remember(action) { RuntimeEnvironments.current(app) },
                onSelectWorkspace = if (action.target.chat == null) null else { targetPath, targetName ->
                    isCurrent() && viewModel.selectChatWorkspace(ProjectItem(targetName, targetPath))
                },
                onDismiss = ::close,
            )
        }
    }
}
