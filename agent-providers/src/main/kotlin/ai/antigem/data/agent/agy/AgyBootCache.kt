package ai.antigem.data.agent.agy

import ai.antigem.data.agent.AgentModelCatalogCache
import ai.antigem.data.agent.AgentModelCatalogCache.arrayValue
import ai.antigem.data.agent.AgentModelCatalogCache.asJsonObjectOrNull
import ai.antigem.data.agent.AgentModelCatalogCache.stringValue
import ai.antigem.data.remote.ModelCatalogBridgeClient
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Lightweight SharedPreferences boot cache for AGY so the chat UI can display
 * the last known model catalog, default selection, and user email immediately
 * while the local AGY Hub and Language Server cold-start in the background.
 *
 * When the Rust model-catalog-v1 service is active, writes are mirrored
 * asynchronously so callers can progressively switch to Rust-first reads.
 */
internal class AgyBootCache(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    data class CachedCatalog(
        val models: List<AiModel>,
        val selectedModelId: String
    )

    fun saveCatalog(origin: String, models: List<AiModel>, selectedModelId: String) {
        if (models.isEmpty()) return
        runCatching {
            val encoded = AgentModelCatalogCache.encodeModels(models, MAX_CACHED_MODELS)
            val root = buildJsonObject {
                put("selectedModelId", selectedModelId)
                put("models", encoded)
            }
            prefs.edit().putString("catalog:$origin", root.toString()).apply()
            ModelCatalogBridgeClient.localStorageScope()?.let { scope ->
                val providerKey = ModelCatalogBridgeClient.sanitizeProviderKey("agy", origin)
                val modelObjs = encoded.mapNotNull { it.asJsonObjectOrNull() }
                syncScope.launch {
                    ModelCatalogBridgeClient.upsertCatalog(
                        provider = providerKey,
                        models = modelObjs,
                        defaultModelId = selectedModelId.takeIf { it.isNotBlank() },
                        defaultFamily = ModelFamily.GEMINI.name,
                        maxCount = MAX_CACHED_MODELS,
                        scope = scope,
                    )
                }
            }
        }
    }

    fun loadCatalog(origin: String): CachedCatalog? = runCatching {
        val raw = prefs.getString("catalog:$origin", null) ?: return null
        val root = AgentModelCatalogCache.parseElement(raw)?.asJsonObjectOrNull() ?: return null
        val arr = root.arrayValue("models") ?: return null
        val models = arr.mapNotNull { item ->
            item.asJsonObjectOrNull()?.let { obj ->
                AgentModelCatalogCache.decodeModel(
                    obj = obj,
                    defaultFamily = ModelFamily.GEMINI,
                    defaultKey = { "" },
                )
            }
        }
        if (models.isEmpty()) return null
        CachedCatalog(
            models = models,
            selectedModelId = root.stringValue("selectedModelId").orEmpty()
        )
    }.getOrNull()

    suspend fun loadCatalogPreferRust(
        origin: String,
        scope: String? = ModelCatalogBridgeClient.localStorageScope(),
    ): CachedCatalog? {
        if (scope != null && ModelCatalogBridgeClient.canAttempt(scope)) {
            val providerKey = ModelCatalogBridgeClient.sanitizeProviderKey("agy", origin)
            val snapshot = ModelCatalogBridgeClient.getCatalog(providerKey, scope = scope).getOrNull()
            if (snapshot != null && snapshot.models.isNotEmpty()) {
                val models = snapshot.models.map { dto ->
                    dto.toAiModel(
                        defaultFamily = ModelFamily.GEMINI,
                        defaultKey = { "" },
                        defaultModelId = snapshot.defaultModelId,
                    )
                }
                return CachedCatalog(
                    models = models,
                    selectedModelId = snapshot.defaultModelId.orEmpty(),
                )
            }
        }
        return loadCatalog(origin)
    }

    fun saveUserEmail(origin: String, email: String) {
        if (email.isBlank()) return
        prefs.edit().putString("email:$origin", email).apply()
    }

    fun loadUserEmail(origin: String): String? =
        prefs.getString("email:$origin", null)?.takeIf { it.isNotBlank() }

    fun clearOrigin(origin: String) {
        prefs.edit()
            .remove("catalog:$origin")
            .remove("email:$origin")
            .apply()
        ModelCatalogBridgeClient.localStorageScope()?.let { scope ->
            val providerKey = ModelCatalogBridgeClient.sanitizeProviderKey("agy", origin)
            syncScope.launch {
                ModelCatalogBridgeClient.deleteCatalog(providerKey, scope = scope)
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "agy_boot_cache_v1"
        private const val MAX_CACHED_MODELS = 100
        private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
