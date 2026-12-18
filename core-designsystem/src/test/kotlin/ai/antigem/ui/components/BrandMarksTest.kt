package ai.antigem.ui.components

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ModelFamily
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrandMarksTest {

    @Test
    fun forAgent_mapsAllSupportedAgents() {
        assertEquals("antigravity", BrandMarks.forAgent(AgentKind.AGY).monoAsset)
        assertEquals("antigravity-color", BrandMarks.forAgent(AgentKind.AGY).colorAsset)
        assertEquals("claude", BrandMarks.forAgent(AgentKind.CLAUDE).monoAsset)
        assertEquals("claude-color", BrandMarks.forAgent(AgentKind.CLAUDE).colorAsset)
        assertEquals("codex", BrandMarks.forAgent(AgentKind.CODEX).monoAsset)
        assertEquals("opencode", BrandMarks.forAgent(AgentKind.OPENCODE).monoAsset)
        assertNull(BrandMarks.forAgent(AgentKind.OPENCODE).colorAsset)
    }

    @Test
    fun forAcpAgent_usesAgentIdentityRatherThanApiProviderOrModelBrand() {
        listOf(
            "  AGY " to "antigravity", "antigravity-acp" to "antigravity",
            "claude-acp" to "claude", "codex-acp" to "codex",
            "opencode" to "opencode", "opencode-v2" to "opencode",
            "deepseek-harness" to "deepseek", "dsh" to "deepseek",
            "gemini" to "gemini", "qwen-code" to "qwen",
            "kimi" to "kimi", "kimi-code" to "kimi",
            "github-copilot-cli" to "copilot", "github-copilot" to "copilot",
        ).forEach { (id, mark) ->
            assertEquals(id, mark, BrandMarks.forAcpAgent(id)?.monoAsset)
        }
        listOf(null, "", "some-opencode-proxy", "openai", "dashscope", "claude-sonnet", "cursor", "mistral-vibe")
            .forEach { id -> assertNull("Avoid guessing a brand for $id", BrandMarks.forAcpAgent(id)) }
    }

    @Test
    fun forModel_prefersExplicitModelIdentityAndReturnsNullForUnknown() {
        assertEquals("claude", BrandMarks.forModel("claude-sonnet-4-5", "Claude Sonnet 4.5")?.monoAsset)
        assertEquals("gemini", BrandMarks.forModel("gemini-2.5-pro", "Gemini 2.5 Pro")?.monoAsset)
        assertEquals("openai", BrandMarks.forModel("gpt-5.4", "GPT-5.4")?.monoAsset)
        assertEquals("openai", BrandMarks.forModel("o3-mini", "o3-mini")?.monoAsset)
        assertEquals("deepseek", BrandMarks.forModel("openrouter/deepseek-r1", "DeepSeek R1")?.monoAsset)
        assertEquals("qwen", BrandMarks.forModel("qwen3-coder-plus", "Qwen3 Coder")?.monoAsset)
        assertEquals("kimi", BrandMarks.forModel("kimi-k2-0905-preview", "Kimi K2")?.monoAsset)
        assertEquals("zhipu", BrandMarks.forModel("glm-4.6", "GLM 4.6")?.monoAsset)
        assertNull(BrandMarks.forModel("acme-custom-model-v1", "My Private Model"))
    }

    @Test
    fun forProvider_mapsKnownProvidersAndReturnsNullForUnknown() {
        assertEquals("anthropic", BrandMarks.forProvider("anthropic", "Anthropic API")?.monoAsset)
        assertEquals("openai", BrandMarks.forProvider("openai", "ChatGPT / OpenAI")?.monoAsset)
        assertEquals("copilot", BrandMarks.forProvider("github-copilot", "GitHub Copilot")?.monoAsset)
        assertEquals("openrouter", BrandMarks.forProvider("openrouter", "OpenRouter")?.monoAsset)
        assertEquals("siliconcloud", BrandMarks.forProvider("siliconflow", "SiliconFlow")?.monoAsset)
        assertEquals("alibaba", BrandMarks.forProvider("dashscope", "Aliyun DashScope")?.monoAsset)
        assertEquals("volcengine", BrandMarks.forProvider("ark", "Volcengine Ark")?.monoAsset)
        assertEquals("zai", BrandMarks.forProvider("z.ai", "Z.ai")?.monoAsset)
        assertEquals("paseo", BrandMarks.forProvider("paseo", "Paseo")?.monoAsset)
        assertNull(BrandMarks.forProvider("custom-internal-gateway", "Custom"))
    }

    @Test
    fun forLinuxDistro_mapsAllBundledDistributions() {
        assertEquals("linux-ubuntu", BrandMarks.forLinuxDistro("UBUNTU")?.monoAsset)
        assertEquals("linux-debian", BrandMarks.forLinuxDistro("DEBIAN")?.monoAsset)
        assertEquals("linux-alpinelinux", BrandMarks.forLinuxDistro("ALPINE")?.monoAsset)
        assertEquals("linux-alpinelinux", BrandMarks.forLinuxDistro("Alpine Linux")?.monoAsset)
        assertEquals("linux-fedora", BrandMarks.forLinuxDistro("FEDORA")?.monoAsset)
        assertEquals("linux-rockylinux", BrandMarks.forLinuxDistro("ROCKY")?.monoAsset)
        assertEquals("linux-rockylinux", BrandMarks.forLinuxDistro("Rocky Linux")?.monoAsset)
        assertNull(BrandMarks.forLinuxDistro("unknown"))
    }

    @Test
    fun allReferencedAssets_existInResourcesAssetsDirectory() {
        // Resolve repo root from module test working directory
        val candidates = listOf(
            File("../core-ui-resources/src/main/assets/marks"),
            File("core-ui-resources/src/main/assets/marks")
        )
        val marksDir = candidates.firstOrNull { it.isDirectory }
        assertNotNull("Expected core-ui-resources/src/main/assets/marks directory", marksDir)
        val missing = BrandMarks.allReferencedAssets().filterNot { slug ->
            File(marksDir!!, "$slug.svg").isFile
        }
        assertTrue("Missing SVG assets: $missing", missing.isEmpty())
    }
}
