package com.agclio.data.remote

import android.content.Context
import com.agclio.data.appfunctions.AppFunctionsController
import com.agclio.data.automation.AndroidAutomation
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.json.JSONArray
import org.json.JSONObject

/**
 * Extended tool registry, HTTP wire helpers, dispatcher, config snippet builder, and FGS lifecycle hook
 * for [ExternalMcpGateway] (Android Automation read/act + Android 16/17 AppFunctions).
 */
object ExternalMcpExtensions {
    /** Registered by `:app` to start/stop the dedicated `ExternalMcpHostService` when LAN hosting toggles. */
    @Volatile
    var hostServiceController: ((Context, Boolean) -> Unit)? = null

    private val phoneReadToolNames = setOf(
        "android_get_ui_tree",
        "android_screenshot",
        "android_get_status",
        "android_list_apps",
        "android_wait_for"
    )

    internal fun appendBuiltInTools(
        builder: JsonArrayBuilder,
        snapshot: ExternalMcpGateway.State,
        hasBridge: Boolean,
        maxSessionLimit: Int,
        maxWaitSeconds: Int
    ) {
        builder.addTool("agclio_status", "Check local MCP gateway status, ready agents count, and active running sessions count.")

        if (snapshot.allowReadSessions && hasBridge) {
            builder.addTool("agclio_list_agents", "List available coding agents on the phone with readiness status and default flag.")
            builder.addTool(
                name = "agclio_list_sessions",
                description = "List recent Agclio agent conversations.",
                properties = {
                    putJsonObject("limit") {
                        put("type", "integer")
                        put("description", "Maximum number of sessions to return (1-50, default 10).")
                        put("minimum", 1); put("maximum", maxSessionLimit)
                    }
                }
            )
            builder.addTool(
                name = "agclio_get_session",
                description = "Get a session's current execution status, latest assistant reply, and any pending approval/input prompt.",
                properties = {
                    putJsonObject("session_id") { put("type", "string"); put("description", "Target conversation/session ID.") }
                    putJsonObject("agent") { put("type", "string"); put("description", "Disambiguate the session provider.") }
                    putJsonObject("request_id") { put("type", "string"); put("description", "Poll this exact external run receipt.") }
                }
            )
        }

        if (snapshot.allowDriveAgent && hasBridge) {
            builder.addTool(
                name = "agclio_run_agent",
                description = "Send a prompt to an Agclio agent on the phone (starts a new chat or continues an existing session).",
                properties = {
                    putJsonObject("prompt") { put("type", "string"); put("description", "Instruction or question to send to the agent.") }
                    putJsonObject("agent") { put("type", "string"); put("description", "Optional enabled agent ID.") }
                    putJsonObject("session_id") { put("type", "string"); put("description", "Optional existing session ID to continue.") }
                    putJsonObject("request_id") { put("type", "string"); put("description", "Stable unique request ID for safe retry.") }
                    putJsonObject("target") { put("type", "string"); put("description", "Native provider target for new ACP sessions.") }
                    putJsonObject("wait_seconds") {
                        put("type", "integer"); put("minimum", 0); put("maximum", maxWaitSeconds)
                        put("description", "Bounded wait in seconds (0-25, default 10).")
                    }
                },
                required = listOf("prompt"),
                readOnlyHint = false,
                openWorldHint = true
            )
            builder.addTool(
                name = "agclio_stop_session",
                description = "Stop or cancel an actively running Agclio agent session.",
                properties = {
                    putJsonObject("session_id") { put("type", "string"); put("description", "Active session ID to stop.") }
                    putJsonObject("agent") { put("type", "string"); put("description", "Disambiguate the session provider.") }
                    putJsonObject("turn_id") { put("type", "string"); put("description", "Expected current native turn ID.") }
                },
                required = listOf("session_id"),
                readOnlyHint = false,
                idempotentHint = false
            )
        }

        snapshot.checks.forEach { builder.addTool(it.tool, it.description) }
        appendExtendedTools(builder, snapshot.allowPhoneRead, snapshot.allowPhoneAct, snapshot.allowAppFunctions)
    }

    private fun JsonArrayBuilder.addTool(
        name: String,
        description: String,
        properties: JsonObjectBuilder.() -> Unit = {},
        required: List<String> = emptyList(),
        readOnlyHint: Boolean = true,
        idempotentHint: Boolean = false,
        openWorldHint: Boolean = false
    ) = addJsonObject {
        put("name", name); put("description", description)
        putJsonObject("inputSchema") {
            put("type", "object"); putJsonObject("properties", properties)
            if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
            put("additionalProperties", false)
        }
        putJsonObject("annotations") {
            put("readOnlyHint", readOnlyHint)
            if (!readOnlyHint) put("destructiveHint", false)
            if (idempotentHint) put("idempotentHint", true)
            if (openWorldHint) put("openWorldHint", true)
        }
    }

    internal fun appendExtendedTools(
        builder: JsonArrayBuilder,
        allowPhoneRead: Boolean,
        allowPhoneAct: Boolean,
        allowAppFunctions: Boolean
    ) {
        if (allowPhoneRead || allowPhoneAct) {
            val allPhoneTools = AndroidAutomation.tools()
            for (i in 0 until allPhoneTools.length()) {
                val obj = allPhoneTools.optJSONObject(i) ?: continue
                val name = obj.optString("name")
                val isRead = name in phoneReadToolNames
                if ((isRead && allowPhoneRead) || (!isRead && allowPhoneAct)) {
                    builder.add(orgJsonToKotlinx(obj))
                }
            }
        }
        if (allowAppFunctions) {
            val afTools = AppFunctionsController.tools()
            for (i in 0 until afTools.length()) {
                val obj = afTools.optJSONObject(i) ?: continue
                builder.add(orgJsonToKotlinx(obj))
            }
        }
    }

    internal fun isExtendedToolEnabled(
        toolName: String,
        state: ExternalMcpGateway.State
    ): Boolean = when {
        toolName == "app_functions_list" || toolName == "app_functions_execute" -> state.allowAppFunctions
        toolName in phoneReadToolNames -> state.allowPhoneRead
        toolName.startsWith("android_") -> state.allowPhoneAct
        else -> false
    }

    internal fun callExtendedTool(
        context: Context,
        toolName: String,
        args: JsonObject
    ): Pair<String, Boolean> {
        val orgArgs = kotlinxToOrgJsonObject(args)
        val raw = runBlocking(Dispatchers.IO) {
            when {
                toolName == "app_functions_list" || toolName == "app_functions_execute" ->
                    AppFunctionsController.call(context, toolName, orgArgs)
                else ->
                    AndroidAutomation.call(context, toolName, orgArgs)
            }
        }
        val isError = raw.optBoolean("isError", false)
        val content = raw.optJSONArray("content")
        val text = if (content != null && content.length() > 0) {
            buildString {
                for (i in 0 until content.length()) {
                    val part = content.optJSONObject(i) ?: continue
                    val chunk = part.optString("text")
                    if (chunk.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(chunk)
                    }
                }
            }.ifEmpty { raw.toString() }
        } else {
            raw.toString()
        }
        return text to isError
    }

    internal fun readExact(input: InputStream, size: Int, withinDeadline: () -> Boolean): ByteArray {
        val bytes = ByteArray(size)
        var offset = 0
        while (offset < size) {
            require(withinDeadline())
            val read = input.read(bytes, offset, size - offset)
            require(read > 0)
            offset += read
        }
        return bytes
    }

    internal fun readChunkedBody(
        input: InputStream,
        maxBodyBytes: Int,
        readLine: () -> String,
        withinDeadline: () -> Boolean
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine().substringBefore(';').trim()
            val chunkSize = sizeLine.toIntOrNull(16) ?: throw IllegalArgumentException("Invalid chunk size")
            require(chunkSize >= 0)
            if (chunkSize == 0) {
                while (readLine().isNotEmpty()) Unit
                break
            }
            if (out.size() + chunkSize > maxBodyBytes) return null
            out.write(readExact(input, chunkSize, withinDeadline))
            require(withinDeadline() && input.read() == 13 && input.read() == 10)
        }
        return out.toByteArray()
    }

    internal fun respond(
        client: Socket,
        code: Int,
        body: String = "",
        sessionId: String? = null,
        retryAfterSeconds: Int? = null
    ) {
        val data = body.toByteArray()
        val reason = when (code) {
            200 -> "OK"; 202 -> "Accepted"; 204 -> "No Content"; 400 -> "Bad Request"
            401 -> "Unauthorized"; 403 -> "Forbidden"; 405 -> "Method Not Allowed"
            411 -> "Length Required"; 413 -> "Payload Too Large"; 415 -> "Unsupported Media Type"
            429 -> "Too Many Requests"; else -> "Error"
        }
        val head = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            if (code == 401) append("WWW-Authenticate: Bearer\r\n")
            if (code == 405) append("Allow: POST, DELETE\r\n")
            if (code == 429 && retryAfterSeconds != null) append("Retry-After: $retryAfterSeconds\r\n")
            if (!sessionId.isNullOrEmpty() && code < 400) append("Mcp-Session-Id: $sessionId\r\n")
            append("Cache-Control: no-store\r\nConnection: close\r\n")
            if (data.isNotEmpty()) append("Content-Type: application/json\r\n")
            append("Content-Length: ${data.size}\r\n\r\n")
        }
        client.getOutputStream().apply {
            write(head.toByteArray())
            if (data.isNotEmpty()) write(data)
            flush()
        }
    }

    /** Builds a ready-to-paste MCP client configuration JSON snippet. */
    fun buildConfigSnippet(url: String, authorizationHeader: String): String = buildJsonObject {
        putJsonObject("mcpServers") {
            putJsonObject("agclio-phone") {
                put("type", "http")
                put("url", url)
                putJsonObject("headers") {
                    put("Authorization", authorizationHeader)
                }
            }
        }
    }.toString()

    internal fun orgJsonToKotlinx(value: Any?): JsonElement = when (value) {
        null, JSONObject.NULL -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is JSONObject -> {
            val map = LinkedHashMap<String, JsonElement>()
            val keys = value.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = orgJsonToKotlinx(value.opt(k))
            }
            JsonObject(map)
        }
        is JSONArray -> {
            val list = ArrayList<JsonElement>(value.length())
            for (i in 0 until value.length()) {
                list.add(orgJsonToKotlinx(value.opt(i)))
            }
            JsonArray(list)
        }
        else -> JsonPrimitive(value.toString())
    }

    internal fun kotlinxToOrgJsonObject(obj: JsonObject): JSONObject {
        val out = JSONObject()
        for ((k, v) in obj) {
            out.put(k, kotlinxToOrgValue(v))
        }
        return out
    }

    private fun kotlinxToOrgValue(el: JsonElement): Any = when (el) {
        JsonNull -> JSONObject.NULL
        is JsonPrimitive -> when {
            el.isString -> el.content
            el.content == "true" -> true
            el.content == "false" -> false
            else -> el.content.toLongOrNull() ?: el.content.toDoubleOrNull() ?: el.content
        }
        is JsonObject -> kotlinxToOrgJsonObject(el)
        is JsonArray -> JSONArray().apply { el.forEach { put(kotlinxToOrgValue(it)) } }
    }
}
