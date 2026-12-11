package ai.antigem.data.agent.agy

import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight SharedPreferences boot cache for AGY so the chat UI can display
 * the last known model catalog, default selection, and user email immediately
 * while the local AGY Hub and Language Server cold-start in the background.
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
            val arr = JSONArray()
            models.take(MAX_CACHED_MODELS).forEach { m ->
                arr.put(
                    JSONObject()
                        .put("id", m.id)
                        .put("displayName", m.displayName)
                        .put("family", m.family.name)
                        .put("supportsThinking", m.supportsThinking)
                        .put("description", m.description)
                        .put("isDefault", m.isDefault)
                        .put("key", m.key)
                        .put("baseName", m.baseName)
                        .put("tier", m.tier ?: JSONObject.NULL)
                        .put("supportsImages", m.supportsImages ?: JSONObject.NULL)
                        .put("nativeMaxTokens", m.nativeMaxTokens ?: JSONObject.NULL)
                        .put("nativeMaxOutputTokens", m.nativeMaxOutputTokens ?: JSONObject.NULL)
                )
            }
            val root = JSONObject()
                .put("selectedModelId", selectedModelId)
                .put("models", arr)
            prefs.edit().putString("catalog:$origin", root.toString()).apply()
        }
    }

    fun loadCatalog(origin: String): CachedCatalog? = runCatching {
        val raw = prefs.getString("catalog:$origin", null) ?: return null
        val root = JSONObject(raw)
        val arr = root.optJSONArray("models") ?: return null
        val models = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
                val family = runCatching {
                    ModelFamily.valueOf(o.optString("family", ModelFamily.GEMINI.name))
                }.getOrDefault(ModelFamily.GEMINI)
                add(
                    AiModel(
                        id = id,
                        displayName = o.optString("displayName", id),
                        family = family,
                        supportsThinking = o.optBoolean("supportsThinking", false),
                        description = o.optString("description", ""),
                        isDefault = o.optBoolean("isDefault", false),
                        key = o.optString("key", ""),
                        baseName = o.optString("baseName", ""),
                        tier = if (o.isNull("tier")) null else o.optString("tier").takeIf { it.isNotBlank() },
                        supportsImages = if (o.isNull("supportsImages")) null else o.optBoolean("supportsImages"),
                        nativeMaxTokens = if (o.isNull("nativeMaxTokens")) null else o.optInt("nativeMaxTokens").takeIf { it > 0 },
                        nativeMaxOutputTokens = if (o.isNull("nativeMaxOutputTokens")) null else o.optInt("nativeMaxOutputTokens").takeIf { it > 0 }
                    )
                )
            }
        }
        if (models.isEmpty()) return null
        CachedCatalog(
            models = models,
            selectedModelId = root.optString("selectedModelId", "")
        )
    }.getOrNull()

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
    }

    companion object {
        private const val PREFS_NAME = "agy_boot_cache_v1"
        private const val MAX_CACHED_MODELS = 100
    }
}
