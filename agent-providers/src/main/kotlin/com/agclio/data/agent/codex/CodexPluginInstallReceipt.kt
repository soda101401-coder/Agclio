package com.agclio.data.agent.codex

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

enum class CodexPluginReceiptAvailability {
    STAGED, PROJECT_ENABLED_UNCONFIRMED, NATIVE_INSTALLED_SOURCE_UNCONFIRMED, NATIVE_INSTALLED,
}

@ConsistentCopyVisibility
data class CodexPluginInstallReceipt internal constructor(
    val receiptId: String,
    val owner: CodexExtensionReceiptOwner,
    val pluginId: String,
    val pluginName: String,
    val marketplacePath: String,
    val nativeSourcePath: String,
    val marketplaceRegistered: Boolean,
    val availability: CodexPluginReceiptAvailability,
)

internal fun decodeCodexPluginInstallReceipt(ext: JsonObject, owner: CodexExtensionReceiptOwner): CodexPluginInstallReceipt? {
    val (receipt, id) = scopedExtensionReceipt(ext, owner) ?: return null
    if (receipt.receiptScalar("action") != "plugin_install" || receipt["stageConfirmed"] != JsonPrimitive(true)) return null
    val registered = when (receipt["marketplaceRegistered"]) {
        JsonPrimitive(true) -> true
        JsonPrimitive(false) -> false
        else -> return null
    }
    fun flag(key: String): Boolean? = (receipt[key] as? JsonPrimitive)?.booleanOrNull
    val enabled = flag("projectConfigEnabled") ?: return null
    val inventory = flag("nativeInventoryConfirmed") ?: return null
    val refreshed = flag("nativeRefreshConfirmed")
    val successful = flag("success") ?: return null
    val plugin = receipt["plugin"] as? JsonObject ?: return null
    val nativeEnabled = plugin["installed"] == JsonPrimitive(true) && plugin["enabled"] == JsonPrimitive(true)
    val availability = when (receipt.receiptScalar("availability")) {
        "staged" -> if (!successful && !enabled && !inventory) CodexPluginReceiptAvailability.STAGED else return null
        "project-enabled-unconfirmed" -> if (!successful && registered && enabled && !inventory) CodexPluginReceiptAvailability.PROJECT_ENABLED_UNCONFIRMED else return null
        "native-installed-source-unconfirmed" -> if (!successful && registered && enabled && inventory && nativeEnabled && refreshed == false)
            CodexPluginReceiptAvailability.NATIVE_INSTALLED_SOURCE_UNCONFIRMED else return null
        "native-installed" -> if (successful && registered && enabled && inventory && nativeEnabled && refreshed == true && flag("projectTrustConfirmed") == true)
            CodexPluginReceiptAvailability.NATIVE_INSTALLED else return null
        else -> return null
    }
    val pluginId = plugin.receiptScalar("id")?.takeIf(String::isNotBlank) ?: return null
    val name = plugin.receiptScalar("name")?.takeIf(String::isNotBlank) ?: return null
    val root = owner.cwd.trimEnd('/')
    val market = plugin.receiptScalar("marketplacePath")?.takeIf { it == "$root/.agents/plugins/marketplace.json" } ?: return null
    val relativeSource = plugin.receiptScalar("sourcePath")?.takeIf {
        it.isNotBlank() && !it.startsWith("/") && it.split('/').all { part -> part.isNotEmpty() && part != "." && part != ".." }
    } ?: return null
    if (plugin.receiptScalar("sourceVersion")?.matches(extensionReceiptSha256) != true) return null
    return CodexPluginInstallReceipt(id, owner, pluginId, name, market, "$root/$relativeSource", registered, availability)
}
