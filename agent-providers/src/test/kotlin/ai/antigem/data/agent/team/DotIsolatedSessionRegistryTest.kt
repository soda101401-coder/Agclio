package ai.antigem.data.agent.team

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
}
