package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import org.junit.Assert.*
import org.junit.Test

class ChatBoundActionStateTest {
    private val chatA = Conversation(
        id = "chat-A", sessionId = "native-A", agent = AgentKind.AGY, workspaceUri = "/workspace",
        cloudProjectId = "cloud-A",
    )

    private fun target(chat: Conversation = chatA, route: String = "host-A") = ChatActionTarget(
        ChatActionConversation.from(chat),
        SendOriginSnapshot(chat.id, chat.agent.name, chat.paseo, route, chat.workspaceUri, chat.acpProvider,
            chat.isCloud, cloudProjectId = chat.cloudProjectId),
    )

    @Test fun cloudConfirmCannotCrossChatProjectOrLiveHost() {
        val slot = ChatBoundActionSlot()
        val opened = ChatBoundAction.CloudCommand(target())
        slot.open(opened)

        assertFalse(slot.isCurrent(opened, target(chatA.copy(id = "chat-B"))))
        assertFalse(slot.isCurrent(opened, target(chatA.copy(sessionId = "native-replaced"))))
        assertFalse(slot.isCurrent(opened, target(chatA.copy(cloudProjectId = "cloud-B"))))
        assertFalse(slot.isCurrent(opened, target(chatA.copy(acpProvider = "agy"))))
        assertFalse(slot.isCurrent(opened, target(chatA.copy(readOnly = true))))
        assertFalse(slot.isCurrent(opened, target(route = "host-B")))
        assertTrue(slot.isCurrent(opened, target(chatA.copy(title = "renamed", stepCount = 4))))
        assertFalse(target().destination.matchesDestination(target(chatA.copy(cloudProjectId = "cloud-B")).destination))
    }

    @Test fun worktreeCannotApplyIntoReplacedWorkspaceOrRuntime() {
        val slot = ChatBoundActionSlot()
        val local = chatA.copy(cloudProjectId = null, agent = AgentKind.CODEX)
        val binding = ChatActionTarget.GitRuntime("debian", executorRevision = 1, path = "/workspace")
        val original = target(local).copy(gitRuntime = binding)
        val opened = ChatBoundAction.GitWorkbench(original, openWorktrees = true)
        slot.open(opened)

        assertFalse(slot.isCurrent(opened, target(local.copy(id = "chat-B")).copy(gitRuntime = binding)))
        assertFalse(slot.isCurrent(opened, target(local.copy(workspaceUri = "/elsewhere")).copy(gitRuntime = binding)))
        assertFalse(slot.isCurrent(opened, target(local.copy(workingDirectory = "/elsewhere")).copy(gitRuntime = binding)))
        assertFalse(slot.isCurrent(opened, original.copy(gitRuntime = binding.copy(id = "ubuntu"))))
        assertFalse(slot.isCurrent(opened, original.copy(gitRuntime = binding.copy(executorRevision = 2))))
        assertTrue(slot.isCurrent(opened, original))
    }

    @Test fun workspaceOnlyGitNeverBecomesBoundToNewConversation() {
        val slot = ChatBoundActionSlot()
        val workspace = ChatActionTarget(
            chat = null,
            destination = SendOriginSnapshot(null, null, false, "local"),
            gitRuntime = ChatActionTarget.GitRuntime("debian", 1, "/workspace"),
        )
        val opened = ChatBoundAction.GitWorkbench(workspace, openWorktrees = false)
        slot.open(opened)

        assertTrue(slot.isCurrent(opened, workspace))
        assertFalse(slot.isCurrent(opened, workspace.copy(chat = ChatActionConversation.from(chatA))))
        assertFalse(slot.isCurrent(opened, workspace.copy(
            gitRuntime = ChatActionTarget.GitRuntime("debian", 1, "/different-workspace"),
        )))
    }

    @Test fun callbackFromClosedWindowCannotDispatchOrDismissReopenedWindow() {
        val slot = ChatBoundActionSlot()
        val old = ChatBoundAction.CloudCommand(target())
        val fresh = ChatBoundAction.CloudCommand(target())
        slot.open(old)
        slot.open(fresh)
        slot.close(old)

        assertFalse(slot.isCurrent(old, target()))
        assertTrue(slot.isCurrent(fresh, target()))
    }
}
