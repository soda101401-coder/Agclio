package ai.antigem.data.agent.team

import ai.antigem.data.agent.ChatSessionStore
import ai.antigem.data.agent.NativeConversationCatalog
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DotIsolatedSessionRegistryTest {

    @Test
    fun `matches dot sandbox workspace paths across formats`() {
        assertTrue(
            DotIsolatedSessionRegistry.isDotIsolatedMetadata(
                workspaceUri = "/root/.agclio/profiles/default/team-dot/workspace",
                title = "今晚聊聊天",
            )
        )
        assertTrue(
            DotIsolatedSessionRegistry.isDotIsolatedMetadata(
                workspaceUri = "file:///data/user/0/ai.antigem/files/team-dot/workspace/",
                title = "New Chat",
            )
        )
        assertTrue(
            DotIsolatedSessionRegistry.isDotIsolatedMetadata(
                workspaceUri = "file:///root/team-dot/workspace/subdir",
                title = "随便聊聊",
            )
        )
        assertTrue(
            DotIsolatedSessionRegistry.isDotIsolatedMetadata(
                workspaceUri = "/root/profiles/p1/team-dot",
                title = "Dot",
            )
        )
    }

    @Test
    fun `matches legacy leaked dot prompt titles and summaries`() {
        assertTrue(
            DotIsolatedSessionRegistry.isDotIsolatedMetadata(
                workspaceUri = "file:///root",
                title = "You are Dot, a personal IM companion (isolated from workspace and coding sessions). Reply in the user's language.",
            )
        )
        assertTrue(
            DotIsolatedSessionRegistry.isDotIsolatedMetadata(
                workspaceUri = "/root",
                title = "New Chat",
                summary = "You are Dot, a personal IM companion — casual chat",
            )
        )
        assertTrue(
            DotIsolatedSessionRegistry.isDotIsolatedMetadata(
                workspaceUri = "",
                title = "prefix (isolated from workspace and coding sessions)",
            )
        )
    }

    @Test
    fun `does not filter normal workspace conversations`() {
        assertFalse(
            DotIsolatedSessionRegistry.isDotIsolatedMetadata(
                workspaceUri = "file:///root",
                title = "帮我修一下 Team Dot 的历史隔离逻辑",
            )
        )
        assertFalse(
            DotIsolatedSessionRegistry.isDotIsolatedMetadata(
                workspaceUri = "/home/user/projects/Agclio",
                title = "Dot 动画卡顿排查",
                summary = "讨论了 Dot 页面和主会话的分流方案",
            )
        )
        assertFalse(
            DotIsolatedSessionRegistry.isDotIsolatedMetadata(
                workspaceUri = "",
                title = "DeepSeek-V4.1-Flash 测试",
            )
        )
    }

    @Test
    fun `native conversation catalog excludes dot isolated rows from publish and acknowledge`() {
        val rows = MutableStateFlow<List<Conversation>>(emptyList())
        val store = ChatSessionStore()
        val catalog = NativeConversationCatalog(
            rows = rows,
            store = store,
            running = emptySet(),
            projectLocalRunning = false,
            exclude = { conv ->
                DotIsolatedSessionRegistry.isDotIsolatedMetadata(
                    workspaceUri = conv.workspaceUri,
                    title = conv.title,
                    summary = conv.summary,
                )
            },
        )

        val mainConv = Conversation(
            id = "main-1",
            sessionId = "main-1",
            title = "主会话重构",
            workspaceUri = "file:///root/Agclio",
            agent = AgentKind.CODEX,
            updatedAt = 200L,
        )
        val dotSandboxConv = Conversation(
            id = "dot-1",
            sessionId = "dot-1",
            title = "你会说安慰人的话吗",
            workspaceUri = "file:///root/profiles/default/team-dot/workspace",
            agent = AgentKind.CODEX,
            updatedAt = 300L,
        )
        val legacyDotConv = Conversation(
            id = "dot-legacy",
            sessionId = "dot-legacy",
            title = "You are Dot, a personal IM companion (isolated from workspace and coding sessions).",
            workspaceUri = "file:///root",
            agent = AgentKind.CODEX,
            updatedAt = 400L,
        )

        catalog.publish(listOf(mainConv, dotSandboxConv, legacyDotConv))
        assertEquals(listOf("main-1"), rows.value.map { it.id })

        catalog.acknowledge(dotSandboxConv.copy(updatedAt = 500L))
        assertEquals(listOf("main-1"), rows.value.map { it.id })
    }
}
