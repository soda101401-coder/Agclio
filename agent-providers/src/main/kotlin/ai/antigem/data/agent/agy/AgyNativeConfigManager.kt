package ai.antigem.data.agent.agy

import android.content.Context
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import android.util.Base64

enum class AgyNativeConfigKind(val relativePath: String, val title: String, val markdown: Boolean = false) {
    MCP(".gemini/config/mcp_config.json", "MCP"),
    SETTINGS(".gemini/antigravity-cli/settings.json", "CLI 设置"),
    HOOKS(".gemini/config/hooks.json", "Hooks"),
    SKILLS_MANIFEST(".gemini/config/skills.json", "Skills 发现清单"),
    RULES_MANIFEST(".gemini/config/rules.json", "Rules 发现清单"),
    AGENTS_MD(".gemini/AGENTS.md", "AGENTS.md", true),
    DSH_HOME_AGENTS(".dsh/AGENTS.md", "DSH 全局指令", true),
    DSH_SHARED_AGENTS(".agents/AGENTS.md", "共享 Agent 全局指令", true),
    CODEX_USER_AGENTS(".codex/AGENTS.md", "Codex 全局指令", true),
    CODEX_USER_OVERRIDE(".codex/AGENTS.override.md", "Codex 全局覆盖指令", true),
    CLAUDE_USER_RULES(".claude/rules/agclio-global-context.md", "Claude 全局规则", true),
    CLAUDE_USER_MD(".claude/CLAUDE.md", "Claude 用户指令", true),
    OPENCODE_USER_JSON(".config/opencode/opencode.json", "OpenCode 用户配置 JSON"),
    OPENCODE_USER_JSONC(".config/opencode/opencode.jsonc", "OpenCode 用户配置 JSONC"),
    OPENCODE_USER_AGENTS(".config/opencode/AGENTS.md", "OpenCode 全局指令", true),
    GEMINI_MD(".gemini/GEMINI.md", "GEMINI.md", true),
    CODEX_PROJECT_OVERRIDE("AGENTS.override.md", "Codex 项目覆盖指令", true),
    CLAUDE_PROJECT_MD("CLAUDE.md", "Claude 项目指令", true),
    CLAUDE_PROJECT_DIR_MD(".claude/CLAUDE.md", "Claude 目录指令", true),
    CLAUDE_PROJECT_MEMORY(".claude/rules/agclio-project-memory.md", "Claude 项目知识索引", true),
    OPENCODE_PROJECT_MEMORY(".opencode/agclio-project-memory.md", "OpenCode 项目知识索引", true),
    OPENCODE_PROJECT_JSON("opencode.json", "OpenCode 项目配置"),
    OPENCODE_PROJECT_JSONC("opencode.jsonc", "OpenCode 项目配置 JSONC"),
    OPENCODE_DIR_JSON(".opencode/opencode.json", "OpenCode 目录配置"),
    OPENCODE_DIR_JSONC(".opencode/opencode.jsonc", "OpenCode 目录配置 JSONC"),
    CONFIG_AGENTS_MD(".gemini/config/AGENTS.md", "config/AGENTS.md", true),
    CONFIG_GEMINI_MD(".gemini/config/GEMINI.md", "config/GEMINI.md", true),
    SKILL(".gemini/config/skills", "共享 Skills", true),
    CLI_SKILL(".gemini/antigravity-cli/skills", "CLI Skills", true),
    LEGACY_SKILL(".gemini/skills", "旧版共享 Skills", true),
    SHARED_AGENTS_SKILL(".agents/skills", "跨工具 Skills", true),
    RULE(".gemini/config/rules", "Rules", true),
    CLI_RULE(".gemini/antigravity-cli/rules", "CLI Rules", true),
    AGENT_MD(".gemini/config/agents", "Agent 定义（Markdown）", true),
    AGENT_DIR_MD(".gemini/config/agents", "Agent 定义（目录）", true);

    val named: Boolean get() = this in setOf(
        SKILL, CLI_SKILL, LEGACY_SKILL, SHARED_AGENTS_SKILL,
        RULE, CLI_RULE, AGENT_MD, AGENT_DIR_MD
    )
    val agentDefinition: Boolean get() = this == AGENT_MD || this == AGENT_DIR_MD
    val skill: Boolean get() = this in setOf(SKILL, CLI_SKILL, LEGACY_SKILL, SHARED_AGENTS_SKILL)
}

/** Only documented paths and a single filename component can be edited. */
data class AgyNativeConfigTarget(
    val kind: AgyNativeConfigKind,
    val name: String? = null,
    val workspace: String? = null
) {
    init {
        require(if (kind.named) validName(name.orEmpty()) else name == null) { "无效的配置名称。" }
        require(kind !in projectOnlyKinds || !workspace.isNullOrBlank()) { "项目原生配置必须绑定工作区。" }
        require(workspace == null || kind in setOf(AgyNativeConfigKind.MCP, AgyNativeConfigKind.HOOKS,
            AgyNativeConfigKind.SKILLS_MANIFEST, AgyNativeConfigKind.RULES_MANIFEST,
            AgyNativeConfigKind.AGENTS_MD, AgyNativeConfigKind.GEMINI_MD, AgyNativeConfigKind.SKILL,
            AgyNativeConfigKind.RULE, AgyNativeConfigKind.AGENT_MD, AgyNativeConfigKind.AGENT_DIR_MD) + projectOnlyKinds) { "该配置仅支持全局作用域。" }
    }
    internal fun path(home: String, project: String?): String {
        val relative = if (project == null) kind.relativePath else when (kind) {
            AgyNativeConfigKind.AGENTS_MD -> "AGENTS.md"
            AgyNativeConfigKind.GEMINI_MD -> "GEMINI.md"
            in projectOnlyKinds -> kind.relativePath
            else -> ".agents/" + kind.relativePath.removePrefix(".gemini/config/")
        }
        val suffix = when {
            kind.skill -> "/$name/SKILL.md"
            kind == AgyNativeConfigKind.AGENT_DIR_MD -> "/$name/agent.md"
            kind.named -> "/$name.md"
            else -> ""
        }
        return (project ?: home).trimEnd('/') + "/" + relative + suffix
    }
    companion object {
        internal val projectOnlyKinds = setOf(AgyNativeConfigKind.CODEX_PROJECT_OVERRIDE,
            AgyNativeConfigKind.CLAUDE_PROJECT_MD, AgyNativeConfigKind.CLAUDE_PROJECT_DIR_MD,
            AgyNativeConfigKind.CLAUDE_PROJECT_MEMORY,
            AgyNativeConfigKind.OPENCODE_PROJECT_MEMORY, AgyNativeConfigKind.OPENCODE_PROJECT_JSON,
            AgyNativeConfigKind.OPENCODE_PROJECT_JSONC, AgyNativeConfigKind.OPENCODE_DIR_JSON,
            AgyNativeConfigKind.OPENCODE_DIR_JSONC)
        fun validName(name: String) = name.isNotBlank() && name.length <= 128 &&
            !name.startsWith('.') && name.none { it == '/' || it == '\\' || it.isISOControl() }
    }
}

/** A native file snapshot, not a second configuration store. Never log its contents. */
class AgyNativeConfigSnapshot internal constructor(
    val runtimeId: String,
    val kind: AgyNativeConfigKind,
    val path: String,
    val text: String,
    val exists: Boolean,
    internal val fingerprint: String,
    val target: AgyNativeConfigTarget,
    val profile: String
)

class AgyNativeConfigManager(context: Context) {
    private val app = context.applicationContext
    private fun profile()=AgentPersistentStorage.activeProfile(app)
    private suspend fun request(runtime:RuntimeEnvironment,profile:String,intent:JsonObject,requireSelection:Boolean=false):JsonObject {
        verify(runtime,requireSelection);check(this.profile()==profile)
        ai.antigem.data.local.LocalServerManager.prepareLocalChatHost(app)
        verify(runtime,requireSelection);check(this.profile()==profile)
        val receipt=ai.antigem.data.session.AgclioV2ServicesClient.forPinnedSharedBridge(nativeHostTimeoutSeconds=150)
            .agyNativeConfig(runtime.id,profile,buildJsonObject {
                intent.forEach { (key, value) -> put(key,value) }
                put("selectedScope",requireSelection || RuntimeEnvironments.current(app).identity == runtime.identity)
                intent["workspace"]?.jsonPrimitive?.contentOrNull?.let {
                    put("workspace",RuntimeEnvironments.projectPathForRuntime(app,runtime,it.removePrefix("file://")))
                }
            }).getOrThrow()
        verify(runtime,requireSelection);check(this.profile()==profile && receipt["profile"]?.jsonPrimitive?.contentOrNull==profile)
        return receipt
    }
    internal suspend fun readMcpCache(expected: AgyNativeConfigSnapshot, server: String): JsonObject {
        check(expected.kind == AgyNativeConfigKind.MCP && AgyNativeConfigTarget.validName(server))
        val intent = buildJsonObject {
            put("operation", "readMcpCache")
            put("kind", expected.kind.name)
            put("name", server)
            put("fingerprint", expected.fingerprint)
            expected.target.workspace?.let { put("workspace", it) }
        }
        val runtime = runtime()
        check(runtime.id == expected.runtimeId) { "运行环境已切换，请刷新配置。" }
        val observation = request(runtime, expected.profile, intent, requireSelection = true)
        check(observation["configPath"]?.jsonPrimitive?.contentOrNull == expected.path) {
            "原生配置已变化，请重新读取。"
        }
        return checkNotNull(observation["cache"] as? JsonObject)
    }

    private fun targetIntent(operation:String,target:AgyNativeConfigTarget)=buildJsonObject {
        put("operation",operation);put("kind",target.kind.name);target.name?.let{put("name",it)};target.workspace?.let{put("workspace",it)}
    }
    private fun snapshot(runtime:RuntimeEnvironment,profile:String,target:AgyNativeConfigTarget,receipt:JsonObject)=AgyNativeConfigSnapshot(
        runtime.id,target.kind,checkNotNull(receipt["path"]?.jsonPrimitive?.contentOrNull),checkNotNull(receipt["text"]?.jsonPrimitive?.contentOrNull),
        checkNotNull(receipt["exists"]?.jsonPrimitive?.booleanOrNull),checkNotNull(receipt["fingerprint"]?.jsonPrimitive?.contentOrNull),target,profile)
    /** Actual guest filesystem/CLI capability invoked only by the trusted Android host. */
    suspend fun executeHostConfig(runtime:RuntimeEnvironment,profile:String,intent:org.json.JSONObject,current:()->Boolean):org.json.JSONObject {
        check(current() && this.profile()==profile)
        fun field(name:String)=intent.optString(name).takeUnless{intent.isNull(name)||it.isBlank()}
        fun projected(value:AgyNativeConfigSnapshot)=org.json.JSONObject().put("profile",profile).put("path",value.path).put("text",value.text).put("exists",value.exists).put("fingerprint",value.fingerprint)
        val operation=intent.getString("configOperation")
        val requireSharedAgentMounts = intent.optBoolean("requireSharedAgentMounts")
        check(!requireSharedAgentMounts || (operation == "inspect" &&
            field("kind") == AgyNativeConfigKind.MCP.name &&
            RuntimeEnvironments.independentDistro(runtime) != null)) {
            "AGY MCP cache requires the Linux profile mounts."
        }
        val result=when(operation) {
            "listAgentDefinitions" -> org.json.JSONObject().put("profile",profile).put("output",listAgentDefinitionsHost(runtime,field("workspace")))
            "listNames" -> org.json.JSONObject().put("profile",profile).put("names",org.json.JSONArray(gate.withLock { listNamesUnlocked(runtime,AgyNativeConfigKind.valueOf(intent.getString("kind")),field("workspace")) }))
            "inspect","save" -> {
                val target=AgyNativeConfigTarget(AgyNativeConfigKind.valueOf(intent.getString("kind")),field("name"),field("workspace"))
                val before=inspectHost(target, runtime.id, profile.takeIf { requireSharedAgentMounts })
                if(operation=="inspect") projected(before).apply {
                    if (requireSharedAgentMounts) put("sharedAgentMounts", true)
                } else {
                    check(before.profile==profile && before.fingerprint==intent.getString("fingerprint")) { "Native config revision changed" }
                    projected(saveHost(before,intent.getString("text"),runtime.id))
                }
            }
            else -> error("Unsupported native config operation")
        }
        check(current() && this.profile()==profile)
        return result
    }
    private fun runtime(): RuntimeEnvironment =
        RuntimeEnvironments.current(app).also {
            check(!AuthPreferences.currentRemoteMode && it.isInstalled && it.supportsStdio) {
                "本地 CLI 运行环境不可用。"
            }
        }
    private fun verify(runtime: RuntimeEnvironment, requireSelection: Boolean = true) {
        val current = if (requireSelection) RuntimeEnvironments.current(app) else RuntimeEnvironments.byId(app, runtime.id)
        check(!AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint() &&
            current != null && current.identity == runtime.identity && current.isInstalled) {
            "运行环境已切换，请刷新配置。"
        }
    }

    /**
     * In independent Linux, Agclio redirects DSH/Codex/Claude/OpenCode config roots into
     * [AgentPersistentStorage] via env vars (`DSH_HOME`, `CODEX_HOME`, `CLAUDE_CONFIG_DIR`,
     * `XDG_CONFIG_HOME`). Resolve global native files to those actual CLI directories.
     */
    private fun persistentGlobalPath(
        runtime: RuntimeEnvironment,
        kind: AgyNativeConfigKind,
    ): Pair<String, List<String>>? {
        if (RuntimeEnvironments.independentDistro(runtime) == null) return null
        return when (kind) {
            AgyNativeConfigKind.DSH_HOME_AGENTS -> {
                val dir = AgentPersistentStorage.guestAgentDir(app, runtime, AgentPersistentStorage.AgentScope.DSH).trimEnd('/')
                "$dir/AGENTS.md" to listOf(dir)
            }
            AgyNativeConfigKind.CODEX_USER_AGENTS -> {
                val dir = AgentPersistentStorage.guestAgentDir(app, runtime, AgentPersistentStorage.AgentScope.CODEX).trimEnd('/')
                "$dir/AGENTS.md" to listOf(dir)
            }
            AgyNativeConfigKind.CODEX_USER_OVERRIDE -> {
                val dir = AgentPersistentStorage.guestAgentDir(app, runtime, AgentPersistentStorage.AgentScope.CODEX).trimEnd('/')
                "$dir/AGENTS.override.md" to listOf(dir)
            }
            AgyNativeConfigKind.CLAUDE_USER_MD -> {
                val dir = AgentPersistentStorage.guestAgentDir(app, runtime, AgentPersistentStorage.AgentScope.CLAUDE).trimEnd('/')
                "$dir/CLAUDE.md" to listOf(dir)
            }
            AgyNativeConfigKind.CLAUDE_USER_RULES -> {
                val dir = AgentPersistentStorage.guestAgentDir(app, runtime, AgentPersistentStorage.AgentScope.CLAUDE).trimEnd('/')
                "$dir/rules/agclio-global-context.md" to listOf(dir, "$dir/rules")
            }
            AgyNativeConfigKind.OPENCODE_USER_AGENTS -> {
                val xdg = AgentPersistentStorage.guestXdgConfigDir(app, runtime).trimEnd('/')
                "$xdg/opencode/AGENTS.md" to listOf(xdg, "$xdg/opencode")
            }
            AgyNativeConfigKind.OPENCODE_USER_JSON -> {
                val xdg = AgentPersistentStorage.guestXdgConfigDir(app, runtime).trimEnd('/')
                "$xdg/opencode/opencode.json" to listOf(xdg, "$xdg/opencode")
            }
            AgyNativeConfigKind.OPENCODE_USER_JSONC -> {
                val xdg = AgentPersistentStorage.guestXdgConfigDir(app, runtime).trimEnd('/')
                "$xdg/opencode/opencode.jsonc" to listOf(xdg, "$xdg/opencode")
            }
            else -> null
        }
    }

    private suspend fun targetPath(runtime: RuntimeEnvironment, target: AgyNativeConfigTarget): String {
        val project = target.workspace?.let {
            val path = RuntimeEnvironments.projectPathForRuntime(app, runtime, it.removePrefix("file://"))
            require(path.startsWith("/") && path != "/" && path.split('/').none { part -> part == ".." } &&
                path.none { ch -> ch.isISOControl() }) { "无效的工作区路径。" }
            val sh = runtime.resolveExecutable("sh", runtime.homePath)
            val result = runtime.executeArgv(listOf(sh, "-c", "test -d \"\$1\" && cd \"\$1\" && pwd -P", "agy-project", path),
                timeoutSeconds = 10)
            check(result.exitCode == 0 && result.output.startsWith("/") && result.output != "/" &&
                !result.output.contains('\n')) { "当前运行环境无法访问该工作区。" }
            result.output
        }
        val resolvedGlobal = if (project == null) persistentGlobalPath(runtime, target.kind) else null
        val path = resolvedGlobal?.first ?: target.path(runtime.homePath, project)
        if (project == null && target.kind in setOf(AgyNativeConfigKind.AGENTS_MD,
                AgyNativeConfigKind.DSH_HOME_AGENTS, AgyNativeConfigKind.DSH_SHARED_AGENTS,
                AgyNativeConfigKind.CODEX_USER_AGENTS, AgyNativeConfigKind.CODEX_USER_OVERRIDE,
                AgyNativeConfigKind.CLAUDE_USER_RULES, AgyNativeConfigKind.CLAUDE_USER_MD,
                AgyNativeConfigKind.OPENCODE_USER_AGENTS, AgyNativeConfigKind.OPENCODE_USER_JSON,
                AgyNativeConfigKind.OPENCODE_USER_JSONC, AgyNativeConfigKind.GEMINI_MD,
                AgyNativeConfigKind.CONFIG_AGENTS_MD, AgyNativeConfigKind.CONFIG_GEMINI_MD)) {
            val sh = runtime.resolveExecutable("sh", runtime.homePath)
            val parents = resolvedGlobal?.second
                ?: target.kind.relativePath.split('/').dropLast(1).runningFold(runtime.homePath.trimEnd('/')) { p, name -> "$p/$name" }.drop(1)
            val result = runtime.executeArgv(listOf(sh, "-c",
                "set -eu; for p do [ ! -L \"\$p\" ] || exit 41; if [ -e \"\$p\" ]; then [ -d \"\$p\" ] || exit 41; fi; done",
                "agclio-global-config") + parents, timeoutSeconds = 10)
            check(result.exitCode == 0) { "全局指令目录存在符号链接或不是普通目录，请通过原生终端管理。" }
        }
        if (target.kind == AgyNativeConfigKind.CLAUDE_PROJECT_DIR_MD) {
            val sh = runtime.resolveExecutable("sh", runtime.homePath)
            val result = runtime.executeArgv(listOf(sh, "-c",
                "set -eu; p=\"\$1/.claude\"; [ ! -L \"\$p\" ] || exit 41; if [ -e \"\$p\" ]; then [ -d \"\$p\" ] || exit 41; fi",
                "claude-project-instructions", requireNotNull(project)), timeoutSeconds = 10)
            check(result.exitCode == 0) { "Claude 项目目录不是普通目录或存在符号链接。" }
        }
        if (target.kind == AgyNativeConfigKind.CLAUDE_PROJECT_MEMORY) {
            // Refuse parent-directory redirects, including dangling symlinks, before
            // reusing the existing native compare-and-write implementation.
            val sh = runtime.resolveExecutable("sh", runtime.homePath)
            val result = runtime.executeArgv(listOf(sh, "-c",
                "set -eu; for p in \"\$1/.claude\" \"\$1/.claude/rules\"; do [ ! -L \"\$p\" ] || exit 41; if [ -e \"\$p\" ]; then [ -d \"\$p\" ] || exit 41; fi; done",
                "claude-project-memory", requireNotNull(project)), timeoutSeconds = 10)
            check(result.exitCode == 0) { "Claude 规则目录不是普通目录，或存在符号链接；请在原生终端管理。" }
        }
        if (target.kind in setOf(AgyNativeConfigKind.OPENCODE_PROJECT_MEMORY,
                AgyNativeConfigKind.OPENCODE_DIR_JSON, AgyNativeConfigKind.OPENCODE_DIR_JSONC)) {
            val sh = runtime.resolveExecutable("sh", runtime.homePath)
            val result = runtime.executeArgv(listOf(sh, "-c",
                "set -eu; p=\"\$1/.opencode\"; [ ! -L \"\$p\" ] || exit 41; if [ -e \"\$p\" ]; then [ -d \"\$p\" ] || exit 41; fi",
                "opencode-project-memory", requireNotNull(project)), timeoutSeconds = 10)
            check(result.exitCode == 0) { "OpenCode 目录不是普通目录或存在符号链接。" }
        }
        if (target.kind.agentDefinition) {
            val root = (project ?: runtime.homePath).trimEnd('/')
            val parents = path.removePrefix("$root/").split('/').dropLast(1)
                .runningFold(root) { parent, part -> "$parent/$part" }.drop(1)
            val sh = runtime.resolveExecutable("sh", runtime.homePath)
            val result = runtime.executeArgv(listOf(sh, "-c",
                "set -eu; for p do [ ! -L \"\$p\" ] || exit 41; if [ -e \"\$p\" ]; then [ -d \"\$p\" ] || exit 41; fi; done",
                "agy-agent-definition") + parents, timeoutSeconds = 10)
            check(result.exitCode == 0) { "Agent 定义目录存在符号链接或不是普通目录。" }
        }
        return path
    }

    private suspend fun read(runtime: RuntimeEnvironment, target: AgyNativeConfigTarget,
        requireSelection: Boolean = true, strictStorageProfile: String? = null): AgyNativeConfigSnapshot {
        verify(runtime, requireSelection)
        val readProfile=profile()
        val kind = target.kind
        val path = targetPath(runtime, target)
        val sh = runtime.resolveExecutable("sh", runtime.homePath)
        check(strictStorageProfile == null || strictStorageProfile == readProfile)
        // The existing Linux launch contract refuses degraded storage when a
        // caller explicitly requires a profile XDG directory. Pin that same
        // profile for the runtime's .gemini bind, not the mutable selection.
        val mountRequirement = strictStorageProfile?.let { profile ->
            mapOf("XDG_CONFIG_HOME" to AgentPersistentStorage.guestXdgConfigDir(app, runtime, profile))
        }.orEmpty()
        val result = runtime.executeArgv(listOf(sh, "-c", READ, "agy-config", path), timeoutSeconds = 15,
            environment = mountRequirement, storageProfile = strictStorageProfile)
        verify(runtime, requireSelection)
        check(profile()==readProfile)
        check(result.exitCode == 0) { "无法读取 CLI 原生配置（退出码 ${result.exitCode}）。符号链接或超限文件请使用终端。" }
        if (result.output == "MISSING") return AgyNativeConfigSnapshot(runtime.id, kind, path,
            when {
                kind == AgyNativeConfigKind.MCP -> "{\n  \"mcpServers\": {}\n}\n"
                kind == AgyNativeConfigKind.SKILLS_MANIFEST || kind == AgyNativeConfigKind.RULES_MANIFEST -> "{\n  \"entries\": []\n}\n"
                kind.markdown -> ""
                else -> "{}\n"
            }, false, "MISSING", target,readProfile)
        check(result.output.startsWith("FILE:")) { "AGY 配置读取结果无效。" }
        val bytes = Base64.decode(result.output.removePrefix("FILE:"), Base64.DEFAULT)
        check(bytes.size <= MAX_BYTES) { "配置文件过大，请使用终端。" }
        val text = bytes.toString(Charsets.UTF_8)
        check(text.toByteArray(Charsets.UTF_8).contentEquals(bytes)) { "配置不是 UTF-8，请使用终端。" }
        return AgyNativeConfigSnapshot(runtime.id, kind, path, text, true, fingerprint(bytes), target,readProfile)
    }

    /** Official definition inventory, not a list of currently running subagents. */
    suspend fun listAgentDefinitions(workspace: String? = null): String = withContext(Dispatchers.IO) {
        val runtime=runtime();val profile=profile()
        val receipt=request(runtime,profile,buildJsonObject {put("operation","listAgentDefinitions");workspace?.let{put("workspace",it)}},true)
        checkNotNull(receipt["output"]?.jsonPrimitive?.contentOrNull)
    }
    private suspend fun listAgentDefinitionsHost(runtime:RuntimeEnvironment,workspace:String?):String = withContext(Dispatchers.IO) {
        gate.withLock {
            val cwd = if (workspace == null) runtime.homePath else
                targetPath(runtime, AgyNativeConfigTarget(AgyNativeConfigKind.AGENTS_MD,
                    workspace = workspace)).removeSuffix("/AGENTS.md")
            verify(runtime,false)
            val executable = runtime.resolveExecutable("agy", cwd, emptyMap())
            val result = runtime.executeArgv(
                listOf(executable, "agents"),
                timeoutSeconds = 20, workingDir = cwd)
            verify(runtime,false)
            check(result.exitCode == 0) { "AGY Agent 定义查询失败（退出码 ${result.exitCode}）。请在原生终端检查。" }
            check(result.output.length <= 128 * 1024) { "Agent 定义列表过大，请使用原生终端。" }
            result.output
        }
    }

    /** Edit one member against an already inspected native revision. */
    suspend fun patch(expected: AgyNativeConfigSnapshot, path: List<String>, value: JsonElement?,
        targetRuntimeId: String? = null): AgyNativeConfigSnapshot =
        save(expected, AgyConfigPatch.change(expected.kind, expected.text, path, value), targetRuntimeId)

    suspend fun inspect(kind: AgyNativeConfigKind): AgyNativeConfigSnapshot = inspect(AgyNativeConfigTarget(kind))

    suspend fun inspect(target: AgyNativeConfigTarget): AgyNativeConfigSnapshot = withContext(Dispatchers.IO) {
        val runtime=runtime();val profile=profile();snapshot(runtime,profile,target,request(runtime,profile,targetIntent("inspect",target),true))
    }

    /** Inspect a verified session's environment without changing the global selection. */
    suspend fun inspectForRuntime(kind: AgyNativeConfigKind, runtimeId: String): AgyNativeConfigSnapshot =
        inspectForRuntime(AgyNativeConfigTarget(kind), runtimeId)

    suspend fun inspectForRuntime(target: AgyNativeConfigTarget, runtimeId: String): AgyNativeConfigSnapshot = withContext(Dispatchers.IO) {
        val runtime=boundRuntime(runtimeId);val profile=profile();snapshot(runtime,profile,target,request(runtime,profile,targetIntent("inspect",target)))
    }
    internal suspend fun inspectHost(kind:AgyNativeConfigKind,runtimeId:String)=inspectHost(AgyNativeConfigTarget(kind),runtimeId)
    internal suspend fun inspectHost(target:AgyNativeConfigTarget,runtimeId:String,
        strictStorageProfile: String? = null):AgyNativeConfigSnapshot =
        withContext(Dispatchers.IO) {
            gate.withLock {
                val runtime = boundRuntime(runtimeId)
                read(runtime, target, requireSelection = false, strictStorageProfile = strictStorageProfile)
            }
        }

    private fun boundRuntime(runtimeId: String): RuntimeEnvironment =
        checkNotNull(RuntimeEnvironments.byId(app, runtimeId)) { "原运行环境不可用。" }.also {
            check(it.isInstalled && it.supportsStdio) { "原运行环境不可用。" }
        }

    private suspend fun listNamesUnlocked(
        runtime: RuntimeEnvironment,
        kind: AgyNativeConfigKind,
        workspace: String? = null
    ): List<String> {
        require(kind.named)
        val target = AgyNativeConfigTarget(kind, "agclio-probe", workspace)
        val mode = when {
            kind.skill -> "skill"
            kind == AgyNativeConfigKind.AGENT_DIR_MD -> "agent-dir"
            else -> "rule"
        }
        val base = targetPath(runtime, target).removeSuffix(when (mode) {
            "skill" -> "/agclio-probe/SKILL.md"
            "agent-dir" -> "/agclio-probe/agent.md"
            else -> "/agclio-probe.md"
        })
        val sh = runtime.resolveExecutable("sh", runtime.homePath)
        val result = runtime.executeArgv(listOf(sh, "-c", LIST, "agy-customizations", base, mode), timeoutSeconds = 15)
        verify(runtime,false)
        check(result.exitCode == 0) { "无法读取原生目录（退出码 ${result.exitCode}）。" }
        return result.output.lineSequence().filter { it.isNotEmpty() }.map { line ->
            check(line.startsWith("NAME:")) { "原生目录返回无效记录。" }
            Base64.decode(line.removePrefix("NAME:"), Base64.DEFAULT).toString(Charsets.UTF_8)
        }.filter { AgyNativeConfigTarget.validName(it) }.distinct().sorted().toList()
    }

    /** Discover standard direct child files only. Manifests and inherited paths
     * are interpreted by the CLI, not by an alternative discovery engine. */
    suspend fun listNames(kind: AgyNativeConfigKind, workspace: String? = null): List<String> = withContext(Dispatchers.IO) {
        val runtime=runtime();val profile=profile()
        val receipt=request(runtime,profile,buildJsonObject {put("operation","listNames");put("kind",kind.name);workspace?.let{put("workspace",it)}},true)
        checkNotNull(receipt["names"] as? JsonArray).map { it.jsonPrimitive.content }
    }

    suspend fun save(expected:AgyNativeConfigSnapshot,text:String,targetRuntimeId:String?=null):AgyNativeConfigSnapshot=withContext(Dispatchers.IO) {
        val runtime=targetRuntimeId?.let(::boundRuntime)?:runtime();check(runtime.id==expected.runtimeId && profile()==expected.profile)
        val intent=JsonObject(targetIntent("save",expected.target)+mapOf("fingerprint" to JsonPrimitive(expected.fingerprint),"text" to JsonPrimitive(text)))
        snapshot(runtime,expected.profile,expected.target,request(runtime,expected.profile,intent,targetRuntimeId==null))
    }
    internal suspend fun patchHost(expected:AgyNativeConfigSnapshot,path:List<String>,value:JsonElement?,runtimeId:String)=
        saveHost(expected,AgyConfigPatch.change(expected.kind,expected.text,path,value),runtimeId)
    internal suspend fun saveHost(expected: AgyNativeConfigSnapshot, text: String,
        targetRuntimeId: String? = null): AgyNativeConfigSnapshot = withContext(Dispatchers.IO) {
        gate.withLock {
            val runtime = targetRuntimeId?.let(::boundRuntime) ?: runtime()
            val requireSelection = targetRuntimeId == null
            check(profile()==expected.profile && runtime.id == expected.runtimeId && expected.path == targetPath(runtime, expected.target)) {
                "运行环境已切换，请刷新配置。"
            }
            val bytes = text.toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_BYTES) { "配置文件超过 128 KiB，请使用终端。" }
            if (!expected.kind.markdown) validateNativeAgyConfig(expected.kind, text)
            val before = read(runtime, expected.target, requireSelection)
            check(before.profile==expected.profile && profile()==expected.profile && before.path == expected.path && before.fingerprint == expected.fingerprint) {
                "原生配置路径或内容已变化，请重新读取。"
            }
            if (before.exists && before.text == text) return@withLock before
            val sh = runtime.resolveExecutable("sh", runtime.homePath)
            val handle = runtime.startStdioProcess(listOf(sh, "-c", WRITE, "agy-config", expected.path, expected.fingerprint),
                runtime.homePath, redirectErrorStream = true)
            val process = handle.process
            try {
                val code = runInterruptible {
                    process.outputStream.use { it.write(bytes) }
                    check(process.waitFor(15, TimeUnit.SECONDS)) { "保存配置超时，请重新读取。" }
                    process.exitValue()
                }
                check(code == 0) {
                    if (code == 43) "原生配置已发生变化，请重新读取。"
                    else "CLI 配置保存失败（退出码 $code）。"
                }
            } finally {
                if (process.isAlive) handle.terminateTree()
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                runCatching { process.outputStream.close() }
            }
            verify(runtime, requireSelection)
            val after = read(runtime, expected.target, requireSelection)
            check(after.profile==expected.profile && profile()==expected.profile && after.path == expected.path && after.exists && after.fingerprint == fingerprint(bytes)) { "无法确认配置保存结果，请重新读取。" }
            after
        }
    }

    companion object {
        private val gate = Mutex()
        private const val MAX_BYTES = 128 * 1024
        private const val LIST = "set -eu\nbase=\"\$1\"\nmode=\"\$2\"\nn=0\nif [ ! -e \"\$base\" ]; then exit 0; fi\n[ -d \"\$base\" ] || exit 41\nif [ \"\$mode\" = skill ]; then\n  set -- \"\$base\"/*/SKILL.md\nelif [ \"\$mode\" = agent-dir ]; then\n  set -- \"\$base\"/*/agent.md\nelse\n  set -- \"\$base\"/*.md\nfi\nfor f do\n  [ -f \"\$f\" ] || continue\n  n=\$((n+1))\n  [ \"\$n\" -le 512 ] || exit 42\n  if [ \"\$mode\" = skill ]; then\n    dir=\${f%/SKILL.md}\n    name=\${dir##*/}\n  elif [ \"\$mode\" = agent-dir ]; then\n    dir=\${f%/agent.md}\n    name=\${dir##*/}\n  else\n    name=\${f##*/}\n    name=\${name%.md}\n  fi\n  encoded=\$(printf '%s' \"\$name\" | base64) || exit 41\n  printf 'NAME:'\n  printf '%s' \"\$encoded\" | tr -d '\\n'\n  printf '\\n'\ndone"
        private fun fingerprint(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        private const val READ = "set -eu\np=\"\$1\"\nif [ -L \"\$p\" ]; then exit 41; fi\nif [ ! -e \"\$p\" ]; then printf 'MISSING\\n'; exit 0; fi\n[ -f \"\$p\" ] || exit 41\n[ \"\$(wc -c < \"\$p\")\" -le 131072 ] || exit 42\nprintf 'FILE:'\nencoded=\$(base64 < \"\$p\") || exit 41\nprintf '%s' \"\$encoded\" | tr -d '\\n'\nprintf '\\n'"
        private const val WRITE = "set -eu\numask 077\np=\"\$1\"\nexpected=\"\$2\"\ncheck_original() {\n  [ ! -L \"\$p\" ] || return 1\n  if [ \"\$expected\" = MISSING ]; then [ ! -e \"\$p\" ]; else\n    [ -f \"\$p\" ] || return 1\n    actual=\$(sha256sum < \"\$p\") || return 1\n    [ \"\${actual%% *}\" = \"\$expected\" ]\n  fi\n}\ncheck_original || exit 43\nmkdir -p \"\$(dirname \"\$p\")\"\ntmp=\$(mktemp \"\$p.agclio.XXXXXX\")\ntrap 'rm -f \"\$tmp\"' 0\ncat > \"\$tmp\"\n[ \"\$(wc -c < \"\$tmp\")\" -le 131072 ] || exit 42\ncheck_original || exit 43\nmv -f \"\$tmp\" \"\$p\""
    }
}

/** Validate without reserializing: comments, formatting and unrecognized native fields survive. */
@OptIn(ExperimentalSerializationApi::class)
internal fun validateNativeAgyConfig(kind: AgyNativeConfigKind, text: String): JsonObject {
    val parser = Json {
        allowComments = kind in setOf(AgyNativeConfigKind.MCP, AgyNativeConfigKind.OPENCODE_USER_JSONC, AgyNativeConfigKind.OPENCODE_PROJECT_JSONC, AgyNativeConfigKind.OPENCODE_DIR_JSONC)
        allowTrailingComma = allowComments
    }
    val cleaned = text.removePrefix("\uFEFF")
    val root = try { parser.parseToJsonElement(cleaned) as? JsonObject }
        catch (_: Exception) { null }
    require(root != null) { "配置必须为有效的 JSON 对象（MCP 支持 JSONC）。" }
    if (kind == AgyNativeConfigKind.MCP) {
        require(root["mcpServers"] == null || root["mcpServers"] is JsonObject) { "mcpServers 必须为对象。" }
        require((root["mcpServers"] as? JsonObject).orEmpty().values.all { it is JsonObject }) {
            "MCP 服务器定义必须为对象。"
        }
    }
    return root
}

/**
 * Extracts dynamic hook event names from a hook object (any non-metadata key whose value is a
 * JSON array), supporting both built-in and arbitrary/future hook event names.
 */
internal fun extractDynamicHookEvents(hook: JsonObject): List<String> =
    hook.entries.mapNotNull { (key, value) ->
        if (value is JsonArray && !key.startsWith("$") && key.isNotBlank()) key else null
    }

/** OpenCode instruction fields, without exposing surrounding credentials. */
data class OpenCodeInstructionField(val path: List<String>, val value: JsonElement?, val array: Boolean) {
    val title: String get() = path.joinToString(".")
    fun editText(): String = if (array) value?.toString() ?: "[]"
        else (value as? JsonPrimitive)?.content.orEmpty()
}

fun nativeOpenCodeInstructionFields(kind: AgyNativeConfigKind, text: String): List<OpenCodeInstructionField> {
    val root = validateNativeAgyConfig(kind, text)
    return buildList {
        val instructions = root["instructions"]
        if (instructions == null || instructions is JsonArray &&
            instructions.all { it is JsonPrimitive && it.isString }) {
            add(OpenCodeInstructionField(listOf("instructions"), instructions, true))
        }
        for ((group, key) in listOf("agents" to "system", "agent" to "prompt")) {
            for ((name, raw) in (root[group] as? JsonObject).orEmpty()) {
                val agent = raw as? JsonObject ?: continue
                val value = agent[key]
                if (value == null || value is JsonPrimitive && value.isString) {
                    add(OpenCodeInstructionField(listOf(group, name, key), value, false))
                }
            }
        }
    }
}

fun editNativeOpenCodeInstruction(kind: AgyNativeConfigKind, text: String,
    field: OpenCodeInstructionField, input: String): String {
    require(field in nativeOpenCodeInstructionFields(kind, text)) { "原生配置已变化，请重新读取字段。" }
    val value = if (field.array) {
        val array = Json.parseToJsonElement(input) as? JsonArray ?: error("instructions 必须为 JSON 字符串数组。")
        require(array.all { it is JsonPrimitive && it.isString }) { "instructions 必须为 JSON 字符串数组。" }
        array
    } else JsonPrimitive(input)
    return AgyConfigPatch.change(kind, text, field.path, value)
}

/** Read-only projection of native values; no guessed server health or tool availability. */
data class AgyNativeConfigEntry(val name: String, val detail: String)
fun nativeAgyConfigEntries(kind: AgyNativeConfigKind, text: String): List<AgyNativeConfigEntry>? {
    val root = runCatching { validateNativeAgyConfig(kind, text) }.getOrNull() ?: return null
    if (kind == AgyNativeConfigKind.HOOKS) {
        return root.entries.mapNotNull { (name, raw) ->
            if (name.startsWith("$") && raw is JsonPrimitive) return@mapNotNull null
            val hook = raw as? JsonObject
            val events = if (hook != null) extractDynamicHookEvents(hook) else emptyList()
            val enabled = (hook?.get("enabled") as? JsonPrimitive)?.booleanOrNull
            AgyNativeConfigEntry(name, listOf(if (hook == null) "配置未知" else if (enabled == false) "配置停用" else "配置启用",
                events.joinToString(", ")).filter { it.isNotBlank() }.joinToString(" · "))
        }
    }
    if (kind != AgyNativeConfigKind.MCP && kind != AgyNativeConfigKind.SETTINGS) return emptyList()
    if (kind == AgyNativeConfigKind.MCP) {
        return (root["mcpServers"] as? JsonObject).orEmpty().map { (name, raw) ->
            val server = raw as JsonObject
            val disabled = (server["disabled"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            val transport = when {
                server["command"] is JsonPrimitive -> "stdio"
                server["serverUrl"] is JsonPrimitive || server["url"] is JsonPrimitive -> "HTTP"
                else -> "传输类型未知"
            }
            val detail = when {
                disabled == true -> "已停用"
                disabled == false || server["disabled"] == null -> "配置启用 · 连接状态未知"
                else -> "配置状态未知"
            }
            AgyNativeConfigEntry(name, "$transport · $detail")
        }
    }
    val labels = linkedMapOf(
        "agentMode" to "执行模式", "toolPermission" to "工具权限",
        "artifactReviewPolicy" to "Artifact 审阅", "enableTerminalSandbox" to "终端沙箱",
        "allowNonWorkspaceAccess" to "非工作区访问", "useG1Credits" to "AI Credits",
        "queuedMessages" to "消息队列", "verbosity" to "输出详细度"
    )
    val entries = labels.map { (id, label) ->
        AgyNativeConfigEntry(label, (root[id] as? JsonPrimitive)?.contentOrNull
            ?: if (root[id] == null) "CLI 默认值" else "无法解析")
    }.toMutableList()
    val permissions = root["permissions"] as? JsonObject
    for (key in listOf("allow", "ask", "deny")) {
        val rules = permissions?.get(key) as? JsonArray
        if (rules != null) entries += AgyNativeConfigEntry("权限 · $key", "${rules.size} 条原生规则")
    }
    return entries
}
