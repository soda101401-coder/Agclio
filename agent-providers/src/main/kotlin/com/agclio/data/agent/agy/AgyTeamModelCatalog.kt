package com.agclio.data.agent.agy

import com.agclio.data.session.ProviderControlCatalogResponse
import com.agclio.data.session.ProviderId
import com.agclio.data.session.SessionRuntimeJson
import com.agclio.domain.model.AiModel
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/** Reuse Rust's persisted native account/profile/runtime/inventory-scoped catalog.
 * Only a missing or expired receipt performs live discovery; no local cache is created. */
internal suspend fun readScopedAgyTeamModels(
    profile: String,
    current: () -> Boolean,
    requiredModelId: String? = null,
    read: suspend (cacheOnly: Boolean) -> ProviderControlCatalogResponse,
): List<AiModel>? {
    fun models(receipt: ProviderControlCatalogResponse): List<AiModel>? {
        if (!receipt.success || receipt.profile != profile || receipt.catalog.provider != ProviderId.AGY ||
            receipt.source !in setOf("native", "atRestCached")) return null
        val rows = (receipt.catalog.nativeExt as? JsonObject)?.get("models") ?: return null
        return runCatching { SessionRuntimeJson.decodeFromJsonElement<List<AiModel>>(rows) }.getOrNull()
    }
    if (!current()) return null
    val cached = try { read(true) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    if (!current()) return null
    val cachedModels = cached?.let(::models)
    val required = requiredModelId?.trim()?.takeIf(String::isNotEmpty)
    fun containsRequired(rows: List<AiModel>) = required == null || rows.any { it.id == required }
    if (!cachedModels.isNullOrEmpty() && cached?.freshness == "fresh" && containsRequired(cachedModels)) return cachedModels
    // Rust's own five-minute freshness policy decides when refresh is due;
    // the normal live endpoint can return the same account-scoped last receipt
    // if its native RPC fails. Never introduce a second TTL or local cache.
    val receipt = try { read(false) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return null }
    if (!current()) return null
    val live = models(receipt) ?: return null
    // Only a native response can establish that an explicitly selected ID is absent.
    // A stale fallback after a failed RPC is not evidence of model removal.
    if (required != null && !containsRequired(live) && receipt.source != "native") return null
    return live
}
