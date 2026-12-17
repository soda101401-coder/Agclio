package ai.antigem.data.agent.agy

import ai.antigem.data.remote.AgyHubClient
import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*

class AgyNativeConfigManagerTest {
    @Test
    fun hubMustConfirmBothSandboxSwitchAndPolicyBeforeRememberingDisable() {
        val isolated = AgyHubClient.GlobalUserSettings(
            enableTerminalSandbox = true,
            autoExecutionPolicy = "CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX"
        )
        assertTrue(isolated.confirmsTerminalSandbox(true))
        assertFalse(isolated.confirmsTerminalSandbox(false))
        assertFalse(isolated.copy(enableTerminalSandbox = false).confirmsTerminalSandbox(false))
        val review = AgyHubClient.GlobalUserSettings(enableTerminalSandbox = false)
        assertTrue(review.confirmsTerminalSandbox(false))
        assertFalse(review.confirmsTerminalSandbox(true))
        assertFalse(review.copy(enableTerminalSandbox = true).confirmsTerminalSandbox(false))
    }

    @Test
    fun disabledLocalSandboxUsesReviewInsteadOfSandboxOnlyExecution() {
        val sandbox = "CASCADE_COMMANDS_AUTO_EXECUTION_PROCEED_IN_SANDBOX"
        val review = "CASCADE_COMMANDS_AUTO_EXECUTION_OFF"
        assertEquals(review, commandPolicyWithoutLocalSandbox(sandbox, true))
        assertEquals(sandbox, commandPolicyWithoutLocalSandbox(sandbox, false))
        for (policy in listOf(review, "CASCADE_COMMANDS_AUTO_EXECUTION_AUTO",
            "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER", "CASCADE_COMMANDS_AUTO_EXECUTION_UNSPECIFIED")) {
            assertEquals(policy, commandPolicyWithoutLocalSandbox(policy, true))
        }
    }

    @Test
    fun mcpJsoncIsAcceptedWithoutGuessingConnectionState() {
        val config = """
            {
              // native config comment
              "mcpServers": {
                "local": {"command": "node", "args": ["server.js"], "disabled": true},
                "remote": {"serverUrl": "https://example.com/mcp", "oauth": {"clientId": "example"}},
              },
            }
        """.trimIndent()
        val entries = checkNotNull(nativeAgyConfigEntries(AgyNativeConfigKind.MCP, config))
        assertEquals("stdio · 已停用", entries.single { it.name == "local" }.detail)
        assertEquals("HTTP · 配置启用 · 连接状态未知", entries.single { it.name == "remote" }.detail)
        assertFalse(entries.toString().contains("clientId"))
    }

    @Test
    fun settingsProjectionUsesReportedValuesAndDefaultIsNotInvented() {
        val config = """{"toolPermission":"strict","useG1Credits":false,"permissions":{"deny":["write_file(.env)"]}}"""
        val entries = checkNotNull(nativeAgyConfigEntries(AgyNativeConfigKind.SETTINGS, config))
        assertEquals("strict", entries.single { it.name == "工具权限" }.detail)
        assertEquals("false", entries.single { it.name == "AI Credits" }.detail)
        assertEquals("CLI 默认值", entries.single { it.name == "执行模式" }.detail)
        assertEquals("1 条原生规则", entries.single { it.name == "权限 · deny" }.detail)
    }

    @Test
    fun customizationPathsFollowOfficialScopeAndDoNotAcceptTraversal() {
        val skill = AgyNativeConfigTarget(AgyNativeConfigKind.SKILL, "review")
        assertEquals("/root/.gemini/config/skills/review/SKILL.md", skill.path("/root", null))
        val project = AgyNativeConfigTarget(AgyNativeConfigKind.SKILL, "review", "/work/project")
        assertEquals("/work/project/.agents/skills/review/SKILL.md", project.path("/root", "/work/project"))
        val hook = AgyNativeConfigTarget(AgyNativeConfigKind.HOOKS, workspace = "/work/project")
        assertEquals("/work/project/.agents/hooks.json", hook.path("/root", "/work/project"))
        val root = AgyNativeConfigTarget(AgyNativeConfigKind.AGENTS_MD, workspace = "/work/project")
        assertEquals("/work/project/AGENTS.md", root.path("/root", "/work/project"))
        assertFalse(AgyNativeConfigTarget.validName("../outside"))
        assertFalse(AgyNativeConfigTarget.validName("a/b"))
        assertTrue(runCatching { AgyNativeConfigTarget(AgyNativeConfigKind.SETTINGS, workspace = "/work") }.isFailure)
    }

    @Test
    fun nativeProjectInstructionsUseFixedFilesAndRequireWorkspace() {
        val project = "/work/project"
        val paths = mapOf(
            AgyNativeConfigKind.CODEX_PROJECT_OVERRIDE to "AGENTS.override.md",
            AgyNativeConfigKind.CLAUDE_PROJECT_MD to "CLAUDE.md",
            AgyNativeConfigKind.CLAUDE_PROJECT_DIR_MD to ".claude/CLAUDE.md"
        )
        paths.forEach { (kind, path) ->
            assertEquals("$project/$path", AgyNativeConfigTarget(kind, workspace = project).path("/root", project))
            assertTrue(kind.markdown)
            assertTrue(runCatching { AgyNativeConfigTarget(kind) }.isFailure)
        }
    }

    @Test
    fun hookSummaryReportsConfiguredEventsNotExecution() {
        val entries = checkNotNull(nativeAgyConfigEntries(AgyNativeConfigKind.HOOKS,
            """{"lint":{"enabled":false,"PostToolUse":[{"matcher":"run_command","hooks":[{"command":"./lint.sh"}]}]}}"""))
        assertEquals("配置停用 · PostToolUse", entries.single().detail)
        assertFalse(entries.toString().contains("./lint.sh"))
    }

    @Test
    fun patchKeepsOtherMembersAndComments() {
        val source = """{"mcpServers":{"a":{"command":"x",/* keep */"unknown":{"v":"a,b"},"disabled":false,},"b":{"command":"y"},},// root
"extension":1,}"""
        val changed = AgyConfigPatch.change(AgyNativeConfigKind.MCP, source,
            listOf("mcpServers", "a", "disabled"), JsonPrimitive(true))
        assertEquals(source.replace("\"disabled\":false", "\"disabled\":true"), changed)
        val nested = AgyConfigPatch.change(AgyNativeConfigKind.MCP, changed,
            listOf("mcpServers", "a", "tools", "example", "eager"), JsonPrimitive(false))
        val a = validateNativeAgyConfig(AgyNativeConfigKind.MCP, nested)["mcpServers"]!!.jsonObject["a"]!!.jsonObject
        assertEquals(JsonPrimitive(false), a["tools"]!!.jsonObject["example"]!!.jsonObject["eager"])
        assertTrue(nested.contains("/* keep */"))
        assertTrue(nested.contains("// root"))
    }

    @Test
    fun patchRefusesAmbiguityAndDeletingEmbeddedComments() {
        val duplicate = """{"mcpServers":{"a":{"command":"x","command":"y"}}}"""
        assertTrue(runCatching { AgyConfigPatch.change(AgyNativeConfigKind.MCP, duplicate,
            listOf("mcpServers", "a", "disabled"), JsonPrimitive(true)) }.isFailure)
        val commented = """{"mcpServers":{"a":{"command":"x",/* user note */"disabled":false}}}"""
        assertTrue(runCatching { AgyConfigPatch.change(AgyNativeConfigKind.MCP, commented,
            listOf("mcpServers", "a"), null) }.isFailure)
    }

    @Test
    fun structuredRulesPreserveUnknownAndRejectMalformedValues() {
        val rules = nativeAgyPermissionFields("""{"permissions":{"deny":["future_action(x)","command(git status)"]}}""")
            .first { it.path == listOf("permissions", "deny") }
        assertTrue(rules.structuredEditable)
        assertEquals(rules.value, rules.parse(rules.editText()))
        assertTrue(runCatching { rules.parse("new_unknown(x)") }.isFailure)
        val malformed = rules.copy(value = JsonArray(listOf(JsonObject(emptyMap()))))
        assertFalse(malformed.structuredEditable)
        assertTrue(runCatching { malformed.parse("") }.isFailure)
        assertFalse(AgyNativeField(listOf("mode"), "Mode", AgyFieldType.CHOICE,
            JsonPrimitive("future"), choices = listOf("auto")).structuredEditable)
    }

    @Test
    fun scalarCapabilityEditorPreservesNativeValuesAndUnknownFields() {
        val fields = nativeAgyPermissionFields("""{"agentMode":"","enableTerminalSandbox":false,"artifactReviewPolicy":"future-policy"}""")
        val mode = fields.single { it.path.last() == "agentMode" }
        val modeControl = checkNotNull(mode.choiceControl(mode.editText()))
        assertEquals("", modeControl.selectedId)
        assertEquals(JsonPrimitive(""), mode.parse(""))
        val sandbox = fields.single { it.path.last() == "enableTerminalSandbox" }
        assertEquals(ai.antigem.data.agent.AgentControlType.TOGGLE, sandbox.choiceControl("false")?.type)
        assertEquals(JsonPrimitive(true), sandbox.parse("true"))
        assertEquals(JsonPrimitive(false), sandbox.value)
        assertNull(fields.single { it.path.last() == "artifactReviewPolicy" }.choiceControl("future-policy"))
        assertNull(fields.first { it.type == AgyFieldType.RULES }.choiceControl(""))
    }

    @Test
    fun invalidFilesAreNotInterpretedAsEmptyConfiguration() {
        assertNull(nativeAgyConfigEntries(AgyNativeConfigKind.MCP, """{"mcpServers":[]}"""))
        assertNull(nativeAgyConfigEntries(AgyNativeConfigKind.MCP, """{"mcpServers":{"x":"invalid"}}"""))
        assertNull(nativeAgyConfigEntries(AgyNativeConfigKind.SETTINGS, "[1]"))
        assertNotNull(nativeAgyConfigEntries(AgyNativeConfigKind.MCP, "{}"))
    }

    @Test fun claudeProjectMemoryUsesOnlyFixedWorkspaceRulePath() {
        val target = AgyNativeConfigTarget(AgyNativeConfigKind.CLAUDE_PROJECT_MEMORY, workspace = "/work/project")
        org.junit.Assert.assertEquals("/work/project/.claude/rules/agclio-project-memory.md", target.path("/root", "/work/project"))
        org.junit.Assert.assertTrue(runCatching {
            AgyNativeConfigTarget(AgyNativeConfigKind.CLAUDE_PROJECT_MEMORY)
        }.isFailure)
        org.junit.Assert.assertTrue(runCatching {
            AgyNativeConfigTarget(AgyNativeConfigKind.CLAUDE_PROJECT_MEMORY, "../bad", "/work/project")
        }.isFailure)
    }

    @Test
    fun nativeAgentDefinitionsUseDocumentedFileAndDirectoryForms() {
        val flat = AgyNativeConfigTarget(AgyNativeConfigKind.AGENT_MD, "review")
        assertEquals("/root/.gemini/config/agents/review.md", flat.path("/root", null))
        val nested = AgyNativeConfigTarget(AgyNativeConfigKind.AGENT_DIR_MD, "review", "/work")
        assertEquals("/work/.agents/agents/review/agent.md", nested.path("/root", "/work"))
        assertTrue(runCatching { AgyNativeConfigTarget(AgyNativeConfigKind.AGENT_MD, "../outside") }.isFailure)
    }

    @Test
    fun openCodeUserConfigSupportsNativeJsoncWithoutRewritingOtherFields() {
        val kind = AgyNativeConfigKind.OPENCODE_USER_JSONC
        assertEquals("/root/.config/opencode/opencode.jsonc",
            AgyNativeConfigTarget(kind).path("/root", null))
        val source = """{"instructions":["old.md"],/* keep */"agents":{"review":{"system":"old"}},}"""
        val fields = nativeOpenCodeInstructionFields(kind, source)
        assertEquals(setOf("instructions", "agents.review.system"), fields.map { it.title }.toSet())
        val field = fields.single { it.title == "agents.review.system" }
        val changed = editNativeOpenCodeInstruction(kind, source, field, "new")
        assertTrue(runCatching { editNativeOpenCodeInstruction(kind, source,
            fields.single { it.array }, "[1]") }.isFailure)
        assertEquals(source.replace("\"system\":\"old\"", "\"system\":\"new\""), changed)
        assertTrue(runCatching { AgyNativeConfigTarget(kind, workspace = "/work") }.isFailure)
    }

}
