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
}
