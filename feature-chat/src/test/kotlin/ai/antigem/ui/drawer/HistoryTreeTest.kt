package ai.antigem.ui.drawer

import ai.antigem.domain.model.Conversation
import org.junit.Assert.*
import org.junit.Test

class HistoryTreeTest {
    @Test fun sameFolderNameDoesNotMergeDifferentPaths() {
        val first = Conversation(id = "a", workspaceUri = "file:///projects/home")
        val second = Conversation(id = "b", workspaceUri = "/other/home")
        assertNotEquals(historyWorkspaceKey(first, emptySet()), historyWorkspaceKey(second, emptySet()))
        assertEquals(historyWorkspaceKey(first, emptySet()), historyWorkspaceKey(first.copy(workspaceUri = "/projects/home/"), emptySet()))
        assertEquals("home", historyWorkspaceLabel(historyWorkspaceKey(first, emptySet()), first))
        assertEquals("/projects/home", historyWorkspaceDescription(historyWorkspaceKey(first, emptySet()), first))
        assertNotEquals(historyWorkspaceKey(first, emptySet()), historyWorkspaceKey(first.copy(cloudProjectId = "project"), emptySet()))
    }

    @Test fun parentSelectionRevealsOnlyAncestors() {
        val root = Conversation(id = "root")
        val child = Conversation(id = "child", parentConversationId = "root")
        val grandchild = Conversation(id = "grandchild", parentConversationId = "child")
        val all = listOf(root, child, grandchild)
        assertTrue(historyAncestorIds(all, root.id).isEmpty())
        assertEquals(listOf("root"), historyAncestorIds(all, child.id))
        val ancestors = historyAncestorIds(all, grandchild.id)
        assertEquals(listOf("child", "root"), ancestors)
        val byParent = mapOf("root" to listOf(child), "child" to listOf(grandchild))
        assertEquals(listOf("root"), buildVisibleChatTree(listOf(root), byParent, emptySet()).map { it.conv.id })
        assertEquals(listOf("root", "child", "grandchild"), buildVisibleChatTree(listOf(root), byParent, ancestors.toSet()).map { it.conv.id })
    }

    @Test fun olderSelectedConversationStaysVisibleInPreview() {
        val chats = (1..9).map { Conversation(id = it.toString()) }
        assertEquals(chats.take(5), historyPreviewChats(chats, null, false))
        assertEquals(chats.take(5) + chats.last(), historyPreviewChats(chats, "9", false))
        assertEquals(chats, historyPreviewChats(chats, "9", true))
    }
}
