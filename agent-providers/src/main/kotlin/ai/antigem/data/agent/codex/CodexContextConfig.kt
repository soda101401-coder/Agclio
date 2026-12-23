package ai.antigem.data.agent.codex

import ai.antigem.data.local.RustCodexRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Effective Codex context window and auto-compaction threshold from user config (`config.toml`).
 * Null values mean Codex uses the active model's built-in default.
 */
data class CodexContextSettings(
    val modelContextWindow: Long? = null,
    val autoCompactTokenLimit: Long? = null,
)

suspend fun CodexSessionFacade.readContextSettings(
    settingsTarget: String = mcpSettingsTarget(),
): Result<CodexContextSettings> = runCatching {
    readContextSettings(mcpBinding(null, settingsTarget), settingsTarget)
}.onFailure { if (it is CancellationException) throw it }

private suspend fun CodexSessionFacade.readContextSettings(
    binding: RustCodexRuntime.Binding?,
    settingsTarget: String,
): CodexContextSettings {
    checkMcpSettingsBinding(binding, settingsTarget)
    val response = client.rpc(
        "config/read",
        buildJsonObject { put("includeLayers", false) },
        binding = binding,
    ).getOrThrow()
    val config = (response as? JsonObject)?.get("config") as? JsonObject
        ?: error("Codex did not return an effective config.")
    checkMcpSettingsBinding(binding, settingsTarget)
    return CodexContextSettings(
        modelContextWindow = (config["model_context_window"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L },
        autoCompactTokenLimit = (config["model_auto_compact_token_limit"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L },
    )
}

suspend fun CodexSessionFacade.writeContextSettings(
    modelContextWindow: Long?,
    autoCompactTokenLimit: Long?,
    settingsTarget: String = mcpSettingsTarget(),
): Result<CodexContextSettings> = runCatching {
    require(modelContextWindow == null || modelContextWindow >= 16_000L) {
        "上下文容量至少为 16,000 tokens"
    }
    require(autoCompactTokenLimit == null || autoCompactTokenLimit >= 8_000L) {
        "自动压缩阈值至少为 8,000 tokens"
    }
    val binding = mcpBinding(null, settingsTarget)
    val response = client.rpc(
        "config/batchWrite",
        buildJsonObject {
            put("edits", buildJsonArray {
                add(buildJsonObject {
                    put("keyPath", "model_context_window")
                    put("value", modelContextWindow?.let(::JsonPrimitive) ?: JsonNull)
                    put("mergeStrategy", "replace")
                })
                add(buildJsonObject {
                    put("keyPath", "model_auto_compact_token_limit")
                    put("value", autoCompactTokenLimit?.let(::JsonPrimitive) ?: JsonNull)
                    put("mergeStrategy", "replace")
                })
            })
            put("reloadUserConfig", true)
        },
        binding = binding,
    ).getOrThrow()
    val status = ((response as? JsonObject)?.get("status") as? JsonPrimitive)?.content
    check(status == "ok" || status == "okOverridden") {
        "Codex 配置写入状态异常，请刷新后重试。"
    }
    readContextSettings(binding, settingsTarget)
}.onFailure { if (it is CancellationException) throw it }
