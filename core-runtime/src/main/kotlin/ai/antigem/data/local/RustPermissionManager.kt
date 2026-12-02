package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Unified Android client for the Rust CLI permission management endpoints
 * (`/api/local/permissions/catalog` and `/api/local/permissions/params`).
 *
 * All permission presets, native protocol parameter mappings, approval-vs-file-access
 * metadata, and grant rule mutations are owned by Rust; Kotlin only supplies
 * already-negotiated adapter capabilities and executes the resulting native payloads.
 */
object RustPermissionManager {
    data class PermissionOption(
        val id: String,
        val kind: String,
        val selected: Boolean,
        val supported: Boolean,
        val approvalPolicy: String?,
        val fileAccessScope: String?,
        val unadaptedReason: String?,
    )

    data class CatalogResult(
        val source: String,
        val shortcuts: List<PermissionOption>,
        val options: List<PermissionOption>,
        val customPreset: Boolean,
        val inherited: Boolean,
    )

    data class AgyHubPresetResult(
        val preset: String,
        val inheritGlobal: Boolean,
        val autoExecutionPolicy: String?,
        val nonWorkspaceFileAccessPolicy: String?,
        val artifactReviewMode: String? = null,
    )

    data class AgyHubGrantsResult(
        val allow: List<String>,
        val deny: List<String>,
        val ask: List<String>,
    )

    data class AcpLaunchPermissionResult(
        val extraArgs: List<String>,
        val extraEnv: Map<String, String>,
        val restoreModeId: String?,
    )

    data class CodexEffectiveResult(
        val threadId: String,
        val profileId: String?,
        val approvalPolicy: String?,
        val sandboxType: String?,
    )

    /**
     * Resolve quick-panel shortcuts and full-settings options on the already-running Rust host.
     * Never launches or restarts a service for UI controls.
     */
    suspend fun catalog(
        source: String,
        ids: List<String> = emptyList(),
        currentMode: String? = null,
        codexContext: JSONObject? = null,
        claudeContext: JSONObject? = null,
        agyHubContext: JSONObject? = null,
    ): CatalogResult? = withContext(Dispatchers.IO) {
        val host = LocalServerManager.activeRustHost() ?: return@withContext null
        val body = JSONObject().put("source", source)
        if (ids.isNotEmpty()) body.put("ids", JSONArray(ids))
        currentMode?.takeIf { it.isNotBlank() }?.let { body.put("currentMode", it) }
        codexContext?.let { body.put("codex", it) }
        claudeContext?.let { body.put("claude", it) }
        agyHubContext?.let { body.put("agyHub", it) }
        val response = host.call("/api/local/permissions/catalog", body, timeoutSeconds = 3)
        if (!LocalServerManager.isActiveRustHost(host) || !response.optBoolean("success", false)) {
            return@withContext null
        }
        CatalogResult(
            source = response.optString("source", source),
            shortcuts = parseOptions(response.optJSONArray("shortcuts")),
            options = parseOptions(response.optJSONArray("options")),
            customPreset = response.optBoolean("customPreset", false),
            inherited = response.optBoolean("inherited", false),
        )
    }

    /** Convenience wrapper returning `(id, kind)` pairs for the quick permission panel. */
    suspend fun shortcuts(source: String, ids: List<String>): List<Pair<String, String>> {
        if (ids.isEmpty()) return emptyList()
        val result = catalog(source = source, ids = ids) ?: return emptyList()
        return result.shortcuts
            .mapNotNull { opt -> (opt.id to opt.kind).takeIf { opt.id in ids && opt.kind.isNotBlank() } }
    }

    data class CodexTurnControlsResult(
        val params: JSONObject,
        val collaborationMode: JSONObject?,
        val serviceTierForTurn: String?,
    )

    data class ClaudeEffortControlResult(
        val effort: String?,
        val spawnEffort: String,
    )

    data class ClaudeThinkingControlResult(
        val enabled: Boolean,
        val sendLive: Boolean,
        val maxThinkingTokens: Int,
        val thinkingDisplay: String?,
        val spawnThinking: String,
    )

    /** Build Codex `thread/start` (`forTurn = false`) or `turn/start` (`forTurn = true`) permission, collaborationMode & serviceTier JSON params. */
    suspend fun codexPermissionParams(
        context: Context,
        mode: String,
        forTurn: Boolean,
        model: String? = null,
        effort: String? = null,
        planMode: Boolean = false,
        serviceTierForTurn: String? = null,
        availableServiceTiers: List<String> = emptyList(),
    ): Result<CodexTurnControlsResult> =
        callParams(
            context,
            JSONObject()
                .put("agent", "codex")
                .put("mode", mode)
                .put("forTurn", forTurn)
                .put("planMode", planMode)
                .apply {
                    model?.takeIf { it.isNotBlank() }?.let { put("model", it) }
                    effort?.takeIf { it.isNotBlank() }?.let { put("effort", it) }
                    serviceTierForTurn?.takeIf { it.isNotBlank() }?.let { put("serviceTierForTurn", it) }
                    if (availableServiceTiers.isNotEmpty()) put("availableServiceTiers", JSONArray(availableServiceTiers))
                },
        ).mapCatching { data ->
            val params = data.optJSONObject("params") ?: error("Rust 未返回 Codex 权限参数")
            CodexTurnControlsResult(
                params = params,
                collaborationMode = data.optJSONObject("collaborationMode"),
                serviceTierForTurn = data.optNullableString("serviceTierForTurn"),
            )
        }

    /** Validate Claude permission mode against negotiated capability flags in Rust. */
    suspend fun claudePermissionParams(
        context: Context,
        mode: String,
        customProvider: Boolean,
        supportsAutoMode: Boolean,
    ): Result<String> = callParams(
        context,
        JSONObject()
            .put("agent", "claude")
            .put("mode", mode)
            .put("customProvider", customProvider)
            .put("supportsAutoMode", supportsAutoMode),
    ).map { data ->
        data.optString("mode", mode)
    }

    /** Validate & resolve Claude effort control payload in Rust. */
    suspend fun claudeEffortControl(context: Context, level: String?): Result<ClaudeEffortControlResult> =
        callEndpoint(
            context,
            "/api/local/cli/controls/claude",
            JSONObject()
                .put("kind", "effort")
                .apply { if (level != null) put("level", level) },
        ).map { data ->
            ClaudeEffortControlResult(
                effort = data.optNullableString("effort"),
                spawnEffort = data.optString("spawnEffort", "default"),
            )
        }

    /** Resolve Claude thinking budget and live/spawn control payload in Rust. */
    suspend fun claudeThinkingControl(
        context: Context,
        enabled: Boolean,
        customProvider: Boolean,
        customThinkingBudget: Int,
    ): Result<ClaudeThinkingControlResult> =
        callEndpoint(
            context,
            "/api/local/cli/controls/claude",
            JSONObject()
                .put("kind", "thinking")
                .put("enabled", enabled)
                .put("customProvider", customProvider)
                .put("customThinkingBudget", customThinkingBudget.coerceAtLeast(0)),
        ).map { data ->
            ClaudeThinkingControlResult(
                enabled = data.optBoolean("enabled", enabled),
                sendLive = data.optBoolean("sendLive", true),
                maxThinkingTokens = data.optInt("maxThinkingTokens", 0),
                thinkingDisplay = data.optNullableString("thinkingDisplay"),
                spawnThinking = data.optString("spawnThinking", if (enabled) "on" else "off"),
            )
        }

    /** Parse Codex server-confirmed effective permission payload in Rust. */
    suspend fun codexEffectivePermission(
        context: Context,
        threadId: String,
        rawJson: String?,
        fromSettings: Boolean,
    ): CodexEffectiveResult? = withContext(Dispatchers.IO) {
        if (threadId.isBlank() || rawJson.isNullOrBlank()) return@withContext null
        val raw = runCatching { JSONObject(rawJson) }.getOrNull() ?: return@withContext null
        val data = callParams(
            context,
            JSONObject()
                .put("agent", "codex-effective")
                .put("threadId", threadId)
                .put("raw", raw)
                .put("fromSettings", fromSettings),
        ).getOrNull() ?: return@withContext null
        val eff = data.optJSONObject("effective") ?: return@withContext null
        CodexEffectiveResult(
            threadId = eff.optString("threadId", threadId),
            profileId = eff.optNullableString("profileId"),
            approvalPolicy = eff.optNullableString("approvalPolicy"),
            sandboxType = eff.optNullableString("sandboxType"),
        )
    }

    /** Build OpenCode session `permissions` rule array JSON for `(mode, agent)`. */
    suspend fun openCodeEffectiveMode(context: Context, rules: JSONArray?, agent: String): Result<String?> =
        callParams(context, JSONObject()
            .put("agent", "opencode-effective")
            .put("agentMode", agent)
            .apply { rules?.let { put("rules", it) } }
        ).map { it.optNullableString("mode") }

    suspend fun openCodePermissionRules(context: Context, mode: String, agent: String): Result<JSONArray?> =
        callParams(
            context,
            JSONObject()
                .put("agent", "opencode")
                .put("mode", mode)
                .put("agentMode", agent),
        ).map { data ->
            if (!data.optBoolean("hasExplicitRules", false)) null
            else data.optJSONArray("permissions") ?: JSONArray()
        }

    /** Resolve AGY Hub preset (`inherit`, `manual`, `wide`, `auto`) to native policy enum values. */
    suspend fun agyHubPreset(context: Context, preset: String): Result<AgyHubPresetResult> =
        callParams(
            context,
            JSONObject()
                .put("agent", "agy-hub-preset")
                .put("preset", preset),
        ).map { data ->
            AgyHubPresetResult(
                preset = data.optString("preset", preset),
                inheritGlobal = data.optBoolean("inheritGlobal", false),
                autoExecutionPolicy = data.optNullableString("autoExecutionPolicy"),
                nonWorkspaceFileAccessPolicy = data.optNullableString("nonWorkspaceFileAccessPolicy"),
                artifactReviewMode = data.optNullableString("artifactReviewMode"),
            )
        }

    /** Mutate AGY Hub global permission grants (`add`, `remove`, `change`) in Rust. */
    suspend fun agyHubMutateGrants(
        context: Context,
        op: String,
        allow: List<String>,
        deny: List<String>,
        ask: List<String>,
        action: String? = null,
        pattern: String? = null,
        rawRule: String? = null,
        decision: String? = null,
    ): Result<AgyHubGrantsResult> = callParams(
        context,
        JSONObject()
            .put("agent", "agy-hub-grants")
            .put("op", op)
            .put(
                "grants",
                JSONObject()
                    .put("allow", JSONArray(allow))
                    .put("deny", JSONArray(deny))
                    .put("ask", JSONArray(ask)),
            )
            .apply {
                action?.let { put("action", it) }
                pattern?.let { put("pattern", it) }
                rawRule?.let { put("rawRule", it) }
                decision?.let { put("decision", it) }
            },
    ).mapCatching { data ->
        val grants = data.optJSONObject("grants") ?: error("Rust 未返回更新后的权限规则")
        AgyHubGrantsResult(
            allow = grants.optJSONArray("allow").toStringList(),
            deny = grants.optJSONArray("deny").toStringList(),
            ask = grants.optJSONArray("ask").toStringList(),
        )
    }

    /** Resolve ACP launch permission flags/env and session restore mode in Rust. */
    suspend fun acpLaunchPermissions(
        context: Context,
        providerId: String,
        applyPermissionMode: Boolean,
        agyFullAccess: Boolean = false,
        openCodeMode: String? = null,
        codexMode: String? = null,
    ): Result<AcpLaunchPermissionResult> = callParams(
        context,
        JSONObject()
            .put("agent", "acp-launch")
            .put("providerId", providerId)
            .put("applyPermissionMode", applyPermissionMode)
            .put("agyFullAccess", agyFullAccess)
            .apply {
                openCodeMode?.let { put("opencodeMode", it) }
                codexMode?.let { put("codexMode", it) }
            },
    ).map { data -> parseAcpLaunchResult(data) }

    /** Blocking bridge for synchronous IO-thread ACP launch paths; ensures the Rust host is running. */
    fun acpLaunchPermissionsBlocking(
        context: Context,
        providerId: String,
        applyPermissionMode: Boolean,
        agyFullAccess: Boolean = false,
        openCodeMode: String? = null,
        codexMode: String? = null,
    ): Result<AcpLaunchPermissionResult> = kotlinx.coroutines.runBlocking {
        acpLaunchPermissions(context, providerId, applyPermissionMode, agyFullAccess, openCodeMode, codexMode)
    }

    private fun parseAcpLaunchResult(data: JSONObject): AcpLaunchPermissionResult {
        val envObj = data.optJSONObject("extraEnv")
        val envMap = buildMap {
            if (envObj != null) {
                val keys = envObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    put(key, envObj.optString(key))
                }
            }
        }
        return AcpLaunchPermissionResult(
            extraArgs = data.optJSONArray("extraArgs").toStringList(),
            extraEnv = envMap,
            restoreModeId = data.optNullableString("restoreModeId"),
        )
    }

    data class AgyNativePluginRecord(
        val name: String,
        val version: String?,
        val enabled: Boolean?,
        val source: String?,
        val components: Map<String, List<String>>,
    )

    /** Parse and validate `agy plugin list --json` output in Rust. */
    suspend fun parseAgyNativePlugins(context: Context, output: String): Result<List<AgyNativePluginRecord>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val host = LocalServerManager.activeRustHost()
                    ?: LocalServerManager.ensureRustHost(context)
                val response = host.call(
                    "/api/local/cli/plugins/agy/parse",
                    JSONObject().put("output", output),
                    timeoutSeconds = 5,
                )
                check(response.optBoolean("success", false)) {
                    response.optString("error").ifBlank { "AGY 插件列表解析失败" }
                }
                val rows = response.optJSONArray("plugins") ?: JSONArray()
                (0 until rows.length()).mapNotNull { index ->
                    val item = rows.optJSONObject(index) ?: return@mapNotNull null
                    val name = item.optString("name")
                    if (name.isBlank()) return@mapNotNull null
                    val compObj = item.optJSONObject("components")
                    val components = buildMap {
                        if (compObj != null) {
                            val keys = compObj.keys()
                            while (keys.hasNext()) {
                                val key = keys.next()
                                put(key, compObj.optJSONArray(key).toStringList())
                            }
                        }
                    }
                    AgyNativePluginRecord(
                        name = name,
                        version = item.optNullableString("version"),
                        enabled = if (item.has("enabled") && !item.isNull("enabled")) item.optBoolean("enabled") else null,
                        source = item.optNullableString("source"),
                        components = components,
                    )
                }
            }
        }

    /** Validate Paseo permission mode against provider-advertised modes in Rust. */
    suspend fun paseoValidateMode(
        context: Context,
        providerId: String,
        modeId: String?,
        availableModes: List<String>,
    ): Result<String?> = callParams(
        context,
        JSONObject()
            .put("agent", "paseo")
            .put("providerId", providerId)
            .apply { modeId?.let { put("modeId", it) } }
            .put("availableModes", JSONArray(availableModes)),
    ).map { data ->
        data.optNullableString("modeId")
    }

    private suspend fun callParams(context: Context, body: JSONObject): Result<JSONObject> =
        callEndpoint(context, "/api/local/permissions/params", body)

    private suspend fun callEndpoint(context: Context, path: String, body: JSONObject): Result<JSONObject> =
        withContext(Dispatchers.IO) {
            runCatching {
                val host = LocalServerManager.activeRustHost()
                    ?: LocalServerManager.ensureRustHost(context)
                val response = host.call(path, body, timeoutSeconds = 5)
                check(response.optBoolean("success", false)) {
                    response.optString("error").ifBlank { "Rust CLI 参数解析失败" }
                }
                response.optJSONObject("data") ?: error("Rust 未返回 CLI 参数数据")
            }
        }

    private fun parseOptions(array: JSONArray?): List<PermissionOption> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val obj = array.optJSONObject(index) ?: return@mapNotNull null
            val id = obj.optString("id")
            val kind = obj.optString("kind")
            if (id.isBlank() || kind.isBlank()) return@mapNotNull null
            PermissionOption(
                id = id,
                kind = kind,
                selected = obj.optBoolean("selected", false),
                supported = obj.optBoolean("supported", true),
                approvalPolicy = obj.optNullableString("approvalPolicy"),
                fileAccessScope = obj.optNullableString("fileAccessScope"),
                unadaptedReason = obj.optNullableString("unadaptedReason"),
            )
        }
    }

    private fun JSONObject.optNullableString(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { index -> optString(index).takeIf { it.isNotBlank() } }
    }
}
