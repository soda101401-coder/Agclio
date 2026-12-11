package ai.antigem.protocol.dsh

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

// ── Plugin Manager & Market Models ──────────────────────────────────────────

data class DshPluginBundle(
    val name: String,
    val version: String? = null,
    val title: String? = null,
    val description: String? = null,
    val official: Boolean = false,
    val optional: Boolean = false,
    val installed: Boolean = false,
    val enabled: Boolean = false,
    val removable: Boolean = false,
    val source: String? = null,
    val updateMode: String? = null,
    val readOnlyReason: String? = null,
    val errorMessage: String? = null
) {
    val displayTitle: String get() = title?.takeIf { it.isNotBlank() } ?: name.substringAfterLast("/")
}

data class DshPluginEntry(
    val entryId: String,
    val rowId: String? = null,
    val moduleName: String? = null,
    val enabled: Boolean = false,
    val phase: String? = null,
    val diagnostic: String? = null
)

data class DshPluginOperationResult(
    val applied: Boolean,
    val restartRequired: Boolean = false,
    val restartReason: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null
)

data class DshPluginRegistries(
    val configured: String? = null,
    val official: String = "https://registry.npmjs.org/",
    val mirror: String = "https://registry.npmmirror.com/"
)

data class DshMarketIndexSummary(
    val url: String,
    val title: String? = null,
    val description: String? = null,
    val error: String? = null
)

data class DshMarketPlugin(
    val name: String,
    val title: String? = null,
    val description: String? = null,
    val latestVersion: String? = null,
    val installSpec: String,
    val installRegistry: String? = null,
    val installationStatus: String = "not-installed",
    val installedVersion: String? = null,
    val compatible: Boolean = true
) {
    val displayTitle: String get() = title?.takeIf { it.isNotBlank() } ?: name.substringAfterLast("/")
}

// ── MCP Manager & Settings Models ───────────────────────────────────────────

data class DshMcpServerView(
    val name: String,
    val configured: Boolean = true,
    val state: String = "unknown",
    val lastError: String? = null,
    val toolCount: Int? = null,
    val authorizationUrl: String? = null,
    val authorizationState: String? = null
) {
    val isConnected: Boolean get() = state.equals("connected", ignoreCase = true) || state.equals("ready", ignoreCase = true)
    val isDisabled: Boolean get() = state.equals("disabled", ignoreCase = true)
    val isConnecting: Boolean get() = state.equals("connecting", ignoreCase = true) || state.equals("reconnecting", ignoreCase = true)
    val isFailed: Boolean get() = state.equals("failed", ignoreCase = true) || state.equals("error", ignoreCase = true)
}

data class DshMcpProbeResult(
    val ok: Boolean,
    val stage: String? = null,
    val serverName: String? = null,
    val serverVersion: String? = null,
    val toolNames: List<String> = emptyList(),
    val errorMessage: String? = null
)

data class DshSettingsNamespace(
    val ns: String,
    val revision: Int? = null,
    val value: JsonObject = JsonObject(emptyMap()),
    val base: JsonObject? = null,
    val user: JsonObject? = null,
    val writable: Boolean = true
)

sealed interface DshSettingsOp {
    fun toJson(): JsonObject

    data class Set(val path: List<String>, val value: JsonElement) : DshSettingsOp {
        override fun toJson(): JsonObject = buildJsonObject {
            put("op", JsonPrimitive("set"))
            put("path", buildJsonArray { path.forEach { add(JsonPrimitive(it)) } })
            put("value", value)
        }
    }

    data class Unset(val path: List<String>) : DshSettingsOp {
        override fun toJson(): JsonObject = buildJsonObject {
            put("op", JsonPrimitive("unset"))
            put("path", buildJsonArray { path.forEach { add(JsonPrimitive(it)) } })
        }
    }
}

// ── Skills, Slash Commands & Presets Models ─────────────────────────────────

data class DshSkillInfo(
    val name: String,
    val description: String = "",
    val whenToUse: String? = null,
    val path: String? = null,
    val modelInvocable: Boolean = true
)

data class DshSlashCommand(
    val name: String,
    val description: String = "",
    val definitionId: String? = null,
    val inputHint: String? = null,
    val acceptsAttachments: Boolean = false
)

data class DshPermissionPreset(
    val id: String,
    val label: String,
    val description: String = ""
)

data class DshAgentPreset(
    val id: String,
    val name: String,
    val description: String = "",
    val isDefault: Boolean = false
)

// ── Protocol Decoders ───────────────────────────────────────────────────────

object DshExtensionsProtocol {

    fun decodePluginBundles(element: JsonElement): List<DshPluginBundle> {
        val arr = element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val meta = obj["meta"] as? JsonObject
            val title = localizedText(meta?.get("title")) ?: localizedText(obj["title"])
            val description = localizedText(meta?.get("description")) ?: obj.str("description")
            val errorObj = obj["error"] as? JsonObject
            val errorMsg = errorObj?.str("message") ?: errorObj?.str("code") ?: obj.str("error")
            DshPluginBundle(
                name = name,
                version = obj.str("version"),
                title = title,
                description = description,
                official = obj.bool("official") == true,
                optional = obj.bool("optional") == true,
                installed = obj.bool("installed") == true,
                enabled = obj.bool("enabled") == true,
                removable = obj.bool("removable") == true,
                source = obj.str("source"),
                updateMode = obj.str("update"),
                readOnlyReason = obj.str("readOnlyReason"),
                errorMessage = errorMsg
            )
        }
    }

    fun decodePluginEntries(element: JsonElement): List<DshPluginEntry> {
        val arr = element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id") ?: obj.str("entryId") ?: return@mapNotNull null
            DshPluginEntry(
                entryId = id,
                rowId = obj.str("rowId"),
                moduleName = obj.str("name") ?: obj.str("moduleName"),
                enabled = obj.bool("enabled") == true,
                phase = obj.str("fiberPhase") ?: obj.str("phase"),
                diagnostic = obj.str("diagnostic")
            )
        }
    }

    fun decodePluginOperationResult(element: JsonElement): DshPluginOperationResult {
        val obj = element as? JsonObject ?: return DshPluginOperationResult(applied = true)
        val status = obj.str("status")
        val errorObj = obj["error"] as? JsonObject
        val applied = when {
            status != null -> status.equals("applied", ignoreCase = true) || status.equals("ok", ignoreCase = true)
            obj.bool("applied") != null -> obj.bool("applied") == true
            errorObj != null -> false
            else -> true
        }
        val restartObj = obj["restart"] as? JsonObject
        return DshPluginOperationResult(
            applied = applied,
            restartRequired = obj.bool("restartRequired") == true || restartObj != null || status == "restart-required",
            restartReason = obj.str("restartReason") ?: restartObj?.str("reason"),
            errorCode = errorObj?.str("code") ?: obj.str("code"),
            errorMessage = errorObj?.str("message") ?: obj.str("message") ?: obj.str("diagnostic")
        )
    }

    fun decodePluginRegistries(element: JsonElement): DshPluginRegistries {
        val obj = element as? JsonObject ?: return DshPluginRegistries()
        return DshPluginRegistries(
            configured = obj.str("configured") ?: obj.str("resolved"),
            official = obj.str("official") ?: "https://registry.npmjs.org/",
            mirror = obj.str("npmmirror") ?: obj.str("mirror") ?: "https://registry.npmmirror.com/"
        )
    }

    fun decodeMarketIndexes(element: JsonElement): List<DshMarketIndexSummary> {
        val arr = element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val url = obj.str("url")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            DshMarketIndexSummary(
                url = url,
                title = localizedText(obj["title"]),
                description = localizedText(obj["description"]),
                error = obj.str("error")
            )
        }
    }

    fun decodeMarketSearchResults(element: JsonElement): List<DshMarketPlugin> {
        val root = element as? JsonObject ?: return emptyList()
        val entries = (root["entries"] as? JsonArray) ?: (root["plugins"] as? JsonArray) ?: (root["items"] as? JsonArray) ?: return emptyList()
        return entries.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val versions = obj["versions"] as? JsonArray
            val latest = versions?.firstOrNull() as? JsonObject
            val latestVersion = latest?.str("version") ?: obj.str("version")
            val installObj = latest?.get("install") as? JsonObject
            val installSpec = installObj?.str("spec")
                ?: latestVersion?.let { "$name@$it" }
                ?: name
            val installRegistry = installObj?.str("registry")
            val installation = obj["installation"] as? JsonObject
            val compat = latest?.get("compatibility") as? JsonObject
            DshMarketPlugin(
                name = name,
                title = localizedText(obj["title"]),
                description = localizedText(obj["description"]),
                latestVersion = latestVersion,
                installSpec = installSpec,
                installRegistry = installRegistry,
                installationStatus = installation?.str("status") ?: "not-installed",
                installedVersion = installation?.str("installedVersion"),
                compatible = compat?.bool("compatible") != false
            )
        }
    }

    fun decodeMcpServerViews(element: JsonElement): List<DshMcpServerView> {
        val arr = element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val statusObj = obj["status"] as? JsonObject
            val state = statusObj?.str("state") ?: "unknown"
            val lastError = statusObj?.str("lastError")
                ?: (statusObj?.get("result") as? JsonObject)?.str("cleanupError")
                ?: statusObj?.str("reason")?.takeIf { state == "failed" }
            val toolCount = statusObj?.int("toolCount")
                ?: (statusObj?.get("tools") as? JsonArray)?.size
            val authObj = obj["authorization"] as? JsonObject
            DshMcpServerView(
                name = name,
                configured = obj.bool("configured") != false,
                state = state,
                lastError = lastError,
                toolCount = toolCount,
                authorizationUrl = authObj?.str("authorizeUrl") ?: authObj?.str("url"),
                authorizationState = authObj?.str("state")
            )
        }
    }

    fun decodeMcpProbeResult(element: JsonElement): DshMcpProbeResult {
        val obj = element as? JsonObject ?: return DshMcpProbeResult(ok = false, errorMessage = "无效响应")
        val ok = obj.bool("ok") == true || obj.str("status") == "ok"
        val serverInfo = obj["serverInfo"] as? JsonObject
        val tools = (obj["tools"] as? JsonArray)?.mapNotNull { el ->
            when (el) {
                is JsonPrimitive -> el.contentOrNull
                is JsonObject -> el.str("name")
                else -> null
            }
        }.orEmpty()
        val errorMsg = obj.str("error")
            ?: (obj["error"] as? JsonObject)?.str("message")
            ?: obj.str("message")
            ?: obj.str("cleanupError")
        return DshMcpProbeResult(
            ok = ok,
            stage = obj.str("stage"),
            serverName = serverInfo?.str("name"),
            serverVersion = serverInfo?.str("version"),
            toolNames = tools,
            errorMessage = errorMsg
        )
    }

    fun decodeSettingsNamespaces(element: JsonElement): List<DshSettingsNamespace> {
        val arr = when (element) {
            is JsonArray -> element
            is JsonObject -> (element["namespaces"] as? JsonArray) ?: (element["items"] as? JsonArray)
            else -> null
        } ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val ns = obj.str("ns") ?: obj.str("namespace") ?: obj.str("id") ?: return@mapNotNull null
            DshSettingsNamespace(
                ns = ns,
                revision = obj.int("revision"),
                value = obj["value"] as? JsonObject ?: JsonObject(emptyMap()),
                base = obj["base"] as? JsonObject,
                user = obj["user"] as? JsonObject,
                writable = obj.bool("writable") != false
            )
        }
    }

    fun decodeSkills(element: JsonElement): List<DshSkillInfo> {
        val root = element as? JsonObject
        val arr = (root?.get("skills") as? JsonArray) ?: (element as? JsonArray) ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            DshSkillInfo(
                name = name,
                description = obj.str("description").orEmpty(),
                whenToUse = obj.str("whenToUse"),
                path = obj.str("path"),
                modelInvocable = obj.bool("modelInvocable") != false
            )
        }
    }

    fun decodeCommands(element: JsonElement): List<DshSlashCommand> {
        val arr = when (element) {
            is JsonArray -> element
            is JsonObject -> (element["commands"] as? JsonArray) ?: (element["items"] as? JsonArray)
            else -> null
        } ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val name = obj.str("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val input = obj["input"] as? JsonObject
            DshSlashCommand(
                name = name,
                description = obj.str("description").orEmpty(),
                definitionId = obj.str("definitionId"),
                inputHint = input?.str("hint"),
                acceptsAttachments = input?.bool("attachments") == true
            )
        }
    }

    fun decodeDefaultPermissionPreset(element: JsonElement): String? {
        val obj = element as? JsonObject ?: return null
        return (obj.str("defaultPreset") ?: obj.str("default") ?: obj.str("currentValue"))
            ?.trim()?.takeIf { it.isNotBlank() }
    }

    fun decodePermissionPresets(element: JsonElement): List<DshPermissionPreset> {
        val arr = when (element) {
            is JsonArray -> element
            is JsonObject -> (element["presets"] as? JsonArray)
                ?: (element["items"] as? JsonArray)
                ?: (element["catalog"] as? JsonArray)
                ?: (element["options"] as? JsonArray)
                ?: (element["values"] as? JsonArray)
                ?: (element["entries"] as? JsonArray)
            else -> null
        }
        if (arr != null) {
            return arr.mapNotNull { item ->
                when (item) {
                    is JsonPrimitive -> item.contentOrNull?.trim()?.takeIf { it.isNotBlank() }?.let { id ->
                        DshPermissionPreset(id = id, label = id)
                    }
                    is JsonObject -> {
                        val id = (item.str("id") ?: item.str("value") ?: item.str("key") ?: item.str("name"))
                            ?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        DshPermissionPreset(
                            id = id,
                            label = localizedText(item["label"]) ?: localizedText(item["title"]) ?: localizedText(item["name"]) ?: id,
                            description = localizedText(item["description"]).orEmpty()
                        )
                    }
                    else -> null
                }
            }
        }
        val mapObj = (element as? JsonObject)?.let { root ->
            (root["presets"] as? JsonObject) ?: (root["catalog"] as? JsonObject) ?: root
        } ?: return emptyList()
        return mapObj.entries.mapNotNull { (key, value) ->
            val obj = value as? JsonObject ?: return@mapNotNull null
            val id = (obj.str("id") ?: obj.str("value") ?: key).trim().takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            DshPermissionPreset(
                id = id,
                label = localizedText(obj["label"]) ?: localizedText(obj["title"]) ?: localizedText(obj["name"]) ?: id,
                description = localizedText(obj["description"]).orEmpty()
            )
        }
    }

    fun decodeAgentPresets(element: JsonElement): List<DshAgentPreset> {
        val root = element as? JsonObject
        val defaultId = root?.str("defaultId") ?: root?.str("selectedId")
        val arr = (root?.get("presets") as? JsonArray) ?: (root?.get("items") as? JsonArray) ?: (element as? JsonArray) ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            DshAgentPreset(
                id = id,
                name = localizedText(obj["name"]) ?: id,
                description = localizedText(obj["description"]).orEmpty(),
                isDefault = obj.bool("isDefault") == true || id == defaultId
            )
        }
    }

    fun decodeProviderList(element: JsonElement): List<DshProviderInfo> {
        val arr = element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            DshProviderInfo(id = id, name = obj.str("name")?.takeIf { it.isNotBlank() } ?: id)
        }
    }

    fun decodeConfigurableProviders(element: JsonElement): List<DshConfigurableProvider> {
        val arr = element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val provider = obj.str("provider")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val path = (obj["settingsPath"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            val baseURLEnv = (obj["baseURLEnv"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            val nativeAuthObj = obj["nativeAuth"] as? JsonObject
            val nativeAuth = nativeAuthObj?.let { na ->
                DshNativeAuth(
                    env = (na["env"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                    oauth = na.bool("oauth") == true
                )
            }
            DshConfigurableProvider(
                provider = provider,
                displayName = obj.str("displayName")?.takeIf { it.isNotBlank() } ?: provider,
                settingsNs = obj.str("settingsNs").orEmpty(),
                settingsPath = path,
                declared = obj.bool("declared") == true,
                defaultBaseURL = obj.str("defaultBaseURL")?.takeIf { it.isNotBlank() },
                baseURLEnv = baseURLEnv,
                nativeAuth = nativeAuth,
                error = obj.str("error")?.takeIf { it.isNotBlank() }
            )
        }
    }

    fun decodeDiscoveredModels(element: JsonElement): List<DshDiscoveredModel> {
        val arr = element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val modalities = (obj["inputModalities"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            DshDiscoveredModel(
                id = id,
                name = obj.str("name")?.takeIf { it.isNotBlank() },
                contextWindow = obj.int("contextWindow"),
                maxTokens = obj.int("maxTokens"),
                inputModalities = modalities
            )
        }
    }

    fun decodeCredentialMap(element: JsonElement): Map<String, DshCredentialInfo> {
        val obj = element as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, DshCredentialInfo>()
        for ((ref, v) in obj) {
            val info = v as? JsonObject ?: continue
            out[ref] = DshCredentialInfo(
                configured = info.bool("configured") == true,
                source = info.str("source")?.takeIf { it.isNotBlank() },
                writable = info.bool("writable") != false,
                masked = info.str("masked")?.takeIf { it.isNotBlank() }
            )
        }
        return out
    }

    fun decodeGoalState(element: JsonElement?): DshGoalState? {
        val root = element as? JsonObject ?: return null
        val obj = (root["goal"] as? JsonObject) ?: root
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val objective = obj.str("objective").orEmpty()
        return DshGoalState(
            id = id,
            revision = obj.int("revision") ?: 0,
            objective = objective,
            phase = obj.str("phase") ?: "active",
            activation = obj.str("activation") ?: root.str("activation")
        )
    }

    fun decodeAgentTeamState(element: JsonElement?): DshAgentTeamState? {
        val obj = element as? JsonObject ?: return null
        val tasks = (obj["tasks"] as? JsonArray).orEmpty().mapNotNull { el ->
            val t = el as? JsonObject ?: return@mapNotNull null
            val id = t.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val status = t.str("status") ?: "pending"
            if (status == "deleted") return@mapNotNull null
            DshTeamTask(
                id = id,
                subject = t.str("subject") ?: t.str("title") ?: id,
                description = t.str("description").orEmpty(),
                status = status,
                owner = t.str("owner")?.takeIf { it.isNotBlank() },
                ready = t.bool("ready") != false
            )
        }
        val enabled = obj.bool("enabled") ?: tasks.isNotEmpty()
        return DshAgentTeamState(enabled = enabled, tasks = tasks)
    }

    fun decodeBackgroundJob(element: JsonElement?): DshBackgroundJob? {
        val obj = element as? JsonObject ?: return null
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val outputObj = obj["output"] as? JsonObject
        val retained = (outputObj?.get("retained") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?: (outputObj?.get("total") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?: (obj["retainedBytes"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
            ?: 0L
        return DshBackgroundJob(
            id = id,
            kind = obj.str("kind") ?: "shell",
            label = obj.str("label")?.takeIf { it.isNotBlank() } ?: id,
            status = obj.str("status") ?: "running",
            progress = obj.str("progress")?.takeIf { it.isNotBlank() },
            startedAtMs = (obj["startedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L,
            finishedAtMs = (obj["finishedAt"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull(),
            retainedBytes = retained,
            exitCode = obj.int("exitCode"),
            summary = obj.str("summary")?.takeIf { it.isNotBlank() }
        )
    }

    fun decodeJobListFrame(element: JsonElement?): List<DshBackgroundJob>? {
        val obj = element as? JsonObject ?: return null
        val arr = (obj["jobs"] as? JsonArray) ?: return null
        return arr.mapNotNull { decodeBackgroundJob(it) }
    }

    fun decodeJobOutputFrame(element: JsonElement?): DshJobOutputFrame? {
        val obj = element as? JsonObject ?: return null
        val type = obj.str("type") ?: return null
        val chunks = (obj["chunks"] as? JsonArray).orEmpty().mapNotNull { el ->
            val c = el as? JsonObject ?: return@mapNotNull (el as? JsonPrimitive)?.contentOrNull
            c.str("text") ?: c.str("data")
        }.joinToString("")
        val text = chunks.ifEmpty { obj.str("text") ?: obj.str("data").orEmpty() }
        val nextOffset = (obj["next"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        val job = decodeBackgroundJob(obj["job"])
        val gap = obj.bool("gap") == true || obj.bool("dropped") == true
        return DshJobOutputFrame(
            type = type,
            text = text,
            nextOffset = nextOffset,
            job = job,
            droppedGap = gap
        )
    }

    fun decodeConnectorAccounts(element: JsonElement?): List<DshConnectorAccount> {
        val obj = element as? JsonObject ?: return emptyList()
        val arr = (obj["accounts"] as? JsonArray) ?: (element as? JsonArray) ?: return emptyList()
        return arr.mapNotNull { item ->
            val acc = item as? JsonObject ?: return@mapNotNull null
            val key = acc.str("key")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val pkg = acc.str("packageName")?.takeIf { it.isNotBlank() } ?: key
            val display = (acc["display"] as? JsonObject) ?: acc
            val buttons = (display["buttons"] as? JsonArray).orEmpty().mapNotNull { bEl ->
                val b = bEl as? JsonObject ?: return@mapNotNull null
                val cmd = b["command"] as? JsonObject ?: return@mapNotNull null
                val kind = cmd.str("kind") ?: return@mapNotNull null
                val confirm = b["confirm"] as? JsonObject
                DshConnectorButton(
                    label = localizedText(b["label"]) ?: kind,
                    commandKind = kind,
                    operation = cmd.str("operation"),
                    primary = b.str("variant") == "primary",
                    confirmTitle = localizedText(confirm?.get("title")),
                    confirmBody = localizedText(confirm?.get("body")),
                    confirmLabel = localizedText(confirm?.get("label"))
                )
            }
            val opObj = acc["operation"] as? JsonObject
            val op = opObj?.str("id")?.let { opId ->
                DshConnectorOperation(
                    id = opId,
                    kind = opObj.str("kind"),
                    phase = opObj.str("phase"),
                    authorizationUrl = opObj.str("authorizationUrl")?.takeIf { it.isNotBlank() },
                    cancellable = opObj.bool("cancellable") == true
                )
            }
            val failObj = (display["failure"] as? JsonObject) ?: (acc["failure"] as? JsonObject)
            val failText = localizedText(failObj?.get("text"))
                ?: (acc["result"] as? JsonObject)?.takeIf { it.str("outcome") == "failed" }?.str("message")
            DshConnectorAccount(
                key = key,
                packageName = pkg,
                phase = display.str("phase") ?: "disconnected",
                statusText = localizedText(display["status"]).orEmpty(),
                badge = localizedText(display["badge"]),
                detail = localizedText(display["detail"]),
                buttons = buttons,
                operation = op,
                failureText = failText,
                noticeText = localizedText(acc["notice"])
            )
        }
    }

    fun decodeSessionRefCandidates(element: JsonElement?): List<DshSessionRefCandidate> {
        val arr = element as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val sid = obj.str("sessionId")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val mention = obj.str("mention")?.takeIf { it.isNotBlank() } ?: "@session:$sid"
            DshSessionRefCandidate(
                sessionId = sid,
                title = obj.str("title")?.takeIf { it.isNotBlank() } ?: sid.take(8),
                mention = mention,
                cwd = obj.str("cwd")?.takeIf { it.isNotBlank() },
                sameWorkspace = obj.bool("sameWorkspace") == true
            )
        }
    }

    private fun localizedText(el: JsonElement?): String? = when (el) {
        null, JsonNull -> null
        is JsonPrimitive -> el.contentOrNull?.takeIf { it.isNotBlank() }
        is JsonObject -> el.str("zh") ?: el.str("zh-CN") ?: el.str("en") ?: el.values.firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
        else -> null
    }

    fun decodeScheduleCatalog(element: JsonElement?): List<DshScheduleEntry> {
        val arr = when (element) {
            is JsonArray -> element
            is JsonObject -> (element["items"] as? JsonArray) ?: (element["tasks"] as? JsonArray)
            else -> null
        } ?: return emptyList()
        return arr.mapNotNull { decodeScheduleEntry(it) }
    }

    fun decodeScheduleEntry(element: JsonElement?): DshScheduleEntry? {
        val obj = element as? JsonObject ?: return null
        val id = obj.str("id") ?: return null
        val kind = obj.str("kind") ?: "every"
        val targetObj = obj["target"] as? JsonObject
        val lastDelivery = obj["lastDelivery"] as? JsonObject
        val summary = when (kind) {
            "daily" -> "每天 ${obj.str("time").orEmpty()}".trim()
            "every" -> {
                val sec = obj.int("everySeconds") ?: obj.int("every_seconds") ?: 0
                when {
                    sec >= 3600 && sec % 3600 == 0 -> "每 ${sec / 3600} 小时"
                    sec >= 60 && sec % 60 == 0 -> "每 ${sec / 60} 分钟"
                    sec > 0 -> "每 ${sec} 秒"
                    else -> "周期任务"
                }
            }
            "after" -> {
                val sec = obj.int("afterSeconds") ?: obj.int("after_seconds") ?: 0
                if (sec >= 60) "${sec / 60} 分钟后（单次）" else "${sec} 秒后（单次）"
            }
            "at" -> "定时：${obj.str("scheduledAt") ?: obj.str("at").orEmpty()}"
            "cron" -> "Cron: ${obj.str("expression").orEmpty()}"
            "rrule" -> "RRule: ${obj.str("rrule").orEmpty()}"
            else -> kind
        }
        return DshScheduleEntry(
            id = id,
            kind = kind,
            title = obj.str("title")?.takeIf { it.isNotBlank() } ?: "未命名定时任务",
            prompt = obj.str("prompt").orEmpty(),
            status = obj.str("status") ?: "active",
            summary = summary,
            scheduledAt = obj.str("scheduledAt"),
            targetKind = targetObj?.str("kind") ?: "new",
            targetSessionId = targetObj?.str("sessionId"),
            executionActive = obj.bool("executionActive") == true,
            lastDeliveredAt = lastDelivery?.str("deliveredAt"),
            updatedAt = obj.str("updatedAt")
        )
    }

    fun decodeScheduleCleanupCount(element: JsonElement?): Int? {
        val obj = element as? JsonObject ?: return null
        return listOf("deleted", "deletedCount", "count").firstNotNullOfOrNull { field ->
            (obj[field] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
        }
    }

    fun decodeScheduleHistory(element: JsonElement?): List<DshScheduleDelivery> {
        val obj = element as? JsonObject ?: return emptyList()
        val items = (obj["items"] as? JsonArray) ?: (obj["deliveries"] as? JsonArray) ?: return emptyList()
        return items.mapNotNull { el ->
            val row = el as? JsonObject ?: return@mapNotNull null
            DshScheduleDelivery(
                scheduledAt = row.str("scheduledAt").orEmpty(),
                deliveredAt = row.str("deliveredAt").orEmpty(),
                messageId = row.str("messageId").orEmpty(),
                targetSessionId = row.str("targetSessionId").orEmpty()
            )
        }
    }

    fun decodeAccountNotifications(element: JsonElement?): List<DshAccountNotification> {
        val obj = element as? JsonObject ?: return emptyList()
        val arr = obj["notifications"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val n = el as? JsonObject ?: return@mapNotNull null
            val id = n.str("id") ?: return@mapNotNull null
            val actions = (n["actions"] as? JsonArray).orEmpty().mapNotNull { aEl ->
                val a = aEl as? JsonObject ?: return@mapNotNull null
                val label = a.str("label") ?: return@mapNotNull null
                val target = a["target"] as? JsonObject
                DshAccountNotificationAction(
                    label = label,
                    isPrimary = a.str("style") == "primary",
                    targetType = target?.str("type") ?: "dismiss",
                    targetUrl = target?.str("url")
                )
            }
            DshAccountNotification(
                id = id,
                title = n.str("title").orEmpty(),
                body = n.str("body").orEmpty(),
                createdAt = n.str("createdAt").orEmpty(),
                displayUntil = n.str("displayUntil"),
                actions = actions
            )
        }
    }

    fun decodeSessionReadFrame(element: JsonElement?): DshSessionReadFrame? {
        val obj = element as? JsonObject ?: return null
        fun parseState(s: JsonObject): DshSessionReadState? {
            val sid = s.str("sessionId") ?: return null
            return DshSessionReadState(
                sessionId = sid,
                completedTurn = s.int("completedTurn") ?: 0,
                failed = s.bool("failed") == true,
                readTurn = s.int("readTurn") ?: 0,
                manualUnread = s.bool("manualUnread") == true
            )
        }
        return when (obj.str("type")) {
            "baseline" -> {
                val items = (obj["items"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::parseState) }
                DshSessionReadFrame.Baseline(items)
            }
            "changed" -> {
                val st = (obj["state"] as? JsonObject)?.let(::parseState) ?: return null
                DshSessionReadFrame.Changed(st)
            }
            else -> null
        }
    }

    private fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.bool(key: String): Boolean? = (get(key) as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull
}

data class DshActionCard(
    val cardId: String,
    val turn: Int = 0,
    val action: String,
    val title: String,
    val brief: String,
    val details: JsonObject = buildJsonObject {},
    val phase: String? = null
) {
    val isSettled: Boolean
        get() = phase != null && phase in SETTLED_PHASES

    companion object {
        private val SETTLED_PHASES = setOf("dismissed", "enabled", "installed", "completed", "done")
    }
}

data class DshProviderInfo(
    val id: String,
    val name: String
)

data class DshNativeAuth(
    val env: List<String> = emptyList(),
    val oauth: Boolean = false
)

data class DshConfigurableProvider(
    val provider: String,
    val displayName: String,
    val settingsNs: String,
    val settingsPath: List<String> = emptyList(),
    val declared: Boolean = false,
    val defaultBaseURL: String? = null,
    val baseURLEnv: List<String> = emptyList(),
    val nativeAuth: DshNativeAuth? = null,
    val error: String? = null
)

data class DshDiscoveredModel(
    val id: String,
    val name: String? = null,
    val contextWindow: Int? = null,
    val maxTokens: Int? = null,
    val inputModalities: List<String> = emptyList()
)

data class DshCredentialInfo(
    val configured: Boolean = false,
    val source: String? = null,
    val writable: Boolean = true,
    val masked: String? = null
)

data class DshGoalState(
    val id: String,
    val revision: Int = 0,
    val objective: String,
    val phase: String = "active",
    val activation: String? = null
) {
    val isVisible: Boolean
        get() = objective.isNotBlank() && phase != "completed" && phase != "cleared"
}

data class DshTeamTask(
    val id: String,
    val subject: String,
    val description: String = "",
    val status: String = "pending",
    val owner: String? = null,
    val ready: Boolean = true
)

data class DshAgentTeamState(
    val enabled: Boolean = false,
    val tasks: List<DshTeamTask> = emptyList()
)

data class DshBackgroundJob(
    val id: String,
    val kind: String = "shell",
    val label: String,
    val status: String = "running",
    val progress: String? = null,
    val startedAtMs: Long = 0L,
    val finishedAtMs: Long? = null,
    val retainedBytes: Long = 0L,
    val exitCode: Int? = null,
    val summary: String? = null
) {
    val isLive: Boolean get() = status == "running" || status == "stopping"
}

data class DshJobOutputFrame(
    val type: String,
    val text: String = "",
    val nextOffset: Long? = null,
    val job: DshBackgroundJob? = null,
    val droppedGap: Boolean = false
)

data class DshConnectorButton(
    val label: String,
    val commandKind: String,
    val operation: String? = null,
    val primary: Boolean = false,
    val confirmTitle: String? = null,
    val confirmBody: String? = null,
    val confirmLabel: String? = null
)

data class DshConnectorOperation(
    val id: String,
    val kind: String? = null,
    val phase: String? = null,
    val authorizationUrl: String? = null,
    val cancellable: Boolean = false
)

data class DshConnectorAccount(
    val key: String,
    val packageName: String,
    val phase: String = "disconnected",
    val statusText: String = "",
    val badge: String? = null,
    val detail: String? = null,
    val buttons: List<DshConnectorButton> = emptyList(),
    val operation: DshConnectorOperation? = null,
    val failureText: String? = null,
    val noticeText: String? = null
)

data class DshSessionRefCandidate(
    val sessionId: String,
    val title: String,
    val mention: String,
    val cwd: String? = null,
    val sameWorkspace: Boolean = false
)

data class DshActionCardResult(
    val status: String,
    val reason: String? = null,
    val phase: String? = null
)

data class DshScheduleEntry(
    val id: String,
    val kind: String,
    val title: String,
    val prompt: String,
    val status: String = "active",
    val summary: String = "",
    val scheduledAt: String? = null,
    val targetKind: String = "new",
    val targetSessionId: String? = null,
    val executionActive: Boolean = false,
    val lastDeliveredAt: String? = null,
    val updatedAt: String? = null
) {
    val isActive: Boolean get() = status == "active"
    val isPaused: Boolean get() = status == "paused"
    val isEnded: Boolean get() = status == "ended"
}

data class DshScheduleDelivery(
    val scheduledAt: String,
    val deliveredAt: String,
    val messageId: String,
    val targetSessionId: String
)

data class DshAccountNotificationAction(
    val label: String,
    val isPrimary: Boolean = false,
    val targetType: String = "dismiss",
    val targetUrl: String? = null
)

data class DshAccountNotification(
    val id: String,
    val title: String,
    val body: String,
    val createdAt: String = "",
    val displayUntil: String? = null,
    val actions: List<DshAccountNotificationAction> = emptyList()
)

data class DshAccountAlert(
    val kind: Kind,
    val message: String
) {
    enum class Kind { QUOTA_EXHAUSTED, SESSION_EXPIRED, SIGN_IN_REQUIRED }
}

data class DshSessionReadState(
    val sessionId: String,
    val completedTurn: Int = 0,
    val failed: Boolean = false,
    val readTurn: Int = 0,
    val manualUnread: Boolean = false
) {
    val isUnread: Boolean get() = manualUnread || completedTurn > readTurn
}

sealed interface DshSessionReadFrame {
    data class Baseline(val items: List<DshSessionReadState>) : DshSessionReadFrame
    data class Changed(val state: DshSessionReadState) : DshSessionReadFrame
}

enum class DshTrajectoryKind {
    USER, CONTEXT, ASSISTANT, TOOL, COMPACTED, ERROR
}

data class DshTrajectoryRecord(
    val index: Int,
    val turn: Int,
    val seq: Int,
    val kind: DshTrajectoryKind,
    val title: String,
    val detail: String = "",
    val thinking: String? = null,
    val startedAtMs: Long? = null,
    val durationMs: Long? = null,
    val ttftMs: Long? = null,
    val decodeTokPerSec: Double? = null,
    val inputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
    val outputTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val isError: Boolean = false,
    val toolName: String? = null,
    val callId: String? = null
)

data class DshTurnLedgerRow(
    val turn: Int,
    val userPromptPreview: String,
    val startedAtMs: Long?,
    val totalDurationMs: Long,
    val modelDurationMs: Long,
    val toolDurationMs: Long,
    val ttftMs: Long?,
    val assistantCalls: Int,
    val toolCalls: Int,
    val errorCount: Int,
    val inputTokens: Long,
    val cacheReadTokens: Long,
    val outputTokens: Long,
    val reasoningTokens: Long
)

data class DshToolTimingRow(
    val toolName: String,
    val callCount: Int,
    val errorCount: Int,
    val totalDurationMs: Long,
    val avgDurationMs: Long,
    val maxDurationMs: Long
)

data class DshTrajectorySnapshot(
    val records: List<DshTrajectoryRecord> = emptyList(),
    val turnLedger: List<DshTurnLedgerRow> = emptyList(),
    val toolLedger: List<DshToolTimingRow> = emptyList(),
    val totalModelDurationMs: Long = 0L,
    val totalToolDurationMs: Long = 0L,
    val avgTtftMs: Long? = null,
    val avgDecodeTokPerSec: Double? = null,
    val totalInputTokens: Long = 0L,
    val totalCacheReadTokens: Long = 0L,
    val totalOutputTokens: Long = 0L,
    val totalReasoningTokens: Long = 0L
) {
    val isEmpty: Boolean get() = records.isEmpty()
    val totalActiveDurationMs: Long get() = totalModelDurationMs + totalToolDurationMs
}
