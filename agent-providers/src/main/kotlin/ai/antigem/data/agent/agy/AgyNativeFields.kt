package ai.antigem.data.agent.agy

import kotlinx.serialization.json.*
import ai.antigem.data.agent.AgentControl
import ai.antigem.data.agent.AgentControlChoice
import ai.antigem.data.agent.AgentControlScope
import ai.antigem.data.agent.AgentControlType

enum class AgyFieldType { BOOLEAN, INTEGER, STRING, LIST, MAP, CHOICE, RULES }

data class AgyNativeField(
    val path: List<String>, val label: String, val type: AgyFieldType,
    val value: JsonElement?, val detail: String = "", val sensitive: Boolean = false,
    val choices: List<String> = emptyList(), val required: Boolean = false
) {
    // Unknown or malformed native values must remain intact until the user
    // explicitly resolves them in the original-file editor.
    val structuredEditable: Boolean get() = value == null || when (type) {
        AgyFieldType.BOOLEAN -> value == JsonPrimitive(true) || value == JsonPrimitive(false)
        AgyFieldType.INTEGER -> value is JsonPrimitive && !value.isString && value.intOrNull != null
        AgyFieldType.STRING -> value is JsonPrimitive && value.isString
        AgyFieldType.CHOICE -> value is JsonPrimitive && value.isString && value.content in choices
        AgyFieldType.LIST, AgyFieldType.RULES -> value is JsonArray && value.all {
            it is JsonPrimitive && it.isString && (type != AgyFieldType.RULES || it.content.none { ch -> ch == '\n' || ch == '\r' })
        }
        AgyFieldType.MAP -> value is JsonObject && value.values.all { it is JsonPrimitive && it.isString }
    }
    val summary: String get() = when {
        !structuredEditable -> "非标准原生值 · 请在原文件中核对"
        value == null -> "默认"
        sensitive -> "已配置（隐藏内容）"
        value is JsonArray -> value.size.toString() + " 项"
        type == AgyFieldType.BOOLEAN -> if (value == JsonPrimitive(true)) "已开启" else "已关闭"
        value is JsonPrimitive && value.isString -> value.content.ifBlank { "默认" }
        else -> value.toString()
    }

    fun editText(): String = when (type) {
        AgyFieldType.STRING, AgyFieldType.CHOICE -> (value as? JsonPrimitive)?.contentOrNull
            ?: choices.firstOrNull().orEmpty()
        AgyFieldType.RULES -> (value as? JsonArray)?.joinToString("\n") { it.jsonPrimitive.content }.orEmpty()
        AgyFieldType.BOOLEAN -> value?.toString() ?: "false"
        AgyFieldType.INTEGER -> value?.toString() ?: "0"
        AgyFieldType.LIST -> value?.toString() ?: "[]"
        AgyFieldType.MAP -> value?.toString() ?: "{}"
    }

    /** Project only known scalar values into the shared settings UI.
     * The caller edits a draft; native parsing, unset and confirmation remain unchanged. */
    fun choiceControl(draft: String): AgentControl? {
        if (!structuredEditable || sensitive) return null
        val options = when (type) {
            AgyFieldType.BOOLEAN -> listOf(AgentControlChoice("true", "开启"), AgentControlChoice("false", "关闭"))
            AgyFieldType.CHOICE -> choices.distinct().map { AgentControlChoice(it, it.ifBlank { "默认模式" }) }
            else -> return null
        }
        if (options.isEmpty()) return null
        return AgentControl(path.last(), label, draft.takeIf { selected -> options.any { it.id == selected } }, options,
            scope = AgentControlScope.GLOBAL,
            type = if (type == AgyFieldType.BOOLEAN) AgentControlType.TOGGLE else AgentControlType.SELECT)
    }

    fun parse(text: String): JsonElement {
        require(structuredEditable) { "请先在原文件中核对非标准值。" }
        val result = when (type) {
            AgyFieldType.STRING, AgyFieldType.CHOICE -> JsonPrimitive(text)
            AgyFieldType.RULES -> JsonArray(text.lineSequence().filter { it.isNotBlank() }.map { JsonPrimitive(it) }.toList())
            else -> Json.parseToJsonElement(text.trim())
        }
        when (type) {
            AgyFieldType.BOOLEAN -> require(result in listOf(JsonPrimitive(true), JsonPrimitive(false)))
            AgyFieldType.INTEGER -> require(result is JsonPrimitive && !result.isString && result.intOrNull != null)
            AgyFieldType.LIST -> require(result is JsonArray && result.all { it is JsonPrimitive && it.isString })
            AgyFieldType.MAP -> require(result is JsonObject && result.values.all { it is JsonPrimitive && it.isString })
            AgyFieldType.CHOICE -> require((result as JsonPrimitive).content in choices)
            AgyFieldType.RULES -> {
                val original = (value as? JsonArray).orEmpty()
                val actions = setOf("read_file", "write_file", "read_url", "execute_url", "command", "unsandboxed", "mcp")
                require((result as JsonArray).all { rule ->
                    if (rule in original) true else {
                        val raw = rule.jsonPrimitive.content
                        val open = raw.indexOf('(')
                        open > 0 && raw.substring(0, open) in actions && raw.endsWith(')') &&
                            raw.substring(open + 1, raw.length - 1).isNotBlank() && raw.none { it.isISOControl() }
                    }
                })
            }
            AgyFieldType.STRING -> Unit
        }
        if (required) require((result as JsonPrimitive).content.isNotBlank())
        if (path.last() in setOf("url", "serverUrl")) {
            val uri = java.net.URI((result as JsonPrimitive).content)
            require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null)
        }
        return result
    }
}

fun nativeAgyMcpFields(text: String, name: String): List<AgyNativeField> {
    val root = validateNativeAgyConfig(AgyNativeConfigKind.MCP, text)
    val server = (root["mcpServers"] as? JsonObject)?.get(name) as? JsonObject ?: return emptyList()
    val path = listOf("mcpServers", name)
    fun field(key: String, label: String, type: AgyFieldType, detail: String = "", sensitive: Boolean = false,
        choices: List<String> = emptyList(), required: Boolean = false) =
        AgyNativeField(path + key, label, type, server[key], detail, sensitive, choices, required)
    return buildList {
        add(field("disabled", "停用服务器", AgyFieldType.BOOLEAN, "只修改原生启用配置，不证明连接状态。"))
        if ("command" in server && "url" !in server && "serverUrl" !in server) {
            add(field("command", "执行命令", AgyFieldType.STRING, required = true))
            add(field("args", "命令参数", AgyFieldType.LIST, "JSON 字符串数组，保留顺序和重复值。"))
            add(field("env", "环境变量", AgyFieldType.MAP, sensitive = true))
            add(field("cwd", "启动目录", AgyFieldType.STRING))
        } else if ("command" !in server && ("url" in server || "serverUrl" in server)) {
            val key = if ("url" in server && "serverUrl" !in server) "url" else "serverUrl"
            add(field(key, "Streamable HTTP 地址", AgyFieldType.STRING, sensitive = true, required = true))
            add(field("headers", "HTTP 请求头", AgyFieldType.MAP, sensitive = true))
            add(field("authProviderType", "认证提供方", AgyFieldType.CHOICE,
                "未设置时由 CLI 自动发现 OAuth；Google ADC 需已配置凭据。", choices = listOf("google_credentials")))
            val oauth = server["oauth"] as? JsonObject
            for (keyName in listOf("clientId", "clientSecret")) add(AgyNativeField(
                path + listOf("oauth", keyName), "OAuth " + keyName, AgyFieldType.STRING,
                oauth?.get(keyName), "手动 OAuth 凭据，由 CLI 管理认证。", true))
        }
        add(field("enabledTools", "工具允许列表", AgyFieldType.LIST, "JSON 字符串数组；空数组与未设置分别保留。"))
        add(field("disabledTools", "工具禁用列表", AgyFieldType.LIST, "JSON 字符串数组；不是内置工具过滤。"))
        add(field("timeoutSeconds", "超时秒数", AgyFieldType.INTEGER, "0 或未设置：CLI 默认；负数：不限制。"))
    }
}

fun nativeAgyConfiguredTools(text: String, server: String): List<String> {
    val root = validateNativeAgyConfig(AgyNativeConfigKind.MCP, text)
    val entry = (root["mcpServers"] as? JsonObject)?.get(server) as? JsonObject ?: return emptyList()
    val names = (entry["tools"] as? JsonObject).orEmpty().keys +
        listOf("enabledTools", "disabledTools").flatMap { key ->
            (entry[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { v -> v.isString }?.content }
        }
    return names.filter { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }.distinct().sorted()
}

fun nativeAgyToolFields(text: String, server: String, tool: String): List<AgyNativeField> {
    require(tool.isNotBlank() && tool.length <= 256 && tool.none(Char::isISOControl))
    val root = validateNativeAgyConfig(AgyNativeConfigKind.MCP, text)
    val entry = (root["mcpServers"] as? JsonObject)?.get(server) as? JsonObject ?: return emptyList()
    val item = (entry["tools"] as? JsonObject)?.get(tool) as? JsonObject
    val path = listOf("mcpServers", server, "tools", tool)
    return listOf(
        AgyNativeField(path + "eager", tool + " · Eager", AgyFieldType.BOOLEAN, item?.get("eager"),
            "默认 Lazy；提前加载完整 Schema 可能增加每轮上下文和额度消耗。"),
        AgyNativeField(path + "background", tool + " · 后台执行", AgyFieldType.CHOICE, item?.get("background"),
            choices = listOf("off", "always"))
    )
}

fun nativeAgyPermissionFields(text: String): List<AgyNativeField> {
    val root = validateNativeAgyConfig(AgyNativeConfigKind.SETTINGS, text)
    val permissions = root["permissions"] as? JsonObject
    val rules = listOf("deny", "ask", "allow").map { key ->
        AgyNativeField(listOf("permissions", key), key.replaceFirstChar { it.uppercase() } + " 权限规则",
            AgyFieldType.RULES, permissions?.get(key),
            "每行 action(target)，例如 read_file(/path)、write_file(src/)、read_url(example.com)、execute_url(example.com)、command(git status)、unsandboxed(command)、mcp(server/tool)。优先级由 AGY 决定。")
    }
    return rules + listOf(
        AgyNativeField(listOf("agentMode"), "执行模式", AgyFieldType.CHOICE, root["agentMode"],
            "自动模式需要真实终端沙箱及账号支持；实际可用模式以官方 CLI 为准。",
            choices = listOf("", "auto", "accept-edits", "plan")),
        AgyNativeField(listOf("toolPermission"), "工具权限策略", AgyFieldType.CHOICE, root["toolPermission"],
            "AGY 1.4.4 起，沙箱不可用时 proceed-in-sandbox 由 CLI 按 request-review 处理；保留原配置。",
            choices = listOf("request-review", "proceed-in-sandbox", "strict", "always-proceed")),
        AgyNativeField(listOf("enableTerminalSandbox"), "终端沙箱", AgyFieldType.BOOLEAN, root["enableTerminalSandbox"],
            "实际沙箱能力由 CLI 和操作系统决定；Crest/Burrow 的模拟成功不代表真实隔离。配置开启不代表沙箱有效。"),
        AgyNativeField(listOf("allowNonWorkspaceAccess"), "非工作区访问", AgyFieldType.BOOLEAN, root["allowNonWorkspaceAccess"]),
        AgyNativeField(listOf("artifactReviewPolicy"), "Artifact 审阅", AgyFieldType.CHOICE, root["artifactReviewPolicy"],
            choices = listOf("asks-for-review", "agent-decides", "always-proceed")),
        AgyNativeField(listOf("useG1Credits"), "允许使用 AI Credits", AgyFieldType.BOOLEAN, root["useG1Credits"],
            "明确启用后，套餐额度耗尽可能消耗付费 Credits。")
    )
}
