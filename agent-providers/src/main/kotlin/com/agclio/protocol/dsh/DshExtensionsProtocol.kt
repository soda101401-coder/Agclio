package com.agclio.protocol.dsh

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

    fun decodePluginOperationResult(element: JsonElement): DshPluginOperationResult =
        runCatching { DshProtocol.json.decodeFromJsonElement<DshPluginOperationResult>(element) }
            .getOrElse { DshPluginOperationResult(applied = false, errorCode = "unconfirmed", errorMessage = "DSH plugin operation receipt was not confirmed") }

    fun decodePluginRegistries(element: JsonElement): DshPluginRegistries =
        runCatching { DshProtocol.json.decodeFromJsonElement<DshPluginRegistries>(element) }
            .getOrElse { DshPluginRegistries() }

    fun decodeMarketIndexes(element: JsonElement): List<DshMarketIndexSummary> =
        decodeList(element)

    fun decodeMarketSearchResults(element: JsonElement): List<DshMarketPlugin> =
        decodeList(element, "entries", "plugins", "items")

    fun decodeMcpServerViews(element: JsonElement): List<DshMcpServerView> =
        decodeList(element)

    fun decodeMcpProbeResult(element: JsonElement): DshMcpProbeResult =
        runCatching { DshProtocol.json.decodeFromJsonElement<DshMcpProbeResult>(element) }
            .getOrElse { DshMcpProbeResult(ok = false, errorMessage = "无效响应") }

    fun decodeSettingsNamespaces(element: JsonElement): List<DshSettingsNamespace> {
        val rows = element as? JsonArray ?: throw DshProtocolException("DSH settings receipt was not confirmed")
        return runCatching { DshProtocol.json.decodeFromJsonElement<List<DshSettingsNamespace>>(rows) }
            .getOrElse { throw DshProtocolException("DSH settings receipt was not confirmed", it) }
    }

    fun decodeSettingsNamespace(element: JsonElement): DshSettingsNamespace? =
        runCatching { DshProtocol.json.decodeFromJsonElement<DshSettingsNamespace>(element) }.getOrNull()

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
