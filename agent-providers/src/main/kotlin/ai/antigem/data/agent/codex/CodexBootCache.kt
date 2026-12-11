package ai.antigem.data.agent.codex

import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight SharedPreferences boot cache for Codex so the chat UI can display
 * the last known model catalog and reasoning effort options immediately while
 * `codex app-server` warms up or reconnects after idle eviction.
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
            val arr = JSONArray()
            models.take(MAX_CACHED_MODELS).forEach { m ->
                val effortArr = JSONArray().apply { efforts[m.id].orEmpty().forEach { put(it) } }
                val descObj = JSONObject().apply {
                    effortDescriptions[m.id].orEmpty().forEach { (k, v) -> put(k, v) }
                }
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
                        .put("supportsImages", m.supportsImages ?: JSONObject.NULL)
                        .put("efforts", effortArr)
                        .put("effortDescriptions", descObj)
                        .put("defaultEffort", defaultEfforts[m.id].orEmpty())
                )
            }
            prefs.edit().putString("catalog:$origin", arr.toString()).apply()
        }
    }

    fun loadCatalog(origin: String): CachedCatalog? = runCatching {
        val raw = prefs.getString("catalog:$origin", null) ?: return null
        val arr = JSONArray(raw)
        val models = mutableListOf<AiModel>()
        val efforts = linkedMapOf<String, List<String>>()
        val effortDescriptions = linkedMapOf<String, Map<String, String>>()
        val defaultEfforts = linkedMapOf<String, String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
            val family = runCatching {
                ModelFamily.valueOf(o.optString("family", ModelFamily.OTHER.name))
            }.getOrDefault(ModelFamily.OTHER)
            models += AiModel(
                id = id,
                displayName = o.optString("displayName", id),
                family = family,
                supportsThinking = o.optBoolean("supportsThinking", false),
                description = o.optString("description", ""),
                isDefault = o.optBoolean("isDefault", false),
                key = o.optString("key", id),
                baseName = o.optString("baseName", "OpenAI"),
                supportsImages = if (o.isNull("supportsImages")) null else o.optBoolean("supportsImages")
            )
            val effortArr = o.optJSONArray("efforts")
            efforts[id] = buildList {
                if (effortArr != null) {
                    for (j in 0 until effortArr.length()) {
                        effortArr.optString(j).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            val descObj = o.optJSONObject("effortDescriptions")
            effortDescriptions[id] = buildMap {
                if (descObj != null) {
                    val keys = descObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        descObj.optString(k).takeIf { it.isNotBlank() }?.let { put(k, it) }
                    }
                }
            }
            defaultEfforts[id] = o.optString("defaultEffort", "")
        }
        if (models.isEmpty()) return null
        CachedCatalog(
            models = models,
            efforts = efforts,
            effortDescriptions = effortDescriptions,
            defaultEfforts = defaultEfforts
        )
    }.getOrNull()

    companion object {
        private const val PREFS_NAME = "codex_boot_cache_v1"
        private const val MAX_CACHED_MODELS = 100
    }
}
