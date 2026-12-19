package ai.antigem.data.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppTitleLanguageTest {

    @Test fun titleMatchesAppLanguageDistinguishesChineseAndEnglish() {
        assertTrue(titleMatchesAppLanguage("修复侧边栏手势冲突", AppTitleLanguage.ZH_HANS))
        assertFalse(titleMatchesAppLanguage("Fix sidebar gesture conflict", AppTitleLanguage.ZH_HANS))
        assertTrue(titleMatchesAppLanguage("Fix sidebar gesture conflict", AppTitleLanguage.EN))
        assertFalse(titleMatchesAppLanguage("修复侧边栏手势冲突", AppTitleLanguage.EN))
        assertFalse(titleMatchesAppLanguage("   ", AppTitleLanguage.ZH_HANS))
    }

    @Test fun codexAndOpenCodeAndClaudePromptsFollowAppLanguage() {
        val zhCodex = buildCodexTitlePrompt("帮我排查崩溃", AppTitleLanguage.ZH_HANS)
        assertTrue(zhCodex.contains("简体中文"))
        assertTrue(zhCodex.toByteArray().size <= 960)

        val enCodex = buildCodexTitlePrompt("Fix crash on startup", AppTitleLanguage.EN)
        assertTrue(enCodex.contains("English"))
        assertTrue(enCodex.toByteArray().size <= 960)

        val zhOpenCode = buildOpenCodeTitlePrompt("优化构建速度", AppTitleLanguage.ZH_HANS, "Optimize build speed")
        assertTrue(zhOpenCode.contains("简体中文"))
        assertTrue(zhOpenCode.contains("Optimize build speed"))

        val enOpenCode = buildOpenCodeTitlePrompt("Optimize build speed", AppTitleLanguage.EN)
        assertTrue(enOpenCode.contains("English"))

        val zhClaude = buildClaudeTitleDescription("检查布局", listOf("screen.png"), AppTitleLanguage.ZH_HANS)
        assertTrue(zhClaude.contains("简体中文"))
        assertTrue(zhClaude.contains("附件：screen.png"))

        val enClaude = buildClaudeTitleDescription("Inspect layout", listOf("screen.png"), AppTitleLanguage.EN)
        assertTrue(enClaude.contains("English"))
        assertTrue(enClaude.contains("Attached files: screen.png"))
    }

    @Test fun fallbackFirstMessageTitleCleansAndTruncates() {
        assertEquals(
            "帮我修一下侧边栏手势冲突",
            fallbackFirstMessageTitle("  帮我修一下侧边栏手势冲突\n附带更多细节")
        )
        assertEquals(
            "一二三四五六七八九十…",
            fallbackFirstMessageTitle("一二三四五六七八九十一二三", maxChars = 10)
        )
    }
}
