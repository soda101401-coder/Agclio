package ai.antigem.data.agent.extensions.marketplace

import ai.antigem.domain.model.AgentKind

enum class McpPlazaRegion { CN, GLOBAL }

enum class McpPlazaAuthType { NONE, API_KEY_HEADER, API_KEY_QUERY, OAUTH }

data class McpPlazaPreset(
    val id: String,
    val slug: String,
    val name: String,
    val description: String,
    val category: String,
    val region: McpPlazaRegion,
    val transport: String = "streamable-http",
    val url: String,
    val authType: McpPlazaAuthType,
    val authParamName: String = "",
    val authValuePrefix: String = "",
    val sharedKeyGroup: String = "",
    val keyPlaceholder: String = "",
    val docsUrl: String = ""
)

data class McpHeaderSpec(
    val name: String,
    val description: String = "",
    val isRequired: Boolean = false,
    val isSecret: Boolean = true,
    val valueTemplate: String = ""
)

data class McpRegistryRemote(
    val type: String,
    val url: String,
    val requiredHeaders: List<McpHeaderSpec> = emptyList()
) {
    val supportsSharedDefinition: Boolean
        get() = type.equals("streamable-http", ignoreCase = true) || type.equals("http", ignoreCase = true)
}

data class McpRegistryEntry(
    val id: String,
    val name: String,
    val title: String,
    val description: String,
    val version: String = "",
    val source: String,
    val remotes: List<McpRegistryRemote> = emptyList(),
    val docsUrl: String = "",
    val isHostedPersonal: Boolean = false
) {
    val preferredRemote: McpRegistryRemote?
        get() = remotes.firstOrNull { it.supportsSharedDefinition } ?: remotes.firstOrNull()

    // Entries without a published endpoint can still accept a user-provided URL.
    fun canConfigureOrInstall(installed: Boolean): Boolean = installed || preferredRemote?.supportsSharedDefinition != false
}

data class McpRegistryPage(
    val entries: List<McpRegistryEntry>,
    val nextCursor: String? = null
)

enum class SkillsPlazaCategory { OFFICIAL, CN_DEV, COMMUNITY }

data class SkillsPlazaRepoPreset(
    val id: String,
    val repo: String,
    val title: String,
    val description: String,
    val category: SkillsPlazaCategory,
    val skillCountHint: Int = 0,
    val starsHint: Int = 0,
    val pinnedSkill: PinnedPlazaSkill? = null
)

data class SkillsDirectoryItem(
    val id: String,
    val sourceRepo: String,
    val skillId: String,
    val name: String,
    val installs: Long = 0L,
    val isOfficial: Boolean = false
)

data class PluginMarketplaceSourcePreset(
    val id: String,
    val repo: String,
    val name: String,
    val description: String,
    val targetAgents: Set<AgentKind>,
    val pluginCountHint: Int = 0
)

data class UnifiedPluginItem(
    val id: String,
    val name: String,
    val displayName: String,
    val description: String,
    val category: String,
    val logoUrl: String? = null,
    val targetAgent: AgentKind,
    val sourceLabel: String,
    val installSpec: String,
    val installed: Boolean = false,
    val enabled: Boolean? = null,
    val agyMarketplace: String? = null,
    val dshRegistry: String? = null,
    val canInstall: Boolean = true,
    val nativeVersion: String? = null
)

data class OpenCodeNpmPluginItem(
    val packageName: String,
    val version: String,
    val description: String,
    val npmUrl: String = ""
)

fun plazaSelectSkill(requested: String?, id: String, name: String, path: String): Boolean {
    val key = requested?.trim()?.takeIf { it.isNotEmpty() } ?: return false
    val folder = path.trimEnd('/').removeSuffix("/SKILL.md").substringAfterLast('/')
    return listOf(id, name, folder).any { it.equals(key, ignoreCase = true) }
}

fun validPlazaNpm(name: String): Boolean = name.length in 1..214 &&
    name.matches(Regex("^(@[a-z0-9~][a-z0-9._~-]*/)?[a-z0-9~][a-z0-9._~-]*$"))
