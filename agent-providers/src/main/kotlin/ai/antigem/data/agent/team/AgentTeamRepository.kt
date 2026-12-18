package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import ai.antigem.data.local.AgentPersistentStorage
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

@Serializable
data class TeamRoleConfig(
    val id: String,
    val displayName: String,
    val summary: String = "",
    val agentKind: AgentKind = AgentKind.AGY,
    val modelId: String = "",
    val enabled: Boolean = false,
    val approvedContent: String? = null,
    val builtIn: Boolean = false,
    val updatedAtMs: Long = 0L,
    val acpProviderId: String? = null,
)

@Serializable
data class TeamSettingsConfig(
    val maxDepth: Int = DEFAULT_MAX_DEPTH,
) {
    companion object {
        const val MIN_MAX_DEPTH = 1
        const val MAX_MAX_DEPTH = 5
        const val DEFAULT_MAX_DEPTH = 3
    }
}

@Serializable
private data class TeamRoleRegistryPayload(
    val version: Int = 1,
    val roles: List<TeamRoleConfig> = emptyList(),
    val settings: TeamSettingsConfig = TeamSettingsConfig(),
)

data class TeamRoleRecord(
    val config: TeamRoleConfig,
    val markdownFile: File,
    val markdownContent: String,
) {
    val id: String get() = config.id
    val markdownFileName: String get() = markdownFile.name
    val markdownPath: String get() = markdownFile.absolutePath

    fun toMemberProfile(
        availableOverride: Boolean? = null,
        acpProviderId: String? = config.acpProviderId,
    ): TeamMemberProfile {
        val resolvedAvailable = (availableOverride ?: true) && config.enabled
        return TeamMemberProfile(
            id = config.id,
            displayName = config.displayName,
            agentKind = config.agentKind,
            modelId = config.modelId,
            roleDescription = config.summary.ifBlank { AgentTeamRepository.extractLeadSummary(markdownContent) },
            available = resolvedAvailable,
            roleInstructions = markdownContent,
            acpProviderId = acpProviderId?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
}

/**
 * Single-source-of-truth persistent repository for Agent Team roles and their
 * independent Markdown job-description files (`<baseDir>/roles/<roleId>.md`).
 *
 * Implements [TeamProfileDirectory] so every creation, metadata edit, toggle,
 * deletion, or `.md` update syncs immediately with [TeamOrchestrator].
 */
class AgentTeamRepository(
    val baseDir: File,
    private val clockMs: () -> Long = System::currentTimeMillis,
    loadImmediately: Boolean = true,
) : TeamProfileDirectory {

    private val lock = Any()
    private val registryFile = File(baseDir, REGISTRY_FILE_NAME)
    val rolesDir = File(baseDir, ROLES_DIR_NAME)

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _roles = MutableStateFlow<List<TeamRoleRecord>>(emptyList())
    val roles: StateFlow<List<TeamRoleRecord>> = _roles.asStateFlow()

    private val _teamSettings = MutableStateFlow(TeamSettingsConfig())
    val teamSettings: StateFlow<TeamSettingsConfig> = _teamSettings.asStateFlow()

    private val _lastSyncedAtMs = MutableStateFlow(0L)
    val lastSyncedAtMs: StateFlow<Long> = _lastSyncedAtMs.asStateFlow()

    val rolesDirectoryPath: String
        get() = rolesDir.absolutePath

    init {
        if (loadImmediately) syncFromDisk()
    }

    /**
     * Reloads `roles.json` and every `<roleId>.md` from disk, discovers any
     * externally added `.md` files in [rolesDir], and updates [roles] and [teamSettings].
     */
    fun syncFromDisk(): List<TeamRoleRecord> = synchronized(lock) {
        ensureDirectoriesLocked()
        val now = clockMs()
        val loaded = if (!registryFile.exists()) {
            LoadedRegistry(seedBuiltInRolesLocked(now), TeamSettingsConfig())
        } else {
            loadRegistryLocked()
        }
        val configs = loaded.roles.toMutableList()
        val settings = loaded.settings

        // Discover externally added `.md` files in rolesDir that are not yet tracked in roles.json.
        val knownIds = configs.mapTo(LinkedHashSet()) { it.id }
        var registryDirty = false
        val externalFiles = rolesDir.listFiles { file ->
            file.isFile && file.extension == "md" && file.absoluteFile == file.canonicalFile && file.length() <= 128 * 1024
        }?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()

        for (file in externalFiles) {
            val rawStem = file.nameWithoutExtension
            val normalizedId = sanitizeRoleId(rawStem)
            if (normalizedId.isEmpty() || normalizedId in knownIds) continue
            // Only adopt files whose stem matches the canonical safe slug so we never alias invalid filenames.
            if (rawStem != normalizedId) continue
            val content = readRole(file)
            val inferredName = extractMarkdownTitle(content).ifBlank { humanizeRoleId(normalizedId) }
            val inferredSummary = extractLeadSummary(content)
            configs.add(
                TeamRoleConfig(
                    id = normalizedId,
                    displayName = inferredName,
                    summary = inferredSummary,
                    agentKind = AgentKind.AGY,
                    modelId = "",
                    enabled = false,
                    builtIn = false,
                    updatedAtMs = file.lastModified().takeIf { it > 0L } ?: now,
                ),
            )
            knownIds.add(normalizedId)
            registryDirty = true
        }

        val records = configs.mapIndexed { index, config ->
            val mdFile = markdownFileFor(config.id)
            if (!mdFile.exists()) {
                val fallback = defaultBuiltInTemplateOrEmpty(config)
                writeTextAtomically(mdFile, fallback)
            }
            val content = readRole(mdFile)
            // Disk edits cannot silently change the instructions that a user approved.
            val checked = if (config.enabled && (content.isBlank() || config.approvedContent != digest(content))) {
                registryDirty = true
                config.copy(enabled = false, approvedContent = null).also { configs[index] = it }
            } else config
            TeamRoleRecord(
                config = checked,
                markdownFile = mdFile,
                markdownContent = content,
            )
        }

        if (registryDirty) {
            saveRegistryLocked(configs, settings)
        }

        _teamSettings.value = settings
        _roles.value = records
        _lastSyncedAtMs.value = now
        records
    }

    suspend fun updateTeamSettings(maxDepth: Int): Result<TeamSettingsConfig> = runCatching {
        synchronized(lock) {
            ensureDirectoriesLocked()
            val clamped = TeamSettingsConfig(
                maxDepth = maxDepth.coerceIn(TeamSettingsConfig.MIN_MAX_DEPTH, TeamSettingsConfig.MAX_MAX_DEPTH),
            )
            val current = loadOrSeedRegistryLocked().roles
            saveRegistryLocked(current, clamped)
            _teamSettings.value = clamped
            clamped
        }
    }

    fun getRole(id: String): TeamRoleRecord? =
        _roles.value.firstOrNull { it.id == id }

    fun createRole(
        idInput: String,
        displayName: String,
        summary: String = "",
        agentKind: AgentKind = AgentKind.AGY,
        modelId: String = "",
        markdownContent: String = "",
        enabled: Boolean = false,
        acpProviderId: String? = null,
    ): TeamRoleRecord = synchronized(lock) {
        ensureDirectoriesLocked()
        val trimmedName = displayName.trim()
        require(trimmedName.isNotEmpty()) { "Role display name must not be blank" }

        val slugSource = idInput.trim().ifEmpty { trimmedName }
        val roleId = sanitizeRoleId(slugSource)
        require(roleId.isNotEmpty()) { "Role ID must contain letters or digits" }

        val loaded = loadOrSeedRegistryLocked()
        val current = loaded.roles.toMutableList()
        require(current.none { it.id == roleId }) { "Role ID already exists: $roleId" }

        val now = clockMs()
        val resolvedMarkdown = markdownContent.ifBlank {
            buildRoleMarkdownTemplate(displayName = trimmedName, summary = summary.trim())
        }
        val config = TeamRoleConfig(
            id = roleId,
            displayName = trimmedName,
            summary = summary.trim(),
            agentKind = agentKind,
            modelId = modelId.trim(),
            enabled = enabled,
            approvedContent = if (enabled) digest(resolvedMarkdown) else null,
            builtIn = false,
            updatedAtMs = now,
            acpProviderId = acpProviderId?.trim()?.takeIf { it.isNotEmpty() },
        )
        val mdFile = markdownFileFor(roleId)
        writeTextAtomically(mdFile, resolvedMarkdown)
        current.add(config)
        saveRegistryLocked(current, loaded.settings)
        _teamSettings.value = loaded.settings
        publishFromConfigsLocked(current, now)
        _roles.value.first { it.id == roleId }
    }

    fun updateRole(
        id: String,
        displayName: String,
        summary: String,
        agentKind: AgentKind,
        modelId: String,
        enabled: Boolean,
        markdownContent: String,
        acpProviderId: String? = null,
    ): TeamRoleRecord = synchronized(lock) {
        ensureDirectoriesLocked()
        val trimmedName = displayName.trim()
        require(trimmedName.isNotEmpty()) { "Role display name must not be blank" }

        val loaded = loadOrSeedRegistryLocked()
        val current = loaded.roles.toMutableList()
        val index = current.indexOfFirst { it.id == id }
        require(index >= 0) { "Role not found: $id" }

        val now = clockMs()
        val existing = current[index]
        val updated = existing.copy(
            displayName = trimmedName,
            summary = summary.trim(),
            agentKind = agentKind,
            modelId = modelId.trim(),
            enabled = enabled,
            approvedContent = if (enabled) digest(markdownContent) else null,
            updatedAtMs = now,
            acpProviderId = acpProviderId?.trim()?.takeIf { it.isNotEmpty() },
        )
        val mdFile = markdownFileFor(id)
        writeTextAtomically(mdFile, markdownContent)
        current[index] = updated
        saveRegistryLocked(current, loaded.settings)
        _teamSettings.value = loaded.settings
        publishFromConfigsLocked(current, now)
        _roles.value.first { it.id == id }
    }

    fun setRoleEnabled(id: String, enabled: Boolean): TeamRoleRecord? = synchronized(lock) {
        ensureDirectoriesLocked()
        val loaded = loadOrSeedRegistryLocked()
        val current = loaded.roles.toMutableList()
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized null
        val existing = current[index]
        if (existing.enabled == enabled) {
            return@synchronized _roles.value.firstOrNull { it.id == id }
        }
        val now = clockMs()
        val approved = if (enabled) {
            val viewed = getRole(id)?.markdownContent ?: return@synchronized null
            require(viewed.isNotBlank() && viewed == readRole(markdownFileFor(id)))
            digest(viewed)
        } else null
        current[index] = existing.copy(enabled = enabled, approvedContent = approved, updatedAtMs = now)
        saveRegistryLocked(current, loaded.settings)
        _teamSettings.value = loaded.settings
        publishFromConfigsLocked(current, now)
        _roles.value.firstOrNull { it.id == id }
    }

    fun saveRoleMarkdown(id: String, markdownContent: String): TeamRoleRecord? = synchronized(lock) {
        ensureDirectoriesLocked()
        val loaded = loadOrSeedRegistryLocked()
        val current = loaded.roles.toMutableList()
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) return@synchronized null
        val now = clockMs()
        writeTextAtomically(markdownFileFor(id), markdownContent)
        current[index] = current[index].copy(enabled = false, approvedContent = null, updatedAtMs = now)
        saveRegistryLocked(current, loaded.settings)
        _teamSettings.value = loaded.settings
        publishFromConfigsLocked(current, now)
        _roles.value.firstOrNull { it.id == id }
    }

    fun deleteCustomRole(id: String): Boolean = synchronized(lock) {
        ensureDirectoriesLocked()
        val loaded = loadOrSeedRegistryLocked()
        val current = loaded.roles.toMutableList()
        val existing = current.firstOrNull { it.id == id } ?: return@synchronized false
        if (existing.builtIn) return@synchronized false
        current.removeAll { it.id == id }
        markdownFileFor(id).delete()
        val now = clockMs()
        saveRegistryLocked(current, loaded.settings)
        _teamSettings.value = loaded.settings
        publishFromConfigsLocked(current, now)
        true
    }

    fun resetBuiltInRole(id: String): TeamRoleRecord? = synchronized(lock) {
        ensureDirectoriesLocked()
        val preset = BUILT_IN_PRESETS.firstOrNull { it.config.id == id } ?: return@synchronized null
        val loaded = loadOrSeedRegistryLocked()
        val current = loaded.roles.toMutableList()
        val now = clockMs()
        val restored = preset.config.copy(updatedAtMs = now)
        val index = current.indexOfFirst { it.id == id }
        if (index >= 0) {
            current[index] = restored
        } else {
            current.add(restored)
        }
        writeTextAtomically(markdownFileFor(id), preset.markdown)
        saveRegistryLocked(current, loaded.settings)
        _teamSettings.value = loaded.settings
        publishFromConfigsLocked(current, now)
        _roles.value.firstOrNull { it.id == id }
    }

    override suspend fun listProfiles(providerFilter: AgentKind?): List<TeamMemberProfile> {
        val synced = syncFromDisk()
        return synced
            .asSequence()
            .filter { it.config.enabled && (providerFilter == null || it.config.agentKind == providerFilter) }
            .map { it.toMemberProfile() }
            .toList()
    }

    fun markdownFileFor(roleId: String): File {
        val safeId = sanitizeRoleId(roleId)
        require(safeId.isNotEmpty() && safeId == roleId) { "Invalid role ID: $roleId" }
        return File(rolesDir, "$safeId.md").also { require(it.absoluteFile == it.canonicalFile) }
    }

    private data class LoadedRegistry(
        val roles: List<TeamRoleConfig>,
        val settings: TeamSettingsConfig,
    )

    private fun ensureDirectoriesLocked() {
        require(baseDir.absoluteFile == baseDir.canonicalFile && rolesDir.absoluteFile == rolesDir.canonicalFile)
        if (!baseDir.exists()) baseDir.mkdirs()
        if (!rolesDir.exists()) rolesDir.mkdirs()
    }

    private fun loadOrSeedRegistryLocked(): LoadedRegistry =
        if (!registryFile.exists()) {
            LoadedRegistry(seedBuiltInRolesLocked(clockMs()), TeamSettingsConfig())
        } else {
            loadRegistryLocked()
        }

    private fun seedBuiltInRolesLocked(now: Long): MutableList<TeamRoleConfig> {
        val seeded = BUILT_IN_PRESETS.map { preset ->
            val mdFile = markdownFileFor(preset.config.id)
            if (!mdFile.exists()) {
                writeTextAtomically(mdFile, preset.markdown)
            }
            preset.config.copy(updatedAtMs = now)
        }.toMutableList()
        saveRegistryLocked(seeded, TeamSettingsConfig())
        return seeded
    }

    private fun loadRegistryLocked(): LoadedRegistry {
        require(registryFile.absoluteFile == registryFile.canonicalFile)
        val payload = json.decodeFromString<TeamRoleRegistryPayload>(registryFile.readText(Charsets.UTF_8))
        require(payload.version == 1)
        val roles = payload.roles.filter { sanitizeRoleId(it.id) == it.id && it.id.isNotEmpty() }.distinctBy { it.id }
        val settings = TeamSettingsConfig(
            maxDepth = payload.settings.maxDepth.coerceIn(
                TeamSettingsConfig.MIN_MAX_DEPTH,
                TeamSettingsConfig.MAX_MAX_DEPTH,
            ),
        )
        return LoadedRegistry(roles = roles, settings = settings)
    }

    private fun digest(content: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(content.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun readRole(file: File): String {
        require(file.absoluteFile == file.canonicalFile && file.length() <= 128 * 1024)
        return file.readText(Charsets.UTF_8)
    }

    private fun saveRegistryLocked(
        configs: List<TeamRoleConfig>,
        settings: TeamSettingsConfig = _teamSettings.value,
    ) {
        val clamped = TeamSettingsConfig(
            maxDepth = settings.maxDepth.coerceIn(
                TeamSettingsConfig.MIN_MAX_DEPTH,
                TeamSettingsConfig.MAX_MAX_DEPTH,
            ),
        )
        val encoded = json.encodeToString(
            TeamRoleRegistryPayload(version = 1, roles = configs, settings = clamped),
        )
        writeTextAtomically(registryFile, encoded)
    }

    private fun publishFromConfigsLocked(configs: List<TeamRoleConfig>, now: Long) {
        val records = configs.map { config ->
            val mdFile = markdownFileFor(config.id)
            val content = readRole(mdFile)
            TeamRoleRecord(config = config, markdownFile = mdFile, markdownContent = content)
        }
        _roles.value = records
        _lastSyncedAtMs.value = now
    }

    private fun defaultBuiltInTemplateOrEmpty(config: TeamRoleConfig): String =
        BUILT_IN_PRESETS.firstOrNull { it.config.id == config.id }?.markdown
            ?: buildRoleMarkdownTemplate(config.displayName, config.summary)

    private fun writeTextAtomically(target: File, content: String) {
        target.parentFile?.let { if (!it.exists()) it.mkdirs() }
        require(target.absoluteFile == target.canonicalFile)
        if (target.extension == "md") require(content.toByteArray(Charsets.UTF_8).size <= 128 * 1024)
        val tmp = File.createTempFile(".role-", ".tmp", target.parentFile)
        try {
            tmp.writeText(content, Charsets.UTF_8)
            check(tmp.renameTo(target)) { "Could not replace role file" }
        } finally {
            tmp.delete()
        }
    }

    private data class BuiltInPreset(
        val config: TeamRoleConfig,
        val markdown: String,
    )

    companion object {
        private const val STORE_DIR_NAME = "agclio_team"
        private const val REGISTRY_FILE_NAME = "roles.json"
        private const val ROLES_DIR_NAME = "roles"
        private const val MAX_ROLE_ID_LENGTH = 48

        private val stores = mutableMapOf<String, AgentTeamRepository>()

        fun get(context: Context): AgentTeamRepository = forProfile(AgentPersistentStorage.activeProfile(context), context)

        internal fun forProfile(profile: String, context: Context): AgentTeamRepository = synchronized(stores) {
            val id = AgentPersistentStorage.normalizeProfile(profile)
            stores.getOrPut(id) {
                AgentTeamRepository(
                    baseDir = File(context.applicationContext.filesDir, "$STORE_DIR_NAME/$id"),
                    loadImmediately = false,
                )
            }
        }

        fun sanitizeRoleId(raw: String): String {
            val cleaned = buildString {
                var prevDash = false
                for (ch in raw.trim().lowercase(Locale.ROOT)) {
                    when {
                        ch in 'a'..'z' || ch in '0'..'9' -> {
                            append(ch)
                            prevDash = false
                        }
                        ch == '_' || ch == '-' || ch.isWhitespace() || ch == '.' -> {
                            if (isNotEmpty() && !prevDash) {
                                append('-')
                                prevDash = true
                            }
                        }
                    }
                }
            }.trim('-').take(MAX_ROLE_ID_LENGTH).trimEnd('-')
            return cleaned
        }

        fun buildRoleMarkdownTemplate(displayName: String, summary: String = ""): String {
            val title = displayName.trim().ifBlank { "Custom Role" }
            val intro = summary.trim().ifBlank { "Define this role's scope, boundaries, and deliverables." }
            return """
                |# $title
                |
                |> $intro
                |
                |## Core Responsibilities
                |- Clarify requirements and break down assigned tasks before editing files.
                |- Deliver clean, minimal, well-tested changes aligned with project conventions.
                |
                |## Output & Handoff Standards
                |- Report modified files, key decisions, and verification results concisely.
                |- Flag any blockers, assumptions, or unresolved risks explicitly.
                |
                |## Guardrails
                |- Stay strictly within the delegated task scope and avoid unrelated refactors.
                |- Never fabricate tool output, test results, or file paths.
            """.trimMargin() + "\n"
        }

        internal fun extractMarkdownTitle(markdown: String): String =
            markdown.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("# ") }
                ?.removePrefix("# ")
                ?.trim()
                .orEmpty()

        internal fun extractLeadSummary(markdown: String): String =
            markdown.lineSequence()
                .map { it.trim() }
                .firstOrNull { line ->
                    line.isNotEmpty() &&
                        !line.startsWith("#") &&
                        !line.startsWith("---") &&
                        !line.startsWith("```")
                }
                ?.removePrefix(">")
                ?.removePrefix("-")
                ?.removePrefix("*")
                ?.trim()
                ?.take(140)
                .orEmpty()

        private fun humanizeRoleId(id: String): String =
            id.split('-', '_')
                .filter { it.isNotBlank() }
                .joinToString(" ") { part ->
                    part.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
                }

        private val BUILT_IN_PRESETS = listOf(
            BuiltInPreset(
                config = TeamRoleConfig(
                    id = "architect",
                    displayName = "System Architect",
                    summary = "Designs module boundaries, data contracts, and technical trade-offs.",
                    agentKind = AgentKind.AGY,
                    modelId = "",
                    enabled = false,
                    builtIn = true,
                ),
                markdown = """
                    |# System Architect
                    |
                    |> Designs module boundaries, data contracts, and technical trade-offs before implementation.
                    |
                    |## Core Responsibilities
                    |- Audit existing architecture, module dependencies, and state ownership.
                    |- Produce concise implementation blueprints with explicit interfaces and file ownership.
                    |- Identify concurrency, persistence, and backwards-compatibility risks early.
                    |
                    |## Output & Handoff Standards
                    |- Provide concrete file paths, class signatures, and integration steps.
                    |- Separate must-have requirements from optional enhancements.
                    |
                    |## Guardrails
                    |- Prefer clean single-source-of-truth designs over duplicated state or ad-hoc patches.
                """.trimMargin() + "\n",
            ),
            BuiltInPreset(
                config = TeamRoleConfig(
                    id = "developer",
                    displayName = "Implementation Engineer",
                    summary = "Implements scoped features, fixes, and unit tests cleanly.",
                    agentKind = AgentKind.AGY,
                    modelId = "",
                    enabled = false,
                    builtIn = true,
                ),
                markdown = """
                    |# Implementation Engineer
                    |
                    |> Implements scoped features, bug fixes, and unit tests following repository conventions.
                    |
                    |## Core Responsibilities
                    |- Read surrounding code and design system primitives before writing new code.
                    |- Implement complete, production-ready changes with no placeholders or dead code.
                    |- Add focused unit tests covering core logic and edge cases.
                    |
                    |## Output & Handoff Standards
                    |- Summarize modified/created files and verification checks run.
                    |- Respect file ownership boundaries assigned by the lead agent.
                """.trimMargin() + "\n",
            ),
            BuiltInPreset(
                config = TeamRoleConfig(
                    id = "reviewer",
                    displayName = "Code Reviewer",
                    summary = "Reviews diffs for correctness, edge cases, regressions, and style.",
                    agentKind = AgentKind.AGY,
                    modelId = "",
                    enabled = false,
                    builtIn = true,
                ),
                markdown = """
                    |# Code Reviewer
                    |
                    |> Audits code changes for correctness, edge cases, security issues, and regressions.
                    |
                    |## Core Responsibilities
                    |- Inspect diffs line by line for logic bugs, race conditions, and missing null/error handling.
                    |- Verify API signatures, resource keys, and navigation/serialization contracts.
                    |- Prioritize high-severity defects over cosmetic nitpicks.
                    |
                    |## Output & Handoff Standards
                    |- Group findings by severity with exact file paths, line numbers, and concrete fixes.
                    |- State clearly whether the change is ready to merge or requires revisions.
                """.trimMargin() + "\n",
            ),
            BuiltInPreset(
                config = TeamRoleConfig(
                    id = "qa-tester",
                    displayName = "QA & Verification",
                    summary = "Designs test cases, verifies edge paths, and checks regressions.",
                    agentKind = AgentKind.AGY,
                    modelId = "",
                    enabled = false,
                    builtIn = true,
                ),
                markdown = """
                    |# QA & Verification
                    |
                    |> Validates behavior across happy paths, boundary conditions, and failure recovery.
                    |
                    |## Core Responsibilities
                    |- Write and run automated unit or integration tests for new functionality.
                    |- Verify persistence, reload/sync behavior, and invalid-input handling.
                    |- Report exact reproduction steps and expected vs. actual results for any failure.
                    |
                    |## Output & Handoff Standards
                    |- Provide a clear pass/fail checklist and highlight any untested areas.
                """.trimMargin() + "\n",
            ),
        )
    }
}
