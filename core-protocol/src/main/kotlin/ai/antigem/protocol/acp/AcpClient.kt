package ai.antigem.protocol.acp

import java.io.Closeable
import java.io.IOException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** ACP v1 operations. Keep the full negotiated and session payloads available to the caller. */
class AcpClient private constructor(
    private val connection: AcpConnection,
    val initialization: JsonObject,
) : Closeable {
    val hasInFlightRequests: Boolean get() = connection.hasInFlightRequests

    val isOpen: Boolean get() = connection.isOpen

    fun pendingRequestScope(id: JsonElement?): Pair<String, String?>? = connection.pendingRequestScope(id)

    val capabilities: JsonObject
        get() = initialization["agentCapabilities"] as? JsonObject ?: JsonObject(emptyMap())

    val supportsHttpMcp: Boolean
        get() = ((capabilities["mcpCapabilities"] as? JsonObject)?.get("http") as? JsonPrimitive)?.booleanOrNull == true

    val supportsSseMcp: Boolean
        get() = ((capabilities["mcpCapabilities"] as? JsonObject)?.get("sse") as? JsonPrimitive)?.booleanOrNull == true

    val canCloseSession: Boolean
        get() = (capabilities["sessionCapabilities"] as? JsonObject)?.get("close") is JsonObject

    val canForkSession: Boolean
        get() = (capabilities["sessionCapabilities"] as? JsonObject)?.get("fork") is JsonObject

    /** Unstable ACP v1 fork: opt in only to the actual advertised object. */
    suspend fun forkSession(
        sessionId: String,
        cwd: String,
        mcpServers: JsonArray = JsonArray(emptyList()),
        agyForkStep: String? = null,
    ): JsonObject {
        require(canForkSession) { "ACP agent does not advertise session/fork" }
        require(sessionId.isNotBlank() && cwd.startsWith("/"))
        val metadata = agyForkStep?.let {
            require(supportsAgyPerTurnFork) { "This version of Antigravity does not support per-turn forks" }
            agyForkMetadata(it)
        }
        return sessionSetup("session/fork", cwd, mcpServers, sessionId, metadata)
    }

    suspend fun closeSessionIfSupported(sessionId: String) {
        if (canCloseSession) {
            requestObject("session/close", sessionParams(sessionId))
        }
    }

    val canDeleteSession: Boolean
        get() = (capabilities["sessionCapabilities"] as? JsonObject)?.get("delete") is JsonObject

    /** Native history deletion, distinct from closing a session or removing a local transcript. */
    suspend fun deleteSession(sessionId: String) {
        require(canDeleteSession) { "ACP agent does not advertise session/delete" }
        require(sessionId.isNotBlank())
        try {
            requestObject("session/delete", sessionParams(sessionId))
        } catch (failure: AcpRpcException) {
            // A missing session already satisfies the native deletion contract.
            if ((failure.error as? JsonObject)?.get("code") != JsonPrimitive(-32002)) throw failure
        }
    }

    /** Only invoke the agent's advertised interactive authentication method. */
    suspend fun authenticate(methodId: String): JsonElement {
        require((initialization["authMethods"] as? JsonArray)?.any { method ->
            val entry = method as? JsonObject ?: return@any false
            val type = (entry["type"] as? JsonPrimitive)?.contentOrNull
            val hasMetaTerminal = (entry["_meta"] as? JsonObject)?.get("terminal-auth") is JsonObject
            val isTerminal = type == "terminal" || type == "terminal-auth" || (type == null && hasMetaTerminal)
            entry["id"] == JsonPrimitive(methodId) && !isTerminal && (type == null || type == "agent")
        } == true) { "ACP agent does not advertise $methodId" }
        return connection.request("authenticate", buildJsonObject { put("methodId", methodId) }, timeoutMillis = null)
    }

    suspend fun logout() {
        require((capabilities["auth"] as? JsonObject)?.get("logout") is JsonObject) {
            "ACP agent does not advertise logout"
        }
        connection.request("logout", buildJsonObject {})
    }

    suspend fun authenticationStatus(): JsonObject? {
        val auth = capabilities["auth"] as? JsonObject
        if (auth?.get("status") !is JsonObject) return null
        return requestObject("auth/status", buildJsonObject {}, timeoutMillis = 5_000)
    }

    /** Optional vendor ACP extension request (e.g. `_codebuddy.ai/getUserInfo`). */
    suspend fun requestExtension(
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
        timeoutMillis: Long = 5_000,
    ): JsonElement? = try {
        connection.request(method, params, timeoutMillis = timeoutMillis)
    } catch (failure: AcpRpcException) {
        val code = ((failure.error as? JsonObject)?.get("code") as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
        if (code == -32601 || code == -32602) null else throw failure
    }

    val canGetSessionOptions: Boolean
        get() = (capabilities["sessionCapabilities"] as? JsonObject)?.get("options") is JsonObject

    /** Read startup options without creating or resuming a session. */
    suspend fun sessionOptions(cwd: String, sessionId: String? = null): JsonObject {
        require(canGetSessionOptions) { "ACP agent does not advertise session/options" }
        require(cwd.startsWith("/")) { "Session directory must be absolute" }
        require(sessionId == null || (sessionId.isNotBlank() && canRestoreSession)) {
            "An existing session must be restorable"
        }
        val result = requestObject("session/options", buildJsonObject {
            put("cwd", cwd)
            if (sessionId != null) put("sessionId", sessionId)
        }, timeoutMillis = 12_000)
        val options = result["configOptions"] as? JsonArray
        if (options == null || options.any { it !is JsonObject }) {
            throw IOException("Expected a configuration list from session/options")
        }
        return result
    }

    suspend fun newSession(
        cwd: String,
        mcpServers: JsonArray = JsonArray(emptyList()),
        metadata: JsonObject? = null,
        initialConfig: List<AcpInitialConfigValue> = emptyList(),
        beforeWrite: (() -> Unit)? = null,
        onSetupResponse: (suspend (JsonObject) -> Unit)? = null,
    ) = sessionSetup("session/new", cwd, mcpServers, metadata = metadata,
        onSetupResponse = onSetupResponse, initialConfig = initialConfig, beforeWrite = beforeWrite)

    val canListSessions: Boolean
        get() = (capabilities["sessionCapabilities"] as? JsonObject)?.get("list") is JsonObject

    suspend fun listSessions(cursor: String? = null, cwd: String? = null): JsonObject {
        require(canListSessions) { "ACP agent does not advertise session/list" }
        require(cwd == null || cwd.startsWith("/")) { "Session directory must be absolute" }
        return requestObject("session/list", buildJsonObject {
            if (cursor != null) put("cursor", cursor)
            if (cwd != null) put("cwd", cwd)
        })
    }

    val canLoadSession: Boolean get() = capabilities["loadSession"] == JsonPrimitive(true)

    val canRestoreSession: Boolean
        get() = (capabilities["sessionCapabilities"] as? JsonObject)?.get("resume") is JsonObject ||
            capabilities["loadSession"] == JsonPrimitive(true)

    suspend fun restoreSession(
        sessionId: String,
        cwd: String,
        mcpServers: JsonArray = JsonArray(emptyList()),
        metadata: JsonObject? = null,
        initialConfig: List<AcpInitialConfigValue> = emptyList(),
        onSetupResponse: (suspend (JsonObject) -> Unit)? = null,
    ): JsonObject {
        val method = when {
            canLoadSession -> "session/load"
            (capabilities["sessionCapabilities"] as? JsonObject)?.get("resume") is JsonObject -> "session/resume"
            else -> error("ACP agent does not advertise session restoration")
        }
        return sessionSetup(method, cwd, mcpServers, sessionId, metadata, onSetupResponse, initialConfig)
    }

    private suspend fun sessionSetup(
        method: String,
        cwd: String,
        mcpServers: JsonArray,
        sessionId: String? = null,
        metadata: JsonObject? = null,
        onSetupResponse: (suspend (JsonObject) -> Unit)? = null,
        initialConfig: List<AcpInitialConfigValue> = emptyList(),
        beforeWrite: (() -> Unit)? = null,
    ): JsonObject {
        require(initialConfig.isEmpty() || canGetSessionOptions) { "ACP agent does not advertise initial configuration" }
        require(initialConfig.distinctBy { it.configId }.size == initialConfig.size) { "Duplicate ACP config option" }
        return requestObject(method, buildJsonObject {
            put("cwd", cwd)
            put("mcpServers", mcpServers)
            if (sessionId != null) put("sessionId", sessionId)
            if (metadata != null) put("_meta", metadata)
            if (initialConfig.isNotEmpty()) put("configOptions", JsonArray(initialConfig.map { it.toJson() }))
        }, onResponse = onSetupResponse, beforeWrite = beforeWrite)
    }

    suspend fun prompt(sessionId: String, content: JsonArray, onDispatched: (() -> Unit)? = null): JsonObject =
        requestObject("session/prompt", promptParams(sessionId, content), timeoutMillis = null, onDispatched = onDispatched)

    /** Same wire operation, with a final admission check and cancellation-safe local write receipt. */
    suspend fun guardedFirstPrompt(
        sessionId: String, content: JsonArray, beforeWrite: () -> Unit, onDispatched: () -> Unit,
    ): JsonObject = requestObject("session/prompt", promptParams(sessionId, content), timeoutMillis = null,
        onDispatched = onDispatched, beforeWrite = beforeWrite)

    private fun promptParams(sessionId: String, content: JsonArray): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("prompt", content)
    }

    /** AGY 1.5+ documents another prompt as its native in-flight steering operation. */
    private val agentVersion: String?
        get() = ((initialization["agentInfo"] as? JsonObject)?.get("version") as? JsonPrimitive)?.contentOrNull

    val supportsAgyEmbeddedBlobs: Boolean get() = supportsNativeAgyEmbeddedBlobs(agentVersion)
    val supportsAgyPerTurnFork: Boolean get() = canForkSession && supportsNativeAgyPerTurnFork(agentVersion)
    val supportsAgyPromptSteering: Boolean get() = supportsNativeAgyPromptSteering(agentVersion)

    val supportsSteeringExtension: Boolean
        get() = ((initialization["_meta"] as? JsonObject)?.get("steering") as? JsonObject)
            ?.get("supported") == JsonPrimitive(true)

    suspend fun steer(sessionId: String, content: JsonArray): JsonObject =
        requestObject("_session/steering", buildJsonObject {
            put("sessionId", sessionId)
            put("prompt", content)
            put("_meta", buildJsonObject {
                put("steering", buildJsonObject { put("idleBehavior", "promptRequired") })
            })
        })

    suspend fun cancel(sessionId: String) =
        connection.notify("session/cancel", sessionParams(sessionId))

    suspend fun setConfigOption(sessionId: String, configId: String, value: JsonPrimitive,
        beforeWrite: (() -> Unit)? = null, onResponse: (suspend (JsonObject) -> Unit)? = null) =
        requestObject("session/set_config_option", buildJsonObject {
            put("sessionId", sessionId)
            put("configId", configId)
            if (!value.isString && value.booleanOrNull != null) put("type", "boolean")
            put("value", value)
        }, beforeWrite = beforeWrite, onResponse = onResponse)

    suspend fun setModel(
        sessionId: String, modelId: String,
        beforeWrite: (() -> Unit)? = null, onResponse: (suspend (JsonObject) -> Unit)? = null,
    ) = requestObject("session/set_model", buildJsonObject {
        put("sessionId", sessionId)
        put("modelId", modelId)
    }, beforeWrite = beforeWrite, onResponse = onResponse)

    suspend fun setMode(
        sessionId: String, modeId: String,
        beforeWrite: (() -> Unit)? = null, onResponse: (suspend (JsonObject) -> Unit)? = null,
    ) = requestObject("session/set_mode", buildJsonObject {
        put("sessionId", sessionId)
        put("modeId", modeId)
    }, onResponse = onResponse, beforeWrite = beforeWrite)

    private suspend fun requestObject(
        method: String,
        params: JsonObject,
        timeoutMillis: Long? = 30_000,
        onDispatched: (() -> Unit)? = null,
        onResponse: (suspend (JsonObject) -> Unit)? = null,
        beforeWrite: (() -> Unit)? = null,
    ) = connection.request(method, params, timeoutMillis, onDispatched, beforeWrite = beforeWrite,
        beforeReply = if (onResponse != null) { result ->
            onResponse(result as? JsonObject ?: throw IOException("Expected a JSON object from $method"))
        } else null) as? JsonObject
        ?: throw IOException("Expected a JSON object from $method")

    override fun close() = connection.close()

    companion object {
        suspend fun initialize(
            connection: AcpConnection,
            supportsSubagents: Boolean = false,
            supportsTerminalAuth: Boolean = false,
        ): AcpClient {
            try {
                val result = connection.request("initialize", buildJsonObject {
                    put("protocolVersion", 1)
                    put("clientInfo", buildJsonObject {
                        put("name", "agclio")
                        put("title", "Agclio")
                        put("version", "1.0.0")
                    })
                    put("clientCapabilities", buildJsonObject {
                        put("plan", buildJsonObject {})
                        put("session", buildJsonObject {
                            put("configOptions", buildJsonObject {
                                put("boolean", buildJsonObject {})
                            })
                        })
                        if (supportsTerminalAuth) put("auth", buildJsonObject {
                            put("terminal", true)
                        })
                        if (supportsSubagents) put("subagents", buildJsonObject {})
                        if (connection.supportsFormElicitation || connection.supportsUrlElicitation) put("elicitation", buildJsonObject {
                            if (connection.supportsFormElicitation) put("form", buildJsonObject {})
                            if (connection.supportsUrlElicitation) put("url", buildJsonObject {})
                        })
                    })
                }) as? JsonObject ?: throw IOException("Invalid ACP initialize response")
                if (result["protocolVersion"] != JsonPrimitive(1)) {
                    throw IOException("Unsupported ACP version: ${result["protocolVersion"]}")
                }
                return AcpClient(connection, result)
            } catch (failure: Exception) {
                connection.close()
                throw failure
            }
        }

        private fun sessionParams(sessionId: String) = buildJsonObject {
            put("sessionId", sessionId)
        }
    }
}

/** Unknown and pre-1.5 versions must not be assumed to implement native prompt steering. */
internal fun supportsNativeAgyPromptSteering(version: String?): Boolean = agyAtLeast15(version, patch = 0)

/** Antigravity CLI 1.5.27 adds PDF/video; embeddedContext alone also covers text. */
internal fun supportsNativeAgyEmbeddedBlobs(version: String?): Boolean = agyAtLeast15(version, patch = 27)

internal fun supportsNativeAgyPerTurnFork(version: String?): Boolean = agyAtLeast15(version, patch = 28)

private fun agyAtLeast15(version: String?, patch: Int): Boolean {
    val match = Regex("""^(?:v|agy_acp_server_)?(\d+)\.(\d+)\.(\d+)""")
        .find(version?.trim().orEmpty()) ?: return false
    val (major, minor, installedPatch) = (1..3).map { match.groupValues[it].toIntOrNull() ?: return false }
    return major > 1 || (major == 1 && (minor > 5 || (minor == 5 && installedPatch >= patch)))
}
