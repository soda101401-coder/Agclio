package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AgentTeamRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class CapturingDriver : TeamSessionDriver {
        private var counter = 0
        val spawnRequests = mutableListOf<TeamChildSpawnRequest>()

        override suspend fun spawnChild(request: TeamChildSpawnRequest): TeamSpawnedSession {
            spawnRequests.add(request)
            counter += 1
            return TeamSpawnedSession(
                sessionId = "child-$counter",
                worktreePath = request.worktreePath,
                initialStatus = TeamSessionStatus.RUNNING,
            )
        }

        override suspend fun deliverMessage(
            sessionId: String,
            message: String,
            mode: TeamDeliveryMode,
        ): Boolean = true

        override suspend fun cancelSession(sessionId: String, reason: String?): Boolean = true
    }

    @Test
    fun seedsBuiltInRolesWithIndependentMarkdownFiles() {
        val baseDir = tempFolder.newFolder("team-seed")
        val repo = AgentTeamRepository(baseDir)

        val roles = repo.roles.value
        assertEquals(4, roles.size)
        assertTrue(roles.all { it.config.builtIn && !it.config.enabled })
        assertTrue(roles.all { it.markdownFile.exists() && it.markdownFile.extension == "md" })
        assertTrue(roles.all { it.markdownContent.contains("## Core Responsibilities") })
        assertTrue(File(baseDir, "roles.json").exists())
        assertEquals(3, repo.teamSettings.value.maxDepth)
    }

    @Test
    fun createsUpdatesTogglesAndDeletesCustomRoleWithIndependentMd() {
        var now = 10_000L
        val baseDir = tempFolder.newFolder("team-crud")
        val repo = AgentTeamRepository(baseDir, clockMs = { now += 100; now })

        val created = repo.createRole(
            idInput = "Security Auditor!",
            displayName = "Security Auditor",
            summary = "Audits auth and filesystem boundaries",
            agentKind = AgentKind.CODEX,
            modelId = "gpt-5.3-codex",
            markdownContent = "# Security Auditor\n\nCheck every permission boundary.\n",
            acpProviderId = "custom-acp-1",
        )

        assertEquals("security-auditor", created.id)
        assertEquals("security-auditor.md", created.markdownFileName)
        assertEquals("custom-acp-1", created.config.acpProviderId)
        assertEquals("custom-acp-1", created.toMemberProfile().acpProviderId)
        assertTrue(created.markdownFile.exists())
        assertEquals("# Security Auditor\n\nCheck every permission boundary.\n", created.markdownFile.readText())
        assertTrue(repo.roles.value.any { it.id == "security-auditor" })

        val updated = repo.updateRole(
            id = "security-auditor",
            displayName = "Lead Security Auditor",
            summary = "Updated summary",
            agentKind = AgentKind.CLAUDE,
            modelId = "claude-sonnet-4-6",
            enabled = true,
            markdownContent = "# Lead Security Auditor\n\nVerify threat models and sandboxing.\n",
            acpProviderId = "custom-acp-2",
        )
        assertEquals("Lead Security Auditor", updated.config.displayName)
        assertEquals(AgentKind.CLAUDE, updated.config.agentKind)
        assertEquals("custom-acp-2", updated.config.acpProviderId)
        assertTrue(updated.markdownFile.readText().contains("Verify threat models"))

        val disabled = repo.setRoleEnabled("security-auditor", false)
        assertNotNull(disabled)
        assertFalse(disabled!!.config.enabled)

        // Built-in roles cannot be deleted directly, but custom roles can.
        assertFalse(repo.deleteCustomRole("architect"))
        assertTrue(repo.deleteCustomRole("security-auditor"))
        assertFalse(created.markdownFile.exists())
        assertTrue(repo.roles.value.none { it.id == "security-auditor" })
    }

    @Test
    fun updatesAndPersistsTeamSettingsWithClamping() = runBlocking {
        val baseDir = tempFolder.newFolder("team-settings")
        val repo = AgentTeamRepository(baseDir)

        assertEquals(3, repo.teamSettings.value.maxDepth)

        val high = repo.updateTeamSettings(99).getOrThrow()
        assertEquals(5, high.maxDepth)
        assertEquals(5, repo.teamSettings.value.maxDepth)

        val low = repo.updateTeamSettings(0).getOrThrow()
        assertEquals(1, low.maxDepth)
        assertEquals(1, repo.teamSettings.value.maxDepth)

        val four = repo.updateTeamSettings(4).getOrThrow()
        assertEquals(4, four.maxDepth)

        // Mutating a role must preserve persisted team settings.
        repo.createRole(idInput = "planner", displayName = "Planner")
        val reloaded = AgentTeamRepository(baseDir)
        assertEquals(4, reloaded.teamSettings.value.maxDepth)
        assertNull(reloaded.getRole("planner")?.config?.acpProviderId)
    }

    @Test
    fun syncFromDiskPicksUpExternalMdEditsAndNewExternalMdFiles() {
        val baseDir = tempFolder.newFolder("team-sync")
        val repo = AgentTeamRepository(baseDir)

        // Edit an existing role's .md file externally
        repo.setRoleEnabled("developer", true)
        val developerMd = repo.markdownFileFor("developer")
        developerMd.writeText("# Implementation Engineer\n\nExternal terminal edit: always run unit tests.\n")

        // Drop a brand-new .md file externally
        val externalMd = File(repo.rolesDir, "perf-profiler.md")
        externalMd.writeText("# Performance Profiler\n\n> Profiles startup latency and memory allocations.\n")

        val synced = repo.syncFromDisk()
        val dev = synced.first { it.id == "developer" }
        assertTrue(dev.markdownContent.contains("External terminal edit"))
        assertFalse(dev.config.enabled)

        val profiler = synced.firstOrNull { it.id == "perf-profiler" }
        assertNotNull(profiler)
        assertEquals("Performance Profiler", profiler!!.config.displayName)
        assertEquals("Profiles startup latency and memory allocations.", profiler.config.summary)
        assertFalse(profiler.config.builtIn)
        assertFalse(profiler.config.enabled)
    }

    @Test
    fun resetBuiltInRoleRestoresDefaultTemplate() {
        val baseDir = tempFolder.newFolder("team-reset")
        val repo = AgentTeamRepository(baseDir)

        repo.saveRoleMarkdown("reviewer", "# Custom Reviewer\n\nShort custom override.\n")
        assertTrue(repo.getRole("reviewer")!!.markdownContent.contains("Short custom override"))

        val restored = repo.resetBuiltInRole("reviewer")
        assertNotNull(restored)
        assertTrue(restored!!.markdownContent.contains("## Core Responsibilities"))
        assertTrue(restored.markdownFile.readText().contains("## Core Responsibilities"))
    }

    @Test
    fun integratesLiveWithTeamOrchestratorListProfilesAndCreateChildAgent() = runBlocking {
        val baseDir = tempFolder.newFolder("team-orchestrator")
        val repo = AgentTeamRepository(baseDir)
        val driver = CapturingDriver()
        val orchestrator = TeamOrchestrator(directory = repo, driver = driver)

        orchestrator.registerRootSession("root-1", AgentKind.CODEX, "gpt-5.3-codex", "Lead")

        // Create a custom role in the repository — orchestrator sees it immediately without restart
        repo.createRole(
            idInput = "docs-writer",
            enabled = true,
            displayName = "Docs Writer",
            summary = "Writes concise technical docs",
            agentKind = AgentKind.AGY,
            modelId = "gemini-2.5-pro",
            markdownContent = "# Docs Writer\n\nKeep documentation factual and concise.",
            acpProviderId = "acp-docs",
        )

        val listed = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_LIST_PROFILES,
            arguments = buildJsonObject {},
        )
        assertTrue(listed.ok)
        val profiles = listed.structured!!["profiles"]!!.jsonArray
        val docsJson = profiles.first { it.jsonObject["id"]!!.jsonPrimitive.content == "docs-writer" }.jsonObject
        assertEquals("Docs Writer", docsJson["display_name"]!!.jsonPrimitive.content)
        assertEquals("acp-docs", docsJson["acp_provider_id"]!!.jsonPrimitive.content)
        assertFalse(docsJson.containsKey("role_md_path"))
        assertTrue(docsJson["has_role_instructions"]!!.jsonPrimitive.boolean)

        val spawned = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_CREATE_CHILD_AGENT,
            arguments = buildJsonObject {
                put("profile_id", "docs-writer")
                put("prompt", "Document the AgentTeamRepository storage format.")
                put("read_only", true)
            },
        )
        assertTrue(spawned.ok)
        val request = driver.spawnRequests.single()
        assertEquals("acp-docs", request.profile.acpProviderId)
        assertTrue(request.prompt.contains("[Role Instructions (Docs Writer / docs-writer)]"))
        assertTrue(request.prompt.contains("Keep documentation factual and concise."))
        assertTrue(request.prompt.contains("[Delegated Task]\nDocument the AgentTeamRepository storage format."))
        assertTrue(request.prompt.contains("[READ-ONLY MODE]"))

        // Disabling the role immediately removes it from default list_profiles
        repo.setRoleEnabled("docs-writer", false)
        val listedAfterDisable = orchestrator.handleMcpToolCall(
            callerSessionId = "root-1",
            toolName = TeamOrchestrator.TOOL_LIST_PROFILES,
            arguments = buildJsonObject {},
        )
        val idsAfterDisable = listedAfterDisable.structured!!["profiles"]!!.jsonArray
            .map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertFalse("docs-writer" in idsAfterDisable)
    }
}
