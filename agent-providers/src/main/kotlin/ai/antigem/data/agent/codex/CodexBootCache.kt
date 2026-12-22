package ai.antigem.data.agent.codex

import ai.antigem.data.agent.AgentModelCatalogCache
import ai.antigem.data.agent.AgentModelCatalogCache.arrayValue
import ai.antigem.data.agent.AgentModelCatalogCache.asJsonObjectOrNull
import ai.antigem.data.agent.AgentModelCatalogCache.asStringOrNull
import ai.antigem.data.agent.AgentModelCatalogCache.objectValue
import ai.antigem.data.agent.AgentModelCatalogCache.stringValue
import ai.antigem.data.remote.ModelCatalogBridgeClient
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Lightweight SharedPreferences boot cache for Codex so the chat UI can display
 * the last known model catalog and reasoning effort options immediately while
 * `codex app-server` warms up or reconnects after idle eviction.
 *
 * When the Rust model-catalog-v1 service is active, writes are mirrored
 * asynchronously so callers can progressively switch to Rust-first reads.
 */
internal class CodexBootCache(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    data class CachedCatalog(
        val models: List<AiModel>,
        val efforts: Map<String, List<String>>,
        val effortDescriptions: Map<String, Map<String, String>>,
        val defaultEfforts: Map<String, String>
    )

    fun saveCatalog(
        origin: String,
        models: List<AiModel>,
        efforts: Map<String, List<String>>,
        effortDescriptions: Map<String, Map<String, String>>,
        defaultEfforts: Map<String, String>
    ) {
        if (models.isEmpty()) return
        runCatching {
            val arr = AgentModelCatalogCache.encodeModels(models, MAX_CACHED_MODELS) { m ->
                put("efforts", buildJsonArray { efforts[m.id].orEmpty().forEach { add(JsonPrimitive(it)) } })
                put("effortDescriptions", buildJsonObject {
                    effortDescriptions[m.id].orEmpty().forEach { (k, v) -> put(k, v) }
                })
                put("defaultEffort", defaultEfforts[m.id].orEmpty())
            }
            prefs.edit().putString("catalog:$origin", arr.toString()).apply()
            ModelCatalogBridgeClient.localStorageScope()?.let { scope ->
                val providerKey = ModelCatalogBridgeClient.sanitizeProviderKey("codex", origin)
                val modelObjs = arr.mapNotNull { it.asJsonObjectOrNull() }
                syncScope.launch {
                    ModelCatalogBridgeClient.upsertCatalog(
                        provider = providerKey,
                        models = modelObjs,
                        defaultFamily = ModelFamily.OTHER.name,
                        defaultBaseName = "OpenAI",
                        maxCount = MAX_CACHED_MODELS,
                        scope = scope,
                    )
                }
            }
        }
    }

    fun loadCatalog(origin: String): CachedCatalog? = runCatching {
        val raw = prefs.getString("catalog:$origin", null) ?: return null
        val arr = AgentModelCatalogCache.parseElement(raw) as? JsonArray ?: return null
        val models = mutableListOf<AiModel>()
        val efforts = linkedMapOf<String, List<String>>()
        val effortDescriptions = linkedMapOf<String, Map<String, String>>()
        val defaultEfforts = linkedMapOf<String, String>()
        for (item in arr) {
            val obj = item.asJsonObjectOrNull() ?: continue
            val model = AgentModelCatalogCache.decodeModel(
                obj = obj,
                defaultFamily = ModelFamily.OTHER,
                defaultKey = { it },
                defaultBaseName = "OpenAI",
            ) ?: continue
            models += model
            efforts[model.id] = obj.arrayValue("efforts")
                ?.mapNotNull { it.asStringOrNull()?.takeIf { s -> s.isNotBlank() } }
                .orEmpty()
            effortDescriptions[model.id] = obj.objectValue("effortDescriptions")
                ?.entries
                ?.mapNotNull { (k, v) -> v.asStringOrNull()?.takeIf { s -> s.isNotBlank() }?.let { k to it } }
                ?.toMap()
                .orEmpty()
            defaultEfforts[model.id] = obj.stringValue("defaultEffort").orEmpty()
        }
        if (models.isEmpty()) return null
        CachedCatalog(
            models = models,
            efforts = efforts,
            effortDescriptions = effortDescriptions,
            defaultEfforts = defaultEfforts
        )
    }.getOrNull()

    suspend fun loadCatalogPreferRust(origin: String): CachedCatalog? {
        val scope = ModelCatalogBridgeClient.localStorageScope()
        if (scope != null) {
            val providerKey = ModelCatalogBridgeClient.sanitizeProviderKey("codex", origin)
            val snapshot = ModelCatalogBridgeClient.getCatalog(providerKey, scope = scope).getOrNull()
            if (snapshot != null && snapshot.models.isNotEmpty()) {
                val models = mutableListOf<AiModel>()
                val efforts = linkedMapOf<String, List<String>>()
                val effortDescriptions = linkedMapOf<String, Map<String, String>>()
                val defaultEfforts = linkedMapOf<String, String>()
                for (dto in snapshot.models) {
                    val model = dto.toAiModel(
                        defaultFamily = ModelFamily.OTHER,
                        defaultKey = { it },
                        defaultBaseName = "OpenAI",
                        defaultModelId = snapshot.defaultModelId,
                    )
                    models += model
                    val extraEfforts = (dto.extra["efforts"] as? JsonArray)
                        ?.mapNotNull { it.asStringOrNull()?.takeIf { s -> s.isNotBlank() } }
                        .orEmpty()
                    efforts[model.id] = extraEfforts
                    val extraDesc = (dto.extra["effortDescriptions"] as? JsonObject)
                        ?.entries
                        ?.mapNotNull { (k, v) -> v.asStringOrNull()?.takeIf { s -> s.isNotBlank() }?.let { k to it } }
                        ?.toMap()
                        .orEmpty()
                    effortDescriptions[model.id] = extraDesc
                    defaultEfforts[model.id] = dto.extra["defaultEffort"]?.asStringOrNull().orEmpty()
                }
                if (models.isNotEmpty()) {
                    return CachedCatalog(
                        models = models,
                        efforts = efforts,
                        effortDescriptions = effortDescriptions,
                        defaultEfforts = defaultEfforts,
                    )
                }
            }
        }
        return loadCatalog(origin)
    }

    companion object {
        private const val PREFS_NAME = "codex_boot_cache_v1"
        private const val MAX_CACHED_MODELS = 100
        private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
