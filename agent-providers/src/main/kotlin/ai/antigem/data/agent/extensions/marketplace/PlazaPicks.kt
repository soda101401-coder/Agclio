package ai.antigem.data.agent.extensions.marketplace

import ai.antigem.domain.model.AgentKind

/** A GitHub folder pinned at an immutable revision. The existing installer owns all downloads. */
data class PinnedPlazaSkill(val repo: String, val revision: String, val id: String) {
    val path: String get() = "skills/$id"
    val source: String get() = "https://github.com/$repo/tree/$revision/$path"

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
        if (!key.contains('@') && market == CLAUDE_MARKET && "$key@$market" in pluginKeys) "$key@$market"
        else key
}
