package ai.antigem.data.agent.agy

import android.content.Context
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

enum class AgyNativeConfigKind(val relativePath: String) {
    MCP(".gemini/config/mcp_config.json"),
    SETTINGS(".gemini/antigravity-cli/settings.json")
}

/** A native file snapshot, not a second configuration store. Never log its contents. */
class AgyNativeConfigSnapshot internal constructor(
    val runtimeId: String,
    val kind: AgyNativeConfigKind,
    val path: String,
    val text: String,
    val exists: Boolean,
    internal val fingerprint: String
)

class AgyNativeConfigManager(context: Context) {
    private val app = context.applicationContext
    private fun runtime(): RuntimeEnvironment =
        RuntimeEnvironments.requireRustStdio(RuntimeEnvironments.current(app)).also {
            check(!AuthPreferences.currentRemoteMode && it.isInstalled && it.supportsStdio) {
                "本地 AGY CLI 运行环境不可用。"
            }
        }
    private fun verify(runtime: RuntimeEnvironment) {
        check(!AuthPreferences.currentRemoteMode && RuntimeEnvironments.current(app).id == runtime.id) {
            "运行环境已切换，请刷新配置。"
        }
    }

    private suspend fun read(runtime: RuntimeEnvironment, kind: AgyNativeConfigKind): AgyNativeConfigSnapshot {
        verify(runtime)
        val path = runtime.homePath + "/" + kind.relativePath
        val sh = runtime.resolveExecutable("sh", runtime.homePath)
        val result = runtime.executeArgv(listOf(sh, "-c", READ, "agy-config", path), timeoutSeconds = 15)
        verify(runtime)
        check(result.exitCode == 0) { "无法读取 AGY 原生配置（退出码 ${result.exitCode}）。符号链接或超限文件请使用终端。" }
        if (result.output == "MISSING") return AgyNativeConfigSnapshot(runtime.id, kind, path,
            if (kind == AgyNativeConfigKind.MCP) "{\n  \"mcpServers\": {}\n}\n" else "{}\n",
            false, "MISSING")
        check(result.output.startsWith("FILE:")) { "AGY 配置读取结果无效。" }
        val bytes = Base64.decode(result.output.removePrefix("FILE:"), Base64.DEFAULT)
        check(bytes.size <= MAX_BYTES) { "配置文件过大，请使用终端。" }
        val text = bytes.toString(Charsets.UTF_8)
        check(text.toByteArray(Charsets.UTF_8).contentEquals(bytes)) { "配置不是 UTF-8，请使用终端。" }
        return AgyNativeConfigSnapshot(runtime.id, kind, path, text, true, fingerprint(bytes))
    }

    suspend fun inspect(kind: AgyNativeConfigKind): AgyNativeConfigSnapshot = withContext(Dispatchers.IO) {
        gate.withLock { read(runtime(), kind) }
    }

    suspend fun save(expected: AgyNativeConfigSnapshot, text: String): AgyNativeConfigSnapshot = withContext(Dispatchers.IO) {
        gate.withLock {
            val runtime = runtime()
            check(runtime.id == expected.runtimeId && expected.path == runtime.homePath + "/" + expected.kind.relativePath) {
                "运行环境已切换，请刷新配置。"
            }
            val bytes = text.toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_BYTES) { "配置文件超过 128 KiB，请使用终端。" }
            validateNativeAgyConfig(expected.kind, text)
            val before = read(runtime, expected.kind)
            check(before.fingerprint == expected.fingerprint) { "原生配置已被其他客户端修改，请重新读取。" }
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
                    else "AGY 配置保存失败（退出码 $code）。"
                }
            } finally {
                if (process.isAlive) handle.terminateTree()
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                runCatching { process.outputStream.close() }
            }
            verify(runtime)
            val after = read(runtime, expected.kind)
            check(after.exists && after.fingerprint == fingerprint(bytes)) { "无法确认配置保存结果，请重新读取。" }
            after
        }
    }

    companion object {
        private val gate = Mutex()
        private const val MAX_BYTES = 128 * 1024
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
        allowComments = kind == AgyNativeConfigKind.MCP
        allowTrailingComma = kind == AgyNativeConfigKind.MCP
    }
    val root = try { parser.parseToJsonElement(text) as? JsonObject }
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

/** Read-only projection of native values; no guessed server health or tool availability. */
data class AgyNativeConfigEntry(val name: String, val detail: String)
fun nativeAgyConfigEntries(kind: AgyNativeConfigKind, text: String): List<AgyNativeConfigEntry>? {
    val root = runCatching { validateNativeAgyConfig(kind, text) }.getOrNull() ?: return null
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
