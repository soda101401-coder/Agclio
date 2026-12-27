package ai.antigem.data.agent.extensions.marketplace

import ai.antigem.domain.model.AgentKind

/** A GitHub folder pinned at an immutable revision. The existing installer owns all downloads. */
data class PinnedPlazaSkill(
    val repo: String,
    val revision: String,
    val id: String,
    val path: String = "skills/$id"
) {
    val source: String get() = "https://github.com/$repo/tree/$revision" +
        if (path.isEmpty()) "" else "/$path"

    fun matches(repo: String, ref: String, path: String, id: String): Boolean =
        this.repo == repo && revision == ref && this.path == path && this.id == id
}

object PlazaPicks {
    val frontendDesign = PinnedPlazaSkill(
        "anthropics/skills", "dbd4588f9e1033efb41dad4bef2f7947c8993d44", "frontend-design"
    )
    val verifyWork = PinnedPlazaSkill(
        "obra/superpowers", "522986dabe61efd8bee711a6ffe30df679cf6195", "verification-before-completion"
    )

    val chineseEditing = PinnedPlazaSkill(
        "op7418/Humanizer-zh", "f4518a8eab97b8bfebc66a89d34320a89bef6930", "humanizer-zh", path = ""
    )
    val htmlSlides = PinnedPlazaSkill(
        "op7418/guizang-ppt-skill", "93d21bf4a73a851907a6eb00acbf30618236667a", "guizang-ppt-skill", path = ""
    )
    val marpSlides = PinnedPlazaSkill(
        "softaworks/agent-toolkit", "3027f20f3181758385a1bb8c022d4041dfb4de84", "marp-slide"
    )
    val posterGenerator = PinnedPlazaSkill(
        "howardz27/poster-generator-skill", "a4758bd3d63838c471e9d5a4d374aca2e61679a6", "poster-generator", path = ""
    )
    val uiUxProMax = PinnedPlazaSkill(
        "nextlevelbuilder/ui-ux-pro-max-skill", "6232af2d96dd32274d7fbbac67c3ae3f3fffc71d",
        "ui-ux-pro-max", path = ".claude/skills/ui-ux-pro-max"
    )

    val aiHot = McpPlazaPreset(
        id = "aihot", slug = "aihot", name = "AIHOT",
        description = "Search Chinese AI news and briefings. Queries go to AIHOT.",
        category = "文档知识", region = McpPlazaRegion.CN,
        url = "https://aihot.news/api/mcp", authType = McpPlazaAuthType.NONE,
        docsUrl = "https://aihot.news/agent"
    )

    val docs = listOf(
        McpPlazaPreset(
            id = "astro-docs", slug = "astro-docs", name = "Astro Docs",
            description = "Search Astro documentation. Queries go to the remote service.",
            category = "文档知识", region = McpPlazaRegion.GLOBAL,
            url = "https://mcp.docs.astro.build/mcp", authType = McpPlazaAuthType.NONE,
            docsUrl = "https://docs.astro.build/en/guides/build-with-ai/"
        ),
        McpPlazaPreset(
            id = "nuxt-ui", slug = "nuxt-ui", name = "Nuxt UI",
            description = "Find Nuxt UI components and examples. Queries go to the remote service.",
            category = "文档知识", region = McpPlazaRegion.GLOBAL,
            url = "https://ui.nuxt.com/mcp", authType = McpPlazaAuthType.NONE,
            docsUrl = "https://ui.nuxt.com/docs/getting-started/ai/mcp"
        )
    )

    const val CLAUDE_SOURCE = "anthropics/claude-plugins-official"
    const val CLAUDE_MARKET = "claude-plugins-official"
    const val SETUP = "claude-code-setup@$CLAUDE_MARKET"
    const val SIMPLIFIER = "code-simplifier@$CLAUDE_MARKET"
    private val pluginKeys = listOf(SETUP, SIMPLIFIER)

    /** Only promote exact native inventory entries. A bare name or another marketplace is not a match. */
    fun isPick(item: UnifiedPluginItem): Boolean =
        item.targetAgent == AgentKind.CLAUDE && item.installSpec in pluginKeys &&
            item.name == item.installSpec.substringBefore('@')

    fun claudeKey(key: String, market: String?): String =
        if (key.isNotBlank() && !key.contains('@') && market == CLAUDE_MARKET) "$key@$market"
        else key
}
