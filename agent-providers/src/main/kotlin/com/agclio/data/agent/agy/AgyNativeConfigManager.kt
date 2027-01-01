package com.agclio.data.agent.agy

import android.content.Context
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.NativeGuestConfigHost
import com.agclio.data.local.LocalServerManager
import com.agclio.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import android.util.Base64
import com.agclio.domain.util.sha256Hex

enum class AgyNativeConfigKind(val title: String, val markdown: Boolean = false) {
    MCP("MCP"),
    SETTINGS("CLI 设置"),
    HOOKS("Hooks"),
    SKILLS_MANIFEST("Skills 发现清单"),
    RULES_MANIFEST("Rules 发现清单"),
    AGENTS_MD("AGENTS.md", true),
    DSH_HOME_AGENTS("DSH 全局指令", true),
    DSH_SHARED_AGENTS("共享 Agent 全局指令", true),
    CODEX_USER_AGENTS("Codex 全局指令", true),
    CODEX_USER_OVERRIDE("Codex 全局覆盖指令", true),
    CLAUDE_USER_RULES("Claude 全局规则", true),
    CLAUDE_USER_MD("Claude 用户指令", true),
    OPENCODE_USER_JSON("OpenCode 用户配置 JSON"),
    OPENCODE_USER_JSONC("OpenCode 用户配置 JSONC"),
    OPENCODE_USER_AGENTS("OpenCode 全局指令", true),
    GEMINI_MD("GEMINI.md", true),
    CODEX_PROJECT_OVERRIDE("Codex 项目覆盖指令", true),
    CLAUDE_PROJECT_MD("Claude 项目指令", true),
    CLAUDE_PROJECT_DIR_MD("Claude 目录指令", true),
    CLAUDE_PROJECT_MEMORY("Claude 项目知识索引", true),
    OPENCODE_PROJECT_MEMORY("OpenCode 项目知识索引", true),
    OPENCODE_PROJECT_JSON("OpenCode 项目配置"),
    OPENCODE_PROJECT_JSONC("OpenCode 项目配置 JSONC"),
    OPENCODE_DIR_JSON("OpenCode 目录配置"),
    OPENCODE_DIR_JSONC("OpenCode 目录配置 JSONC"),
    CONFIG_AGENTS_MD("config/AGENTS.md", true),
    CONFIG_GEMINI_MD("config/GEMINI.md", true),
    SKILL("共享 Skills", true),
    CLI_SKILL("CLI Skills", true),
    LEGACY_SKILL("旧版共享 Skills", true),
    SHARED_AGENTS_SKILL("跨工具 Skills", true),
    RULE("Rules", true),
    CLI_RULE("CLI Rules", true),
    AGENT_MD("Agent 定义（Markdown）", true),
    AGENT_DIR_MD("Agent 定义（目录）", true);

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
    val profile: String,
    internal val binding: String? = null,
)

class AgyNativeConfigManager(context: Context) {
    private val app = context.applicationContext
    private fun profile()=AgentPersistentStorage.activeProfile(app)
    private suspend fun request(runtime:RuntimeEnvironment,profile:String,intent:JsonObject,requireSelection:Boolean=false):JsonObject {
        verify(runtime,requireSelection);check(this.profile()==profile)
        com.agclio.data.local.LocalServerManager.prepareLocalChatHost(app)
        verify(runtime,requireSelection);check(this.profile()==profile)
        val receipt=com.agclio.data.session.AgclioV2ServicesClient.forPinnedSharedBridge(nativeHostTimeoutSeconds=150)
            .agyNativeConfig(runtime.id,profile,buildJsonObject {
                intent.forEach { (key, value) -> put(key,value) }
                put("selectedScope",requireSelection)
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
            put("expectedPath",expected.path)
            expected.binding?.let { put("expectedBinding",it) }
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
        checkNotNull(receipt["exists"]?.jsonPrimitive?.booleanOrNull),checkNotNull(receipt["fingerprint"]?.jsonPrimitive?.contentOrNull),target,profile,receipt["binding"]?.jsonPrimitive?.contentOrNull)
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

    /** Official definition inventory, not a list of currently running subagents. */
    suspend fun listAgentDefinitions(workspace: String? = null): String = withContext(Dispatchers.IO) {
        val runtime=runtime();val profile=profile()
        val receipt=request(runtime,profile,buildJsonObject {put("operation","listAgentDefinitions");workspace?.let{put("workspace",it)}},true)
        checkNotNull(receipt["output"]?.jsonPrimitive?.contentOrNull)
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
        withContext(Dispatchers.IO) { gate.withLock {
            val runtime=boundRuntime(runtimeId)
            check(target.kind==AgyNativeConfigKind.MCP)
            hostMcp(runtime,target,profile(),null,null,strictStorageProfile)
        } }

    // The shared MCP secret projection is already an authenticated host
    // callback. Do not re-enter Rust while it holds the profile lock.
    private suspend fun hostMcp(runtime:RuntimeEnvironment,target:AgyNativeConfigTarget,owner:String,
        expected:AgyNativeConfigSnapshot?,text:String?,strictStorageProfile:String?=null):AgyNativeConfigSnapshot {
        check(target.kind==AgyNativeConfigKind.MCP && profile()==owner &&
            (strictStorageProfile==null || strictStorageProfile==owner))
        val generation=checkNotNull(LocalServerManager.rustHostConnection().generation)
        val intent=org.json.JSONObject().put("operation",if(text==null)"inspect" else "save")
            .put("base",if(target.workspace==null)"gemini" else "workspace")
            .put("relative",if(target.workspace==null)"config/mcp_config.json" else ".agents/mcp_config.json")
            .put("mode","file").put("workspace",target.workspace?.removePrefix("file://") ?: org.json.JSONObject.NULL)
            .put("strictMounts",strictStorageProfile!=null)
        if(expected!=null)intent.put("fingerprint",expected.fingerprint).put("expectedPath",expected.path)
            .put("expectedBinding",expected.binding ?: org.json.JSONObject.NULL).put("text",text)
        val receipt=NativeGuestConfigHost.execute(app,runtime,owner,generation,intent){
            profile()==owner && !AuthPreferences.isRemoteEndpoint() &&
                LocalServerManager.rustHostConnection().generation==generation &&
                RuntimeEnvironments.byId(app,runtime.id)?.identity==runtime.identity
        }
        val output=receipt.getString("output")
        val exists=output!="MISSING"
        val bytes=if(exists){
            check(output.startsWith("FILE:"))
            Base64.decode(output.removePrefix("FILE:"),Base64.DEFAULT)
        }else null
        check(bytes==null || bytes.size<=MAX_BYTES)
        val actual=bytes?.toString(Charsets.UTF_8) ?: "{\n  \"mcpServers\": {}\n}\n"
        check(bytes==null || actual.toByteArray(Charsets.UTF_8).contentEquals(bytes))
        if(text!=null)check(exists && actual==text)
        return AgyNativeConfigSnapshot(runtime.id,target.kind,receipt.getString("path"),actual,exists,
            bytes?.let(::fingerprint) ?: "MISSING",target,owner,receipt.getString("binding"))
    }

    private fun boundRuntime(runtimeId: String): RuntimeEnvironment =
        checkNotNull(RuntimeEnvironments.byId(app, runtimeId)) { "原运行环境不可用。" }.also {
            check(it.isInstalled && it.supportsStdio) { "原运行环境不可用。" }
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
        val intent=JsonObject(targetIntent("save",expected.target)+mapOf("fingerprint" to JsonPrimitive(expected.fingerprint),"text" to JsonPrimitive(text),"expectedPath" to JsonPrimitive(expected.path),"expectedBinding" to (expected.binding?.let { JsonPrimitive(it) } ?: JsonNull)))
        snapshot(runtime,expected.profile,expected.target,request(runtime,expected.profile,intent,targetRuntimeId==null))
    }
    internal suspend fun patchHost(expected:AgyNativeConfigSnapshot,path:List<String>,value:JsonElement?,runtimeId:String)=
        saveHost(expected,AgyConfigPatch.change(expected.kind,expected.text,path,value),runtimeId)
    internal suspend fun saveHost(expected: AgyNativeConfigSnapshot,text:String,targetRuntimeId:String?=null):AgyNativeConfigSnapshot=withContext(Dispatchers.IO){
        gate.withLock {
            val runtime=targetRuntimeId?.let(::boundRuntime) ?: runtime()
            check(expected.kind==AgyNativeConfigKind.MCP && expected.runtimeId==runtime.id && expected.profile==profile())
            validateNativeAgyConfig(expected.kind,text)
            hostMcp(runtime,expected.target,expected.profile,expected,text)
        }
    }

    companion object {
        private val gate=Mutex()
        private const val MAX_BYTES=128*1024
        private fun fingerprint(bytes:ByteArray):String = sha256Hex(bytes)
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
        return (root["mcpServers"] as? JsonObject).orEmpty().mapNotNull { (name, raw) ->
            val server = raw as JsonObject
            val serverUrl = (server["serverUrl"] as? JsonPrimitive)?.contentOrNull
                ?: (server["url"] as? JsonPrimitive)?.contentOrNull
                ?: ""
            val headers = (server["headers"] as? JsonObject).orEmpty()
                .mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
                .toMap()
            if (com.agclio.data.agent.extensions.isAppManagedBuiltinMcp(name, serverUrl, headers = headers)) {
                return@mapNotNull null
            }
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
