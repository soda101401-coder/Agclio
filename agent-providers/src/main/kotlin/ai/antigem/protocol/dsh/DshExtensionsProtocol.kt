package ai.antigem.protocol.dsh

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull

// ── Thin Canonical DTO Decoders (wire normalization lives in Rust protocols/dsh_dtos.rs) ──

object DshExtensionsProtocol {

    private inline fun <reified T> decodeList(element: JsonElement?, vararg wrapKeys: String): List<T> {
        val arr = when (element) {
            is JsonArray -> element
            is JsonObject -> wrapKeys.firstNotNullOfOrNull { element[it] as? JsonArray }
            else -> null
        } ?: return emptyList()
        return arr.mapNotNull { runCatching { DshProtocol.json.decodeFromJsonElement<T>(it) }.getOrNull() }
    }

    fun decodePluginBundles(element: JsonElement): List<DshPluginBundle> =
        decodeList(element)

    fun decodePluginEntries(element: JsonElement): List<DshPluginEntry> =
        decodeList(element)

    fun decodePluginOperationResult(element: JsonElement): DshPluginOperationResult {
        val receipt = element as? JsonObject ?: return DshPluginOperationResult(applied = true)
        if ("applied" in receipt && "application" !in receipt && "result" !in receipt && "restart" !in receipt && "error" !in receipt && "status" !in receipt) {
            return runCatching { DshProtocol.json.decodeFromJsonElement<DshPluginOperationResult>(receipt) }
                .getOrElse { DshPluginOperationResult(applied = false, errorMessage = it.message) }
        }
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
            errorCode = errorObj?.str("code") ?: obj.str("errorCode") ?: obj.str("code"),
            errorMessage = errorObj?.str("diagnostic") ?: errorObj?.str("message")
                ?: obj.str("errorMessage") ?: obj.str("message") ?: obj.str("diagnostic")
        )
    }

    fun decodePluginRegistries(element: JsonElement): DshPluginRegistries =
        runCatching { DshProtocol.json.decodeFromJsonElement<DshPluginRegistries>(element) }
            .getOrElse { DshPluginRegistries() }

    fun decodeMarketIndexes(element: JsonElement): List<DshMarketIndexSummary> =
        decodeList(element)

    fun decodeMarketSearchResults(element: JsonElement): List<DshMarketPlugin> =
        decodeList(element, "entries", "plugins", "items")

    fun decodeMcpServerViews(element: JsonElement): List<DshMcpServerView> =
        decodeList(element)

    fun decodeMcpProbeResult(element: JsonElement): DshMcpProbeResult {
        val obj = element as? JsonObject ?: return DshMcpProbeResult(ok = false, errorMessage = "无效响应")
        if (("toolNames" in obj || "serverName" in obj || "errorMessage" in obj) && "serverInfo" !in obj && "error" !in obj && "tools" !in obj) {
            return runCatching { DshProtocol.json.decodeFromJsonElement<DshMcpProbeResult>(obj) }
                .getOrElse { DshMcpProbeResult(ok = false, errorMessage = it.message) }
        }
        val serverInfo = obj["serverInfo"] as? JsonObject
        val tools = ((obj["toolNames"] as? JsonArray) ?: (obj["tools"] as? JsonArray))?.mapNotNull { el ->
            when (el) {
                is JsonPrimitive -> el.contentOrNull
                is JsonObject -> el.str("name")
                else -> null
            }
        }.orEmpty()
        return DshMcpProbeResult(
            ok = obj.bool("ok") == true || obj.str("status") == "ok",
            stage = obj.str("stage"),
            serverName = serverInfo?.str("name"),
            serverVersion = serverInfo?.str("version"),
            toolNames = tools,
            errorMessage = obj.str("error") ?: (obj["error"] as? JsonObject)?.str("message")
                ?: obj.str("message") ?: obj.str("cleanupError")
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

    fun decodeCommands(element: JsonElement): List<DshSlashCommand> =
        decodeList(element, "commands", "items")

    fun decodeProviderList(element: JsonElement): List<DshProviderInfo> =
        decodeList(element)

    fun decodeConfigurableProviders(element: JsonElement): List<DshConfigurableProvider> =
        decodeList(element)

    fun decodeDiscoveredModels(element: JsonElement): List<DshDiscoveredModel> =
        decodeList(element)

    fun decodeCredentialMap(element: JsonElement): Map<String, DshCredentialInfo> {
        val obj = element as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, DshCredentialInfo>()
        for ((ref, v) in obj) {
            runCatching { DshProtocol.json.decodeFromJsonElement<DshCredentialInfo>(v) }
                .getOrNull()?.let { out[ref] = it }
        }
        return out
    }

    fun decodeGoalState(element: JsonElement?): DshGoalState? {
        val root = element as? JsonObject ?: return null
        val obj = (root["goal"] as? JsonObject) ?: root
        val id = obj.str("id")?.takeIf { it.isNotBlank() } ?: return null
        return DshGoalState(
            id = id,
            revision = obj.int("revision") ?: 0,
            objective = obj.str("objective").orEmpty(),
            phase = obj.str("phase") ?: "active",
            activation = obj.str("activation") ?: root.str("activation")
        )
    }

    fun decodeConnectorAccounts(element: JsonElement?): List<DshConnectorAccount> {
        val arr = when (element) {
            is JsonArray -> element
            is JsonObject -> element["accounts"] as? JsonArray ?: return emptyList()
            else -> return emptyList()
        }
        return arr.mapNotNull { item ->
            runCatching { DshProtocol.json.decodeFromJsonElement<DshConnectorAccount>(item) }.getOrNull()
                ?: (item as? JsonObject)?.str("key")?.takeIf { it.isNotBlank() }?.let { key ->
                    DshConnectorAccount(key = key, packageName = item.str("packageName")?.takeIf { it.isNotBlank() } ?: key)
                }
        }
    }

    fun decodeSessionRefCandidates(element: JsonElement?): List<DshSessionRefCandidate> =
        decodeList(element)

    fun decodeScheduleCatalog(element: JsonElement?): List<DshScheduleEntry> =
        decodeList(element, "items", "tasks")

    fun decodeScheduleEntry(element: JsonElement?): DshScheduleEntry? =
        element?.let { runCatching { DshProtocol.json.decodeFromJsonElement<DshScheduleEntry>(it) }.getOrNull() }

    fun decodeScheduleCleanupCount(element: JsonElement?): Int? {
        val obj = element as? JsonObject ?: return null
        return listOf("deleted", "deletedCount", "count").firstNotNullOfOrNull { field ->
            (obj[field] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 }
        }
    }

    fun decodeScheduleHistory(element: JsonElement?): List<DshScheduleDelivery> =
        decodeList(element, "items", "deliveries")

    fun decodeAccountNotifications(element: JsonElement?): List<DshAccountNotification> =
        decodeList(element, "notifications")
}

internal fun localizedText(el: JsonElement?): String? = when (el) {
    null, JsonNull -> null
    is JsonPrimitive -> el.contentOrNull?.takeIf { it.isNotBlank() }
    is JsonObject -> el.str("zh") ?: el.str("zh-CN") ?: el.str("en")
        ?: el.values.firstNotNullOfOrNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
    else -> null
}
