package ai.antigem.data.local

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.domain.model.AgentKind
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONException
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Independent OpenCode process, supervised by the selected Rust runtime.
 * The shared host forwards the native HTTP/SSE protocol to a private endpoint.
 * The Rust host owns the local overlay and model discovery; the legacy bridge
 * remains a remote and legacy-environment compatibility path.
 */
object RustOpenCodeRuntime {
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private fun lockFor(runtimeId: String): Mutex = locks.computeIfAbsent(runtimeId) { Mutex() }
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
            android.util.Log.w("RustOpenCodeRuntime", "Unhandled OpenCode runtime error", throwable)
        }
    )
    private val healthClient = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(2, TimeUnit.SECONDS).build()

    data class Status(val installed: Boolean, val running: Boolean, val binary: String? = null,
        val version: String? = null, val error: String? = null)

    data class Connection(val host: RustLocalBridge.Session, val generation: String, val operations: Set<String>,
        val runtimeId: String)

    // Check route, method and operation identity, not just the presence of a
    // similarly named operation elsewhere in a server's advertised schema.
    private data class Operation(val path: String, val method: String, val id: String, val required: Boolean = false)
    private val contract = listOf(
        Operation("/api/info", "get", "server.info", true),
        Operation("/api/event", "get", "event.subscribe", true),
        Operation("/api/session", "get", "session.list", true),
        Operation("/api/session", "post", "session.create", true),
        Operation("/api/session/active", "get", "session.active", true),
        Operation("/api/session/{sessionID}", "get", "session.get", true),
        Operation("/api/session/{sessionID}/prompt", "post", "session.prompt", true),
        Operation("/api/session/{sessionID}/interrupt", "post", "session.interrupt", true),
        Operation("/api/session/{sessionID}/message", "get", "session.message.list", true),
        Operation("/api/session/{sessionID}/permission", "get", "session.permission.list", true),
        Operation("/api/session/{sessionID}/permission/{requestID}/reply", "post", "session.permission.reply", true),
        Operation("/api/session/{sessionID}/form", "get", "session.form.list"),
        Operation("/api/session/{sessionID}/form/{formID}/reply", "post", "session.form.reply"),
        Operation("/api/session/{sessionID}/form/{formID}", "delete", "session.form.cancel"),
        Operation("/api/session/{sessionID}", "patch", "session.update"),
        Operation("/api/session/{sessionID}", "delete", "session.remove"),
        Operation("/api/session/{sessionID}/fork", "post", "session.fork"),
        Operation("/api/session/{sessionID}/agent", "post", "session.switchAgent"),
        Operation("/api/session/{sessionID}/model", "post", "session.switchModel"),
        Operation("/api/session/{sessionID}/command", "post", "session.command"),
        Operation("/api/config", "get", "config.get"),
        Operation("/api/experimental/generate/text", "post", "experimental.generate.text"),
        Operation("/api/permission/saved", "get", "permission.saved.list"),
        Operation("/api/permission/saved/{id}", "patch", "permission.saved.update"),
        Operation("/api/permission/saved/{id}", "delete", "permission.saved.remove"),
        Operation("/api/experimental/session/{sessionID}/export", "get", "experimental.session.export"),
        Operation("/api/experimental/session/import", "post", "experimental.session.import"),
        Operation("/api/session/{sessionID}/move", "post", "session.move"),
        Operation("/api/session/{sessionID}/context", "get", "session.context"),
        Operation("/api/session/{sessionID}/compact", "post", "session.compact"),
        Operation("/api/session/{sessionID}/inbox", "get", "session.inbox.list"),
        Operation("/api/session/{sessionID}/inbox/{inboxID}", "delete", "session.inbox.cancel"),
        Operation("/api/session/{sessionID}/inbox/{inboxID}", "patch", "session.inbox.update"),
        Operation("/api/session/{sessionID}/revert/stage", "post", "session.revert.stage"),
        Operation("/api/session/{sessionID}/revert", "delete", "session.revert.clear"),
        Operation("/api/session/{sessionID}/revert/commit", "post", "session.revert.commit"),
        Operation("/api/mcp", "get", "mcp.list"),
        Operation("/api/plugin", "get", "plugin.list"),
        Operation("/api/plugin/check", "post", "plugin.check"),
        Operation("/api/plugin/update", "post", "plugin.update"),
        Operation("/api/experimental/mcp/{server}/connect", "post", "experimental.mcp.connect"),
        Operation("/api/experimental/mcp/{server}/disconnect", "post", "experimental.mcp.disconnect"),
        Operation("/api/mcp/resource", "get", "mcp.resource.catalog"),
        Operation("/api/integration/{integrationID}", "get", "integration.get"),
        Operation("/api/pty", "get", "pty.list"),
        Operation("/api/pty", "post", "pty.create"),
        Operation("/api/pty/{ptyID}", "get", "pty.get"),
        Operation("/api/pty/{ptyID}", "put", "pty.update"),
        Operation("/api/pty/{ptyID}", "delete", "pty.remove"),
        Operation("/api/pty/{ptyID}/connect-token", "post", "pty.connect.token"),
        Operation("/api/pty/{ptyID}/connect", "get", "pty.connect")
    )

    /** The UI offers a complete lifecycle, not a partial create-only route. */
    val nativePtyManagementOperations: Set<String> = setOf("pty.list", "pty.create", "pty.get", "pty.update", "pty.remove")
    val nativePtySocketOperations: Set<String> = setOf("pty.connect.token", "pty.connect")

    // Resolve only document-local JSON pointers. Unknown shapes are not proof
    // of compatibility; in particular files=false must never be silently dropped.
    private fun resolveSchema(document: JSONObject, schema: JSONObject?): JSONObject? {
        var current = schema ?: return null
        val seen = mutableSetOf<String>()
        repeat(16) {
            val ref = current.optString("\$ref")
            if (ref.isEmpty()) return current
            if (!ref.startsWith("#/") || !seen.add(ref)) return null
            var target: JSONObject? = document
            for (part in ref.removePrefix("#/").split('/')) {
                target = target?.optJSONObject(part.replace("~1", "/").replace("~0", "~"))
            }
            current = target ?: return null
        }
        return null
    }

    private fun schemaAlternatives(document: JSONObject, schema: JSONObject?, depth: Int = 0): List<JSONObject> {
        if (depth >= 16) return emptyList()
        val resolved = resolveSchema(document, schema) ?: return emptyList()
        val alternatives = resolved.optJSONArray("anyOf") ?: resolved.optJSONArray("oneOf")
        if (alternatives == null) return listOf(resolved)
        return (0 until alternatives.length()).flatMap {
            schemaAlternatives(document, alternatives.optJSONObject(it), depth + 1)
        }
    }

    private fun acceptsType(document: JSONObject, schema: JSONObject?, type: String): Boolean =
        schemaAlternatives(document, schema).any { it.optString("type") == type }

    private fun acceptsValues(document: JSONObject, schema: JSONObject?, values: Set<String>): Boolean {
        val declared = schemaAlternatives(document, schema).flatMap { option ->
            val choices = option.optJSONArray("enum")
            if (choices != null) (0 until choices.length()).mapNotNull { choices.opt(it) as? String }
            else listOfNotNull(option.opt("const") as? String)
        }.toSet()
        return declared.containsAll(values)
    }

    private fun supportsPayload(document: JSONObject, op: Operation, endpoint: JSONObject): Boolean {
        if (op.id == "experimental.session.export") {
            val parameters = endpoint.optJSONArray("parameters") ?: return false
            return (0 until parameters.length()).any { index ->
                val parameter = resolveSchema(document, parameters.optJSONObject(index)) ?: return@any false
                val schema = parameter.optJSONObject("schema")
                parameter.optString("name") == "sanitize" && parameter.optString("in") == "query" &&
                    (acceptsType(document, schema, "boolean") ||
                        acceptsValues(document, schema, setOf("true", "false")))
            }
        }
        if (op.id == "pty.connect") return endpoint.opt("x-websocket") == true
        if (op.id !in setOf("session.revert.stage", "session.inbox.update", "session.permission.reply",
                "pty.create", "pty.update", "session.compact", "permission.saved.update",
                "experimental.session.import", "session.move", "plugin.check", "plugin.update",
                "session.form.reply", "session.switchAgent", "session.switchModel", "session.update")) return true
        val request = resolveSchema(document, endpoint.optJSONObject("requestBody")) ?: return false
        val body = resolveSchema(document,
            request.optJSONObject("content")?.optJSONObject("application/json")?.optJSONObject("schema")) ?: return false
        val properties = body.optJSONObject("properties") ?: return false
        val required = body.optJSONArray("required")
        fun requires(name: String) = required != null &&
            (0 until required.length()).any { required.optString(it) == name }
        fun type(name: String, expected: String) = acceptsType(document, properties.optJSONObject(name), expected)
        return when (op.id) {
            "session.revert.stage" -> requires("messageID") &&
                acceptsType(document, properties.optJSONObject("messageID"), "string") &&
                acceptsType(document, properties.optJSONObject("files"), "boolean")
            "session.compact" -> type("id", "string") &&
                acceptsValues(document, properties.optJSONObject("delivery"), setOf("steer", "queue"))
            "session.inbox.update" -> requires("delivery") &&
                acceptsValues(document, properties.optJSONObject("delivery"), setOf("steer", "queue"))
            "pty.create" -> type("title", "string") && type("command", "string") &&
                type("args", "array") && !requires("command") && !requires("args")
            "pty.update" -> type("title", "string") && schemaAlternatives(document,
                properties.optJSONObject("size")).any { size ->
                    val fields = size.optJSONObject("properties") ?: return@any false
                    listOf("rows", "cols").all { field ->
                        acceptsType(document, fields.optJSONObject(field), "integer") ||
                            acceptsType(document, fields.optJSONObject(field), "number")
                    }
                }
            "session.permission.reply" -> requires("decision") &&
                acceptsValues(document, properties.optJSONObject("decision"), setOf("once", "always", "reject")) &&
                acceptsType(document, properties.optJSONObject("message"), "string")
            "permission.saved.update" -> type("action", "string") && type("resource", "string")
            "session.form.reply" -> requires("answer") && type("answer", "object")
            "session.switchAgent" -> requires("agent") && type("agent", "string")
            "session.switchModel" -> requires("model") && type("model", "object") &&
                schemaHasProperties(document, properties.optJSONObject("model"), setOf("id", "providerID"))
            "session.update" -> type("title", "string") && type("archived", "boolean") && type("permissions", "array")
            "plugin.check" -> type("target", "string")
            "plugin.update" -> requires("targets") && type("targets", "array") &&
                acceptsType(document, arrayItemSchema(document, properties.optJSONObject("targets")), "string")
            "session.move" -> requires("directory") && type("directory", "string") &&
                acceptsValues(document, properties.optJSONObject("delivery"), setOf("steer", "queue"))
            "experimental.session.import" -> requires("info") && requires("messages") &&
                type("info", "object") && type("messages", "array") &&
                acceptsType(document, schemaProperty(document, properties.optJSONObject("location"), "directory"), "string")
            else -> false
        }
    }

    private fun schemaProperty(document: JSONObject, schema: JSONObject?, name: String): JSONObject? =
        schemaAlternatives(document, schema).firstNotNullOfOrNull { it.optJSONObject("properties")?.optJSONObject(name) }

    private fun schemaHasProperties(document: JSONObject, schema: JSONObject?, names: Set<String>): Boolean =
        schemaAlternatives(document, schema).any { option ->
            val properties = option.optJSONObject("properties") ?: return@any false
            names.all { properties.has(it) }
        }

    private fun arrayItemSchema(document: JSONObject, schema: JSONObject?): JSONObject? =
        schemaAlternatives(document, schema).firstNotNullOfOrNull { option ->
            if (option.optString("type") == "array") resolveSchema(document, option.optJSONObject("items"))
            else null
        }

    private fun responseBodySchema(document: JSONObject, endpoint: JSONObject): JSONObject? {
        val responses = endpoint.optJSONObject("responses") ?: return null
        val response = resolveSchema(document,
            responses.optJSONObject("200") ?: responses.optJSONObject("201")) ?: return null
        val content = response.optJSONObject("content") ?: return null
        val media = content.optJSONObject("application/json") ?: return null
        return resolveSchema(document, media.optJSONObject("schema"))
    }

    /** Validate the actual response envelope before advertising the MCP catalog operations. */
    private fun supportsSavedPermissionInfo(document: JSONObject, schema: JSONObject?): Boolean {
        val fields = setOf("id", "projectID", "action", "resource")
        return schemaHasProperties(document, schema, fields) &&
            fields.all { acceptsType(document, schemaProperty(document, schema, it), "string") }
    }

    private fun supportsResponse(document: JSONObject, op: Operation, endpoint: JSONObject): Boolean {
        if (op.id in setOf("permission.saved.remove", "session.move", "plugin.update", "pty.remove"))
            return endpoint.optJSONObject("responses")?.has("204") == true
        if (op.id !in setOf("mcp.list", "mcp.resource.catalog", "permission.saved.list", "permission.saved.update",
                "experimental.session.export", "experimental.session.import", "plugin.list", "plugin.check",
                "pty.list", "pty.get", "pty.create", "pty.update", "pty.connect.token")) return true
        val root = responseBodySchema(document, endpoint) ?: return false
        val data = schemaProperty(document, root, "data") ?: return false
        if (op.id.startsWith("pty.")) {
            val directory = schemaProperty(document, schemaProperty(document, root, "location"), "directory")
            if (!acceptsType(document, directory, "string")) return false
            if (op.id == "pty.connect.token")
                return acceptsType(document, schemaProperty(document, data, "ticket"), "string")
            val item = if (op.id == "pty.list") arrayItemSchema(document, data) else data
            if (item == null) return false
            return setOf("id", "title", "cwd").all {
                acceptsType(document, schemaProperty(document, item, it), "string")
            } && acceptsValues(document, schemaProperty(document, item, "status"), setOf("running", "exited")) &&
                (acceptsType(document, schemaProperty(document, item, "pid"), "integer") ||
                    acceptsType(document, schemaProperty(document, item, "pid"), "number"))
        }
        if (op.id in setOf("plugin.list", "plugin.check")) {
            val item = arrayItemSchema(document, data) ?: return false
            return acceptsType(document, schemaProperty(document, schemaProperty(document, root, "location"), "directory"), "string") &&
                schemaHasProperties(document, item, setOf("source", "features", "state")) &&
                acceptsType(document, schemaProperty(document, schemaProperty(document, item, "source"), "type"), "string") &&
                acceptsType(document, schemaProperty(document, schemaProperty(document, item, "state"), "status"), "string")
        }
        if (op.id == "experimental.session.import") {
            return acceptsType(document, schemaProperty(document, data, "id"), "string") &&
                acceptsType(document, schemaProperty(document, schemaProperty(document, data, "location"), "directory"), "string")
        }
        if (op.id == "experimental.session.export") {
            val info = schemaProperty(document, data, "info")
            val messages = schemaProperty(document, data, "messages")
            return schemaHasProperties(document, info, setOf("id", "location")) &&
                acceptsType(document, schemaProperty(document, info, "id"), "string") &&
                acceptsType(document, messages, "array")
        }
        if (op.id == "permission.saved.list") {
            if (!acceptsType(document, data, "array")) return false
            return supportsSavedPermissionInfo(document, arrayItemSchema(document, data))
        }
        if (op.id == "permission.saved.update")
            return acceptsType(document, data, "object") && supportsSavedPermissionInfo(document, data)
        if (op.id == "mcp.list") {
            if (!acceptsType(document, data, "array")) return false
            val item = arrayItemSchema(document, data) ?: return false
            if (!schemaHasProperties(document, item, setOf("name", "status"))) return false
            val status = schemaProperty(document, item, "status") ?: return false
            return acceptsType(document, status, "object") || acceptsType(document, status, "string")
        }
        if (!acceptsType(document, data, "object")) return false
        val resources = schemaProperty(document, data, "resources") ?: return false
        if (!acceptsType(document, resources, "array")) return false
        val resource = arrayItemSchema(document, resources) ?: return false
        if (!schemaHasProperties(document, resource, setOf("name", "uri"))) return false
        // Older supported servers may omit templates; when declared, validate their shape.
        val templates = schemaProperty(document, data, "templates") ?: return true
        if (!acceptsType(document, templates, "array")) return false
        val template = arrayItemSchema(document, templates) ?: return false
        return schemaHasProperties(document, template, setOf("name", "uriTemplate"))
    }

    private fun probeContract(url: String, password: String): Set<String> {
        val request = Request.Builder().url("$url/openapi.json")
            .header("Authorization", Credentials.basic("opencode", password)).build()
        val limit = 8L * 1024 * 1024
        val document = healthClient.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
            .newCall(request).execute().use { response ->
                check(response.isSuccessful) { "OpenCode 未提供可验证的 v2 协议定义（HTTP ${response.code}）。" }
                val bytes = response.peekBody(limit + 1).bytes()
                check(bytes.size.toLong() <= limit) { "OpenCode 协议定义超出读取上限。" }
                JSONObject(String(bytes, Charsets.UTF_8))
            }
        val paths = document.getJSONObject("paths")
        val supported = contract.filter { op ->
            val endpoint = paths.optJSONObject(op.path)?.optJSONObject(op.method)
            endpoint != null && endpoint.optString("operationId") == op.id &&
                supportsPayload(document, op, endpoint) && supportsResponse(document, op, endpoint)
        }.map { it.id }.toSet()
        val missing = contract.filter { it.required && it.id !in supported }.map { it.id }
        check(missing.isEmpty()) { "OpenCode v2 协议不兼容：${missing.joinToString(", ")}。" }
        return supported
    }

    // This is not a data class: the short-lived server secret must never
    // appear in a generated toString() or ordinary diagnostic log.
    class TerminalTarget internal constructor(
        val runtime: RuntimeEnvironment, val executable: String, val serverUrl: String,
        val environment: Map<String, String>
    )

    private class Binding(val runtime: RuntimeEnvironmentIdentity, val componentVersion: String?,
        val executable: String, val connection: Connection, val handle: RuntimeExecutionHandle,
        val terminal: TerminalTarget, val serverVersion: String, val ownerRecord: String? = null) {
        val host get() = connection.host
        @Volatile var retiring = false
    }
    private val bindings = java.util.concurrent.ConcurrentHashMap<String, Binding>()
    // Retain identity if startup fails after admission; never silently retry through Go.
    private class PendingOwner(val runtime: RuntimeEnvironment.Termux, val host: RustLocalBridge.Session, val record: String)
    private var pendingOwner: PendingOwner? = null

    /** Validate the authenticated v2 identity, not just an arbitrary HTTP 200.
     * Do not log response bodies, headers or the private endpoint credential. */
    private fun probeVersion(url: String, password: String, onRejected: (String) -> Unit = {}): String? {
        val request = Request.Builder().url("$url/api/info")
            .header("Authorization", Credentials.basic("opencode", password)).build()
        return try {
            healthClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    onRejected("原生 /api/info 返回 HTTP ${response.code}")
                    return null
                }
                val info = JSONObject(response.peekBody(64 * 1024L).string())
                val version = info.opt("version") as? String
                if (version == null || !version.matches(Regex("2\\.[0-9]+\\.[0-9]+(?:[-+][A-Za-z0-9.+-]+)?"))) {
                    onRejected("原生 /api/info 未返回受支持的 2.x 版本")
                    return null
                }
                val missing = buildList {
                    if (info.optLong("pid", 0) <= 0) add("pid")
                    if (info.optJSONArray("urls") == null) add("urls")
                    if (info.optJSONObject("paths") == null) add("paths")
                }
                if (missing.isNotEmpty()) {
                    onRejected("原生 /api/info 缺少兼容字段：${missing.joinToString()}")
                    null
                } else version
            }
        } catch (failure: IOException) {
            onRejected("原生 /api/info 连接失败：${failure.javaClass.simpleName}")
            null
        } catch (_: JSONException) {
            onRejected("原生 /api/info 返回非预期 JSON")
            null
        }
    }

    fun managesLocal(context: Context): Boolean {
        if (!LocalServerManager.rustHostAvailable(context)) return false
        if (bindings.values.any { LocalServerManager.ownsRustHostProcess(it.host) && it.handle.process.isAlive }) return true
        val runtime = RuntimeEnvironments.current(context)
        return RuntimeEnvironments.independentDistro(runtime)?.libc == RuntimeLibc.GLIBC ||
            (runtime is RuntimeEnvironment.Termux && TermuxStdioBackends.rustPackaged(context))
    }

    fun isAgentEnabled(context: Context): Boolean =
        !AgentPreferences.hasChosenSync(context) || AgentKind.OPENCODE in AgentPreferences.enabledSync(context)

    private fun selected(context: Context, runtimeId: String? = null): RuntimeEnvironment {
        check(LocalServerManager.rustHostAvailable(context)) { "Independent OpenCode is unavailable for this connection" }
        check(isAgentEnabled(context)) { "OpenCode is disabled in Agent settings" }
        val selected = if (runtimeId == null) RuntimeEnvironments.current(context)
            else checkNotNull(RuntimeEnvironments.byId(context, runtimeId)) { "OpenCode 会话所属的环境不可用：$runtimeId" }
        // The local client now always uses Rust. Do not gate its owned server
        // on the legacy stdio preference for unrelated terminal processes.
        val runtime = if (selected is RuntimeEnvironment.Termux)
            RuntimeEnvironment.Termux(context.applicationContext, rust = true)
        else RuntimeEnvironments.openCodeExecution(context, selected)
        check(runtime.isInstalled && runtime.supportsStdio) {
            "OpenCode 需要兼容的运行环境及 Rust 执行器。"
        }
        check(runtime is RuntimeEnvironment.Termux || runtime is RuntimeEnvironment.IndependentLinux)
        return runtime
    }

    private fun environment(runtime: RuntimeEnvironment): Map<String, String> =
        mapOf("PATH" to (runtime.processEnvironmentDefaults()["PATH"].orEmpty() +
            ":${runtime.homePath}/.opencode/bin:${runtime.homePath}/.local/bin:${runtime.homePath}/.bun/bin:${runtime.homePath}/.npm-global/bin"))

    private fun componentVersion(context: Context, runtime: RuntimeEnvironment): String? = when (runtime) {
        is RuntimeEnvironment.Termux -> SharedTools.readInstalledCliVersion(java.io.File(runtime.homePath), "opencode")
        is RuntimeEnvironment.IndependentLinux -> SharedTools.readInstalledCliVersion(
            java.io.File(LinuxEnvironmentManager.rootfs(context, runtime.distro), "root"), "opencode"
        )
        else -> null
    }

    /** Resolve the OpenCode CLI actually installed in Termux without runtime store overrides. */
    private fun resolveTermux(runtime: RuntimeEnvironment.Termux, @Suppress("UNUSED_PARAMETER") managedVersion: String?): String? {
        val prefs = ai.antigem.data.preferences.AuthPreferences.getInstance(runtime.context)
        val custom = prefs.getOpenCodeBinaryPathSync().trim()
        val explicit = custom.isNotEmpty() && custom != prefs.getDefaultOpenCodeBinaryPath()
        if (!explicit) RuntimeEnvironments.resolveManagedCli(runtime, "opencode")?.let { return it }
        val candidate = if (explicit) custom.replaceFirst(Regex("^~/"), "${runtime.homePath}/") else "opencode"
        return runCatching { runtime.resolveExecutable(candidate, runtime.homePath, environment(runtime)) }.getOrNull()
    }

    private fun resolve(runtime: RuntimeEnvironment, managedVersion: String?): String? {
        if (runtime is RuntimeEnvironment.Termux) return resolveTermux(runtime, managedVersion)
        check(runtime is RuntimeEnvironment.IndependentLinux)
        return try {
            RuntimeEnvironments.resolveManagedCli(runtime, "opencode") ?:
                runtime.resolveExecutable("opencode", runtime.homePath, environment(runtime))
        } catch (_: IOException) { null }
    }

    /** Same per-guest Go-format files, now owned by the authenticated Rust host.
     * Hold the runtime selection lock and guest lease across persistence and reload. */
    private fun configLocked(context: Context, runtime: RuntimeEnvironment,
        host: RustLocalBridge.Session, action: String, id: String = "", value: JSONObject? = null,
        ownerRecord: String? = null): JSONObject {
        check("opencode-config-v1" in host.capabilities) { "Rust host lacks OpenCode config support" }
        val body = JSONObject().put("action", action).put("id", id).put("value", value ?: JSONObject.NULL)
        fun request(): JSONObject =
            if (action != "models.fetch") host.call("/api/local/opencode/config", body)
            else {
                val request = Request.Builder().url(host.baseUrl + "/api/local/opencode/config")
                    .header(host.authHeaderName, "1")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                healthClient.newBuilder().readTimeout(60, TimeUnit.SECONDS).callTimeout(60, TimeUnit.SECONDS)
                    .build().newCall(request).execute().use { response ->
                        val result = JSONObject(response.body?.string().orEmpty())
                        check(response.isSuccessful && result.optBoolean("success")) {
                            result.optString("error").ifBlank { "OpenCode 模型探测失败" }
                        }
                        result
                    }
            }
        return when (runtime) {
            is RuntimeEnvironment.IndependentLinux -> LinuxEnvironmentLease.use(context, runtime.distro).use {
                body.put("distro", runtime.distro.container)
                request()
            }
            is RuntimeEnvironment.Termux -> {
                check("opencode-termux-config-v1" in host.capabilities) { "Rust host lacks Termux OpenCode config support" }
                val home = java.io.File(runtime.homePath).canonicalFile
                check(home == java.io.File(context.filesDir.canonicalFile, "home") && home.isDirectory)
                val stat = android.system.Os.stat(home.absolutePath)
                val identity = java.lang.Long.toUnsignedString(stat.st_dev) + ":" + java.lang.Long.toUnsignedString(stat.st_ino)
                body.put("runtime", "termux").put("home_identity", identity)
                ownerRecord?.let {
                    require(it.matches(Regex("[0-9a-f]{32}")))
                    body.put("owner_record", it)
                }
                request()
            }
            else -> error("Unsupported OpenCode configuration runtime")
        }
    }

    suspend fun config(context: Context, action: String, id: String = "", value: JSONObject? = null,
        runtimeId: String? = null): JSONObject =
        withContext(Dispatchers.IO) {
            val runtime = selected(context, runtimeId)
            lockFor(runtime.id).withLock {
                val host = LocalServerManager.ensureRustHost(context)
                if (runtime is RuntimeEnvironment.Termux) {
                    check("opencode-termux-owner-v2" in host.capabilities)
                    // A configuration request may be the first caller after
                    // host retirement; retire the old service before touching HOME.
                    bindings[runtime.id]?.takeIf {
                        it.runtime == runtime.identity &&
                            (it.host != host || !it.handle.process.isAlive)
                    }?.let { stopLocked(runtime.id) }
                    recoverPendingOwner(context, host)
                }
                val record = bindings[runtime.id]?.takeIf { it.host == host }?.ownerRecord
                val result = configLocked(context, runtime, host, action, id, value, record)
                if (action !in setOf("providers.list", "mcp.list", "models.fetch")) {
                    val binding = bindings[runtime.id]?.takeIf { it.host == host &&
                        it.host.isAlive && it.handle.process.isAlive }
                    if (binding != null) {
                        try {
                            val request = Request.Builder()
                                .url(host.baseUrl + "/api/opencode/x/location/reload")
                                .header(host.authHeaderName, "1")
                                .header("X-Agclio-OpenCode-Generation", binding.connection.generation)
                                .post("{}".toRequestBody("application/json".toMediaType())).build()
                            healthClient.newBuilder().callTimeout(15, TimeUnit.SECONDS).build()
                                .newCall(request).execute().use { check(it.isSuccessful) }
                        } catch (failure: Exception) {
                            throw IOException("配置已保存，但 OpenCode 尚未重新加载；请重启 OpenCode 后检查。", failure)
                        }
                    }
                }
                result
            }
        }

    private fun proxyReady(connection: Connection, version: String): Boolean = try {
        val host = connection.host
        LocalServerManager.isCurrentRustHost(host) &&
            host.call("/api/opencode/status", timeoutSeconds = 3,
                headers = mapOf("X-Agclio-OpenCode-Generation" to connection.generation))
                .let { it.optBoolean("running") && it.optString("version") == version } &&
            LocalServerManager.isCurrentRustHost(host)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    /** Inspect the current binding without starting or replacing a process. */
    suspend fun activeConnection(context: Context, runtimeId: String? = null): Connection? = withContext(Dispatchers.IO) {
        val id = runtimeId ?: RuntimeEnvironments.current(context).id
        bindings[id]?.takeIf { !it.retiring && isAgentEnabled(context) && LocalServerManager.ownsRustHostProcess(it.host) &&
            it.handle.process.isAlive }?.connection
    }

    fun activeConnections(context: Context): List<Connection> =
        if (!isAgentEnabled(context)) emptyList() else bindings.values.mapNotNull {
            it.takeIf { binding -> !binding.retiring && LocalServerManager.ownsRustHostProcess(binding.host) &&
                binding.handle.process.isAlive }?.connection
        }

    /** Native PTY socket tickets are single-use and scoped to the current process/location.
     * HTTP remains on the authenticated Rust relay; WebSocket uses its exact private loopback
     * endpoint because the HTTP relay deliberately strips Upgrade headers. No password export. */
    suspend fun nativePtySocketRequest(context: Context, connection: Connection, id: String,
        directory: String, ticket: String): Request = withContext(Dispatchers.IO) {
        require(id.matches(Regex("pty_[A-Za-z0-9_-]{1,124}")))
        require(directory.startsWith("/") && '\u0000' !in directory)
        require(ticket.isNotBlank() && ticket.length <= 4096 && ticket.none(Char::isISOControl))
        check(connection.operations.containsAll(nativePtySocketOperations)) { "OpenCode native PTY socket unsupported" }
        lockFor(connection.runtimeId).withLock {
            val binding = bindings[connection.runtimeId] ?: error("OpenCode server stopped")
            check(binding.connection == connection && binding.host.isAlive && binding.handle.process.isAlive &&
                managesLocal(context) && isAgentEnabled(context) &&
                LocalServerManager.ownsRustHostProcess(binding.host)) { "OpenCode runtime changed" }
            val endpoint = binding.terminal.serverUrl.toHttpUrl()
            check(endpoint.host == "127.0.0.1" && endpoint.scheme == "http")
            val url = endpoint.newBuilder().addPathSegments("api/pty").addPathSegment(id)
                .addPathSegment("connect").addQueryParameter("location[directory]", directory)
                .addQueryParameter("ticket", ticket).build()
            Request.Builder().url(url).build()
        }
    }

    private fun recoverPendingOwner(context: Context, currentHost: RustLocalBridge.Session? = null) {
        val pending = pendingOwner ?: return
        val receipt = RustTerminalRuntime.inspectStdio(context, pending.record)
        check(receipt != null && receipt.confirmsCleanup(pending.record, receipt.exitCode, stdio = true)) {
            "OpenCode 上一次执行的清理尚未确认；请勿切换到旧服务。"
        }
        val host = currentHost ?: pending.host
        check(LocalServerManager.isCurrentRustHost(host)) {
            "OpenCode 所有权恢复需要重启 Rust Host 后重新进入。"
        }
        check("opencode-termux-owner-v2" in host.capabilities)
        configLocked(context, pending.runtime, host, "owner.release", ownerRecord = pending.record)
        pendingOwner = null
    }

    private fun stopLocked(runtimeId: String) {
        val binding = bindings[runtimeId] ?: return
        binding.retiring = true
        val termux = binding.terminal.runtime as? RuntimeEnvironment.Termux
        if (termux != null && binding.ownerRecord != null) {
            pendingOwner = PendingOwner(termux, binding.host, binding.ownerRecord)
        }
        runCatching { binding.host.clearOpenCodeEndpoint(binding.connection.generation) }
        binding.handle.terminateTree()
        check(binding.handle.process.waitFor(6, TimeUnit.SECONDS)) { "OpenCode process exit was not confirmed" }
        bindings.remove(runtimeId, binding)
        if (termux != null && binding.ownerRecord != null && LocalServerManager.ownsRustHostProcess(binding.host)) {
            runCatching { recoverPendingOwner(termux.context) }
                .onFailure { android.util.Log.w("RustOpenCodeRuntime", "Termux OpenCode owner cleanup deferred", it) }
        }
    }

    suspend fun stopIfDisabled(context: Context) = withContext(Dispatchers.IO) {
        bindings.keys.toList().forEach { id ->
            lockFor(id).withLock { if (!isAgentEnabled(context)) stopLocked(id) }
        }
    }

    /** Independent, non-blocking cleanup scoped strictly to the previous runtime. */
    internal suspend fun onRuntimeChanged(previousRuntime: RuntimeEnvironmentIdentity? = null) = withContext(Dispatchers.IO) {
        runCatching {
            val ids = previousRuntime?.id?.let(::listOf) ?: bindings.keys.toList()
            ids.forEach { id ->
                lockFor(id).withLock {
                    if (ai.antigem.data.preferences.AuthPreferences.currentRemoteMode) stopLocked(id)
                }
            }
        }.onFailure {
            android.util.Log.w("RustOpenCodeRuntime", "OpenCode cleanup after runtime switch failed", it)
        }
    }

    suspend fun status(context: Context): Status = withContext(Dispatchers.IO) {
        val id = RuntimeEnvironments.current(context).id
        run {
            val binding = bindings[id]?.takeIf {
                LocalServerManager.ownsRustHostProcess(it.host) && it.handle.process.isAlive && isAgentEnabled(context)
            }
            val runtime = binding?.terminal?.runtime ?: selected(context)
            val version = if (binding != null) binding.componentVersion else componentVersion(context, runtime)
            val binary = binding?.executable ?: resolve(runtime, version)
            val running = binding != null
            val reported = if (binding != null) probeVersion(binding.terminal.serverUrl,
                checkNotNull(binding.terminal.environment["OPENCODE_PASSWORD"])) else null
            val healthy = running && reported != null && reported == binding?.serverVersion
            Status(binary != null, healthy, binary,
                reported ?: version.takeIf {
                    binary != null && (binding != null ||
                        RuntimeEnvironments.resolveManagedCli(runtime, "opencode") == binary)
                },
                when {
                    binary == null -> if (version != null) "已选 OpenCode 版本与当前运行环境不兼容。" else "请先安装 OpenCode CLI。"
                    running && !healthy -> "OpenCode 进程仍在运行，但原生 v2 服务未通过认证健康检查。"
                    else -> null
                })
        }
    }

    /** The TUI must join the same server, not discover or spawn a second one. */
    suspend fun terminalTarget(context: Context, runtimeId: String? = null, expectedGeneration: String? = null): TerminalTarget =
        withContext(Dispatchers.IO) {
        val connection = if (expectedGeneration != null) {
            checkNotNull(activeConnection(context, runtimeId)) { "OpenCode 服务已停止，请重试。" }
        } else bind(context, restart = false, runtimeId = runtimeId)
        check(expectedGeneration == null || connection.generation == expectedGeneration) { "OpenCode 服务已重启，请重新确认交接。" }
        lockFor(connection.runtimeId).withLock {
            val binding = bindings[connection.runtimeId] ?: error("OpenCode 服务已停止，请重试。")
            check(binding.connection == connection && binding.handle.process.isAlive &&
                LocalServerManager.isCurrentRustHost(binding.host)) {
                "OpenCode 服务实例已切换，请重试。"
            }
            binding.terminal
        }
    }

    suspend fun session(context: Context, restart: Boolean = false): Connection =
        bind(context, restart, runtimeId = null)

    suspend fun bindForNewSession(context: Context): Connection =
        bind(context, restart = false, runtimeId = null)

    suspend fun bindForRuntime(context: Context, runtimeId: String): Connection =
        bind(context, restart = false, runtimeId = runtimeId)

    private suspend fun bind(context: Context, restart: Boolean, runtimeId: String?): Connection = withContext(Dispatchers.IO) {
        val id = runtimeId ?: RuntimeEnvironments.current(context).id
        lockFor(id).withLock {
            val app = context.applicationContext
            check(isAgentEnabled(app) && LocalServerManager.rustHostAvailable(app))
            bindings[id]?.let {
                if (!restart && !it.retiring && it.handle.process.isAlive &&
                    LocalServerManager.ownsRustHostProcess(it.host)) {
                    if (proxyReady(it.connection, it.serverVersion) && it.handle.process.isAlive) {
                        return@withLock it.connection
                    }
                    val password = checkNotNull(it.terminal.environment["OPENCODE_PASSWORD"])
                    if (probeVersion(it.terminal.serverUrl, password) == it.serverVersion &&
                        it.handle.process.isAlive && LocalServerManager.isCurrentRustHost(it.host)) {
                        // Repair only this generation while holding its runtime lock.
                        val port = it.terminal.serverUrl.toHttpUrl().port
                        it.host.publishOpenCodeEndpoint(port, password, it.connection.generation)
                        check(proxyReady(it.connection, it.serverVersion) && it.handle.process.isAlive) {
                            "OpenCode is running but its Rust proxy endpoint is unavailable"
                        }
                        return@withLock it.connection
                    }
                }
            }
            val runtime = selected(app, id)
            RuntimeEnvironments.withUse(runtime) {
                val selectedVersion = componentVersion(app, runtime)
                val executable = resolve(runtime, selectedVersion) ?: error(if (selectedVersion != null)
                    "已选 OpenCode 版本与当前运行环境不兼容；请检查组件和运行环境。" else "请先安装 OpenCode CLI。")
                val version = SharedTools.versionForResolvedCli(runtime, "opencode", executable)
                stopLocked(id)
                val host = LocalServerManager.ensureRustHost(app)
                if (runtime is RuntimeEnvironment.Termux) {
                    recoverPendingOwner(app, host)
                    check("opencode-termux-owner-v2" in host.capabilities) { "Rust Host 需要更新 OpenCode 所有权协议。" }
                } else {
                    configLocked(app, runtime as RuntimeEnvironment.IndependentLinux, host, "prepare")
                }
                val configPath = "${runtime.homePath}/.antigem_bridge/opencode/opencode.json"
                check("opencode-proxy" in host.capabilities) { "Rust host lacks OpenCode proxy support" }
                val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
                val password = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
                val env = environment(runtime) + mapOf(
                    // OpenCode v2's official variable; retain the documented old alias
                    // for already installed v2 builds.
                    "OPENCODE_PASSWORD" to password,
                    "OPENCODE_SERVER_PASSWORD" to password,
                    "OPENCODE_DISABLE_AUTOUPDATE" to "1",
                    "OPENCODE_CONFIG" to configPath
                )
                val argv = listOf(executable, "serve", "--hostname", "127.0.0.1", "--port", port.toString())
                val owner = RuntimeExecutionOwner(RuntimeExecutionRole.OPENCODE_SERVER, RuntimeExecutionAgent.OPENCODE)
                val record = if (runtime is RuntimeEnvironment.Termux) RustTerminalRuntime.newId() else null
                val handle = if (runtime is RuntimeEnvironment.Termux && record != null) {
                    val launch = runtime.buildLaunchPlan(RuntimeLaunchRequest(argv, runtime.homePath, env))
                    val launchArgs = listOf(launch.executable) + launch.args.drop(1)
                    val launchEnv = launch.environment.associate { it.substringBefore('=') to it.substringAfter('=') }
                    try {
                        RuntimeExecutions.start(recordId = record, runtimeId = runtime.id, owner = owner) {
                            RustProcessRuntime.startTermuxOwned(app, launchArgs, java.io.File(launch.cwd), launchEnv,
                                redirectErrorStream = true, recordId = record, beforeLaunch = {
                                    pendingOwner = PendingOwner(runtime, host, record)
                                    configLocked(app, runtime, host, "owner.acquire", ownerRecord = record)
                                })
                        }
                    } catch (failure: Exception) {
                        // start() can fail before returning a handle. Its supervisor
                        // already closed the startup stream; release only on receipt.
                        if (pendingOwner?.record == record) runCatching { recoverPendingOwner(app, host) }
                        throw failure
                    }
                } else runtime.start(RuntimeLaunchRequest(argv, runtime.homePath, env,
                    redirectErrorStream = true, owner = owner))
                val generation = java.util.UUID.randomUUID().toString()
                try {
                    handle.process.outputStream.close()
                    // CLI output can contain the listener password or provider data.
                    // Drain it without persisting or displaying unredacted text.
                    Thread({
                        runCatching { handle.process.inputStream.use { input ->
                            val buffer = ByteArray(4096)
                            while (input.read(buffer) >= 0) Unit
                        } }
                    }, "opencode-stdio-drain").apply { isDaemon = true }.start()
                    val deadline = SystemClock.elapsedRealtime() + 45_000
                    var serverVersion: String? = null
                    var readinessFailure = "尚未收到原生服务响应"
                    while (SystemClock.elapsedRealtime() < deadline && handle.process.isAlive && host.isAlive &&
                        LocalServerManager.isCurrentRustHost(host) && isAgentEnabled(app)) {
                        serverVersion = probeVersion("http://127.0.0.1:$port", password) { readinessFailure = it }
                        if (serverVersion != null) break
                        delay(300)
                    }
                    check(serverVersion != null && handle.process.isAlive && host.isAlive && isAgentEnabled(app) &&
                        LocalServerManager.isCurrentRustHost(host)) {
                        val reason = when {
                            !handle.process.isAlive -> "CLI 已退出（exit=${runCatching { handle.process.exitValue() }.getOrNull() ?: "unknown"}）"
                            !host.isAlive || !LocalServerManager.isCurrentRustHost(host) -> "Rust Host 已退出或切换"
                            !isAgentEnabled(app) -> "OpenCode 已停用"
                            else -> "等待原生服务超时"
                        }
                        "OpenCode 启动失败：$reason；$readinessFailure。"
                    }
                    val operations = probeContract("http://127.0.0.1:$port", password)
                    check(handle.process.isAlive && host.isAlive && isAgentEnabled(app) &&
                        LocalServerManager.isCurrentRustHost(host)) {
                        "OpenCode 协议检查期间宿主或服务已退出。"
                    }
                    val connection = Connection(host, generation, operations, runtime.id)
                    host.publishOpenCodeEndpoint(port, password, connection.generation)
                    check(proxyReady(connection, serverVersion) && handle.process.isAlive) {
                        "OpenCode proxy endpoint did not pass authenticated readiness"
                    }
                    val terminal = TerminalTarget(runtime, executable, "http://127.0.0.1:$port",
                        mapOf("OPENCODE_PASSWORD" to password, "OPENCODE_SERVER_PASSWORD" to password))
                    val binding = Binding(runtime.identity, version, executable, connection, handle, terminal, checkNotNull(serverVersion), record)
                    bindings[id] = binding
                    if (runtime is RuntimeEnvironment.Termux) pendingOwner = null
                    scope.launch {
                        try {
                            while (handle.process.isAlive && isAgentEnabled(app) &&
                                LocalServerManager.ownsRustHostProcess(host)) delay(1_000)
                        } finally {
                            lockFor(id).withLock {
                                if (bindings[id] === binding) runCatching { stopLocked(id) }
                            }
                        }
                    }
                    connection
                } catch (failure: Exception) {
                    runCatching { host.clearOpenCodeEndpoint(generation) }
                    runCatching { handle.terminateTree() }
                    if (record != null && runtime is RuntimeEnvironment.Termux) {
                        runCatching {
                            if (handle.process.waitFor(6, TimeUnit.SECONDS)) recoverPendingOwner(app)
                        }.onFailure { android.util.Log.w("RustOpenCodeRuntime", "OpenCode cleanup not confirmed") }
                    }
                    throw failure
                }
            }
        }
    }
}
