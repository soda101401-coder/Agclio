package ai.antigem.ui.components

import org.junit.Assert.*
import org.junit.Test

class MarkdownLinkRecognitionTest {
    @Test fun bareWebLinksAndPunctuation() {
        val url = "https://github.com/soda101401-coder/Agclio/actions/runs/46838164200"
        assertEquals(url, WEB_LINK.find("构建链接：$url。")?.value)
        assertEquals(url, trimBareWebLink("$url)."))
        assertEquals("https://example.org/a_(b)", trimBareWebLink("https://example.org/a_(b))."))
        assertEquals("https://example.org/file_", trimBareWebLink("https://example.org/file_"))
        assertTrue(WEB_LINK.matches("www.example.org"))
        assertTrue(WEB_LINK.matches("localhost:8080/health"))
        assertTrue(WEB_LINK.matches("127.0.0.1:8080"))
    }

    @Test fun sourceAndArtifactPaths() {
        for (path in listOf(".github/workflows/build.yml", "compose.yaml", "src/Main.kt:128:5",
            "src/Main.kt#L128-L130", "/tmp/build.apk", "../config/settings.yml", "./Cargo.toml")) {
            assertTrue(path, ARTIFACT_PATH.matches(path))
        }
        assertFalse(ARTIFACT_PATH.matches("git status"))
        assertFalse(ARTIFACT_PATH.matches("https://example.org/main.kt"))
    }

    @Test fun unwrapsParenthesesAroundReferencePillsOnly() {
        assertEquals(
            "补充单测 [A2UiParserTest.kt](file:///a/A2UiParserTest.kt)：增加测试",
            unwrapParenthesizedReferencePills("补充单测（[A2UiParserTest.kt](file:///a/A2UiParserTest.kt)）：增加测试")
        )
        assertEquals(
            "拆出独立文件 [A.kt](file:///a/A.kt) [B.kt](file:///a/B.kt)",
            unwrapParenthesizedReferencePills("拆出独立文件（[A.kt](file:///a/A.kt)、[B.kt](file:///a/B.kt)）")
        )
        assertEquals(
            "推送至 main `0454e6e1d`",
            unwrapParenthesizedReferencePills("推送至 main（`0454e6e1d`）")
        )
        assertEquals(
            "补充单测 [A2UiParserTest.kt](file:///a/A2UiParserTest.kt)：增加测试",
            unwrapParenthesizedReferencePills("补充单测([A2UiParserTest.kt](file:///a/A2UiParserTest.kt))：增加测试")
        )
        assertEquals(
            "Fixed layout [A2UiTable.kt](file:///a/A2UiTable.kt).",
            unwrapParenthesizedReferencePills("Fixed layout ([A2UiTable.kt](file:///a/A2UiTable.kt)).")
        )
        // Normal prose parentheses, function calls, and inline code remain untouched.
        assertEquals(
            "绘制柔和渐隐遮罩（浅色/深色无缝融合）",
            unwrapParenthesizedReferencePills("绘制柔和渐隐遮罩（浅色/深色无缝融合）")
        )
        assertEquals(
            "调用 foo(Main.kt) 和 `bar(A.kt)`",
            unwrapParenthesizedReferencePills("调用 foo(Main.kt) 和 `bar(A.kt)`")
        )
    }
}
