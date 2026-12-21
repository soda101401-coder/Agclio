package ai.antigem.protocol.dsh

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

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
        val receipt = element as? JsonObject ?: return DshPluginOperationResult(applied = true)
        // updateBundle reports the target operation in result; restore only describes the previous version.
        val obj = (receipt["result"] as? JsonObject)?.takeIf { "application" in it } ?: receipt
        val application = obj.str("application")
        val status = obj.str("status")
        val errorObj = obj["error"] as? JsonObject
        val applied = when {
            application != null -> application == "applied" || application == "restart-required"
            status != null -> status.equals("applied", ignoreCase = true) || status.equals("ok", ignoreCase = true)
            obj.bool("applied") != null -> obj.bool("applied") == true
            errorObj != null -> false
            else -> true
        }
        val restartObj = obj["restart"] as? JsonObject
        return DshPluginOperationResult(
            applied = applied,
            restartRequired = if (application != null) application == "restart-required"
                else obj.bool("restartRequired") == true || restartObj != null || status == "restart-required",
            restartReason = obj.str("restartReason") ?: restartObj?.str("reason"),
            errorCode = errorObj?.str("code") ?: obj.str("code"),
            errorMessage = errorObj?.str("diagnostic") ?: errorObj?.str("message")
                ?: obj.str("message") ?: obj.str("diagnostic")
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
        val tools = ((obj["toolNames"] as? JsonArray) ?: (obj["tools"] as? JsonArray))?.mapNotNull { el ->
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
        val writable = (element as? JsonObject)?.bool("writable") != false
        return arr.mapNotNull { entry ->
            decodeSettingsNamespace(entry)?.let { if (writable) it else it.copy(writable = false) }
        }
    }

    fun decodeSettingsNamespace(element: JsonElement): DshSettingsNamespace? {
        val obj = element as? JsonObject ?: return null
        val ns = obj.str("ns") ?: obj.str("namespace") ?: obj.str("id") ?: return null
        return DshSettingsNamespace(
            ns = ns,
            revision = obj.int("revision"),
            value = obj["value"] as? JsonObject ?: JsonObject(emptyMap()),
            base = obj["base"] as? JsonObject,
            user = obj["user"] as? JsonObject,
            writable = obj.bool("writable") != false
        )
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

    fun decodeProviderList(element: JsonElement): List<DshProviderInfo> =
        decodeProviderListInternal(element)

    fun decodeConfigurableProviders(element: JsonElement): List<DshConfigurableProvider> =
        decodeConfigurableProvidersInternal(element)

    fun decodeDiscoveredModels(element: JsonElement): List<DshDiscoveredModel> =
        decodeDiscoveredModelsInternal(element)

    fun decodeCredentialMap(element: JsonElement): Map<String, DshCredentialInfo> =
        decodeCredentialMapInternal(element)

    fun decodeGoalState(element: JsonElement?): DshGoalState? =
        decodeGoalStateInternal(element)

    fun decodeAgentTeamState(element: JsonElement?): DshAgentTeamState? =
        decodeAgentTeamStateInternal(element)

    fun decodeJobOutputFrame(element: JsonElement?): DshJobOutputFrame? =
        decodeJobOutputFrameInternal(element)

    fun decodeConnectorAccounts(element: JsonElement?): List<DshConnectorAccount> =
        decodeConnectorAccountsInternal(element)

    fun decodeSessionRefCandidates(element: JsonElement?): List<DshSessionRefCandidate> =
        decodeSessionRefCandidatesInternal(element)

    fun decodeScheduleCatalog(element: JsonElement?): List<DshScheduleEntry> =
        decodeScheduleCatalogInternal(element)

    fun decodeScheduleEntry(element: JsonElement?): DshScheduleEntry? =
        decodeScheduleEntryInternal(element)

    fun decodeScheduleCleanupCount(element: JsonElement?): Int? =
        decodeScheduleCleanupCountInternal(element)

    fun decodeScheduleHistory(element: JsonElement?): List<DshScheduleDelivery> =
        decodeScheduleHistoryInternal(element)

    fun decodeAccountNotifications(element: JsonElement?): List<DshAccountNotification> =
        decodeAccountNotificationsInternal(element)

    fun decodeSessionReadFrame(element: JsonElement?): DshSessionReadFrame? =
        decodeSessionReadFrameInternal(element)
}

internal fun localizedText(el: JsonElement?): String? = when (el) {
    null, JsonNull -> null
    is JsonPrimitive -> el.contentOrNull?.takeIf { it.isNotBlank() }
    is JsonObject -> el.str("zh") ?: el.str("zh-CN") ?: el.str("en") ?: el.values.firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
    else -> null
}
