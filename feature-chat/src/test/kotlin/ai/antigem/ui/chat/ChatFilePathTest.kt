package ai.antigem.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatFilePathTest {
    @Test
    fun relativeHomeLinkUsesConversationDirectory() {
        assertEquals("/root/.gitignore", resolveChatFileLink(".gitignore", "/root", "/root"))
        assertEquals("/opt/agclio/projects/demo/.gitignore", resolveChatFileLink(".gitignore", "/opt/agclio/projects/demo", "/root"))
    }

    @Test
    fun projectChildrenResolveInsideTheNamedDirectory() {
        val project = "/opt/agclio/projects/Agclio-latest"
        for (child in listOf("AGENTS.md", ".git", ".cargo")) {
            assertEquals("$project/$child", resolveChatFileLink(child, "file://$project/", "/root"))
        }
    }

    @Test
    fun homeRelativeLinksDoNotUseWorkspace() {
        assertEquals("/root/.gitignore", resolveChatFileLink("~/.gitignore", "/opt/agclio/projects/demo", "/root"))
        assertEquals("/root", resolveChatFileLink("~", "/opt/agclio/projects/demo", "/root"))
        assertEquals("/root/docs/a.md", resolveChatFileLink("~/docs/a.md", null, "/root"))
    }

    @Test
    fun preservesAbsoluteAndRemotePaths() {
        assertEquals("/root/.gitignore", resolveChatFileLink("/root/.gitignore", "/workspace", "/root"))
        assertEquals("/srv/project/src/a.kt", resolveChatFileLink("src/a.kt", "file:///srv/project"))
        assertEquals("file.txt", resolveChatFileLink("file.txt", null))
    }
    @Test fun attachmentWithSpacesAndLiteralPlusKeepsExactName() {
        assertEquals(ChatSourceReference("/root/A B+C#L4.txt"), parseChatSourceReference("%2Froot%2FA%20B%2BC%23L4.txt"))
        assertEquals(ChatSourceReference("/root/A+B.kt", 42, 8), parseChatSourceReference("file:///root/A+B.kt:42:8"))
        assertEquals(ChatSourceReference("report#1.md", 12), parseChatSourceReference("report%231.md#L12-L14"))
        assertEquals("/my files/100%/a.kt", resolveChatFileLink("a.kt", "file:///my%20files/100%25"))
    }

    @Test fun mountedWorkspaceIsBoundToTheConversation() {
        assertEquals("/storage/emulated/0/A/a.kt", mapChatWorkspace("/workspace/a.kt", "/storage/emulated/0/A"))
        assertEquals("/workspaces/a.kt", mapChatWorkspace("/workspaces/a.kt", "/project"))
        for (path in listOf("/workspace/../b", "/workspace/a")) {
            val dir = if (path.endsWith("/a")) null else "/project"
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { mapChatWorkspace(path, dir) }
        }
    }

    @Test fun fallbackNeverGuessesAmongDuplicateOrOutOfScopeFiles() {
        assertEquals("/app/A/src/a.kt", uniqueChatMatch("/app/A", "a.kt", listOf("/app/A/src/a.kt", "/app/AB/a.kt")))
        assertEquals(null, uniqueChatMatch("/app/A", "a.kt", listOf("/app/A/../B/a.kt")))
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            uniqueChatMatch("/app/A", "a.kt", listOf("/app/A/src/a.kt", "/app/A/lib/other/a.kt"))
        }
    }

    @Test fun onlyExplicitExternalReadGrantsAreForwarded() {
        val app = "ai.antigcn"
        assertEquals(true, canOpenChatDocument("documents", app, owned = false, hasReadGrant = true))
        assertEquals(false, canOpenChatDocument("documents", app, owned = false, hasReadGrant = false))
        assertEquals(false, canOpenChatDocument("internal", app, owned = true, hasReadGrant = true))
        assertEquals(false, canOpenChatDocument("0@$app.fileprovider", app, owned = false, hasReadGrant = true))
    }
}
