package com.agclio.data.local

import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Device-private counts are read from Rust. This client neither observes nor meters chat. */
class DeviceTokenUsage private constructor(
    private val app: Context,
    private val profile: String,
    private val owner: RustLocalBridge.Session,
) {
    data class Counter(val value: Long?, val observedReceipts: Long)
    data class Cost(val currency: String, val reportedByNative: Boolean, val amount: Double, val observedReceipts: Long)
    data class Totals(
        val receipts: Long,
        val grossTotal: Counter,
        val grossInput: Counter,
        val grossOutput: Counter,
        val uncachedInput: Counter,
        val cacheReadInput: Counter,
        val cacheWriteInput: Counter,
        val visibleOutput: Counter,
        val reasoningOutput: Counter,
        val nativeRequests: Counter,
        val costs: List<Cost>,
    )
    data class Privacy(val generation: Long, val collectingSinceMs: Long?, val legacyAvailable: Boolean = false)
    data class PrivacyChange(val privacy: Privacy, val cleanupPending: Boolean)
    enum class ConsentAction(internal val operation: String) {
        ENABLE("enable"), DISABLE("disable"), CLEAR("clear")
    }
    data class Selection(val provider: String, val modelId: String? = null, val unidentifiedModel: Boolean = false)
    data class ModelRow(val provider: String, val model: String?, val totals: Totals)
    data class Period(
        val boundariesMs: List<Long>,
        val windows: List<Totals>,
        val total: Totals,
        val providers: Map<String, Totals>,
        val modelRows: List<ModelRow>,
    )
    data class PreviousLedgerPage(val buckets: JSONArray, val nextOffset: Long?)

    suspend fun privacy(): Privacy = command("status").let {
        it.getJSONObject("privacy").privacy().copy(legacyAvailable = it.getBoolean("legacyAvailable"))
    }
    suspend fun changePrivacy(action: ConsentAction, expectedGeneration: Long): PrivacyChange {
        val result = command(action.operation) { put("expectedGeneration", expectedGeneration) }.getJSONObject("receipt")
        return PrivacyChange(result.getJSONObject("state").privacy(), result.getBoolean("cleanupPending"))
    }
    suspend fun retryClearCleanup() {
        command("retryClearCleanup")
    }

    suspend fun period(boundariesMs: List<Long>, selection: Selection? = null): Period {
        require(boundariesMs.size in 2..402 && boundariesMs.zipWithNext().all { (start, end) -> start < end })
        val payload = command("period") {
            put("boundariesMs", JSONArray(boundariesMs))
            selection?.let {
                put("selection", JSONObject().put("provider", it.provider)
                    .put("modelId", it.modelId ?: JSONObject.NULL)
                    .put("unidentifiedModel", it.unidentifiedModel))
            }
        }.getJSONObject("summary")
        val providers = payload.getJSONObject("providers")
        return Period(
            boundariesMs = payload.getJSONArray("boundariesMs").items { i -> getLong(i) },
            windows = payload.getJSONArray("windows").items { i -> getJSONObject(i).totals() },
            total = payload.getJSONObject("total").totals(),
            providers = providers.keys().asSequence().associateWith { providers.getJSONObject(it).totals() },
            modelRows = payload.getJSONArray("byModel").items { i ->
                val row = getJSONObject(i)
                ModelRow(row.getString("provider"), row.nullableString("model"), row.getJSONObject("totals").totals())
            },
        )
    }

    suspend fun previousLedger(firstDay: String, lastDay: String, offset: Long = 0): PreviousLedgerPage {
        val page = command("legacyHistory") {
            put("firstDay", firstDay)
            put("lastDay", lastDay)
            put("offset", offset)
        }.getJSONObject("legacy")
        check(page.getString("scope") == "previous-device") { "Legacy usage scope mismatch" }
        return PreviousLedgerPage(page.getJSONArray("buckets"), page.nullableLong("nextOffset"))
    }

    private suspend fun command(operation: String, args: JSONObject.() -> Unit = {}): JSONObject {
        pinned()
        return owner.deviceTokenUsage(profile, JSONObject().put("operation", operation).apply(args)).also { pinned() }
    }

    private fun pinned() {
        check(!AuthPreferences.isRemoteEndpoint() && AgentPersistentStorage.configuredProfile(app) == profile &&
            LocalServerManager.isCurrentRustHost(owner)) { "Local usage statistics owner changed; refresh" }
    }

    companion object {
        suspend fun fetchPricingCatalog(force: Boolean = false): String? {
            if (AuthPreferences.isRemoteEndpoint()) return null
            return LocalServerManager.activeRustHost()?.pricingCatalog(refresh = true, force = force)
        }

        suspend fun openIfRunning(context: Context): DeviceTokenUsage? {
            val app = context.applicationContext
            if (AuthPreferences.isRemoteEndpoint()) return null
            val owner = LocalServerManager.activeRustHost() ?: return null
            if ("device-token-usage-v1" !in owner.capabilities) return null
            return DeviceTokenUsage(app, AgentPersistentStorage.configuredProfile(app), owner).also { it.pinned() }
        }

        suspend fun open(context: Context): DeviceTokenUsage {
            val app = context.applicationContext
            check(!AuthPreferences.isRemoteEndpoint()) { "Device usage statistics are a local setting" }
            val profile = AgentPersistentStorage.configuredProfile(app)
            val owner = LocalServerManager.ensureRustHost(app)
            check("device-token-usage-v1" in owner.capabilities) { "This Rust host does not expose device usage statistics" }
            return DeviceTokenUsage(app, profile, owner).also { it.pinned() }
        }

        private fun JSONObject.privacy(): Privacy {
            val consent = getJSONObject("consent")
            return Privacy(consent.getLong("generation"), consent.nullableLong("collectSinceMs"))
        }

        private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)
        private fun JSONObject.nullableLong(key: String): Long? = if (isNull(key)) null else optString(key).toLongOrNull()
        private inline fun <T> JSONArray.items(item: JSONArray.(Int) -> T): List<T> = List(length()) { item(it) }
        private fun JSONObject.counter(key: String): Counter = getJSONObject(key).let {
            Counter(it.nullableLong("value"), it.getLong("observed"))
        }
        private fun JSONObject.totals(): Totals = Totals(
            getLong("receipts"), counter("grossTotal"), counter("grossInput"), counter("grossOutput"),
            counter("uncachedInput"), counter("cacheReadInput"), counter("cacheWriteInput"),
            counter("visibleOutput"), counter("reasoningOutput"), counter("nativeRequests"),
            getJSONArray("money").items { i ->
                val row = getJSONObject(i)
                Cost(row.getString("currency"), row.getString("kind") == "reported",
                    row.getDouble("amount"), row.getLong("observed"))
            },
        )
    }
}
