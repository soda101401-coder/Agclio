package ai.antigem.data.preferences

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

/**
 * Per-conversation model selections for Antigravity chats. Capped at [MAX_ENTRIES] most-recently-updated
 * entries so the persisted map stays bounded across long-lived installations.
 */
object AgyChatModelPrefs {
    private const val PREFS_NAME = "agy_chat_models"
    private const val LEGACY_PREFS_NAME = "agy_backend_prefs_v1"
    private const val KEY_MODELS = "chat_models_v1"
    private const val MAX_ENTRIES = 500

    private var sp: SharedPreferences? = null
    private val cache = LinkedHashMap<String, String>()

    private fun ensureInitLocked(context: Context): SharedPreferences {
        sp?.let { return it }
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sp = prefs
        val raw = prefs.getString(KEY_MODELS, null)
            ?: appCtx.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_MODELS, null)
                ?.also { legacy -> prefs.edit().putString(KEY_MODELS, legacy).apply() }
        if (!raw.isNullOrBlank()) {
            runCatching {
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val chatId = keys.next()
                    val modelId = obj.optString(chatId, "")
                    if (chatId.isNotBlank() && modelId.isNotBlank()) {
                        cache[chatId] = modelId
                    }
                }
                trimLocked()
            }
        }
        return prefs
    }

    @Synchronized
    fun loadAll(context: Context): Map<String, String> {
        ensureInitLocked(context)
        return LinkedHashMap(cache)
    }

    @Synchronized
    fun put(context: Context, id: String, modelId: String) {
        if (id.isBlank() || modelId.isBlank()) return
        val prefs = ensureInitLocked(context)
        if (cache[id] == modelId) return
        cache.remove(id)
        cache[id] = modelId
        trimLocked()
        persistLocked(prefs)
    }

    @Synchronized
    fun remove(context: Context, id: String) {
        if (id.isBlank()) return
        val prefs = ensureInitLocked(context)
        if (cache.remove(id) != null) {
            persistLocked(prefs)
        }
    }

    private fun trimLocked() {
        while (cache.size > MAX_ENTRIES) {
            val oldest = cache.entries.iterator().next().key
            cache.remove(oldest)
        }
    }

    private fun persistLocked(prefs: SharedPreferences) {
        runCatching {
            val obj = JSONObject()
            for ((k, v) in cache) obj.put(k, v)
            prefs.edit().putString(KEY_MODELS, obj.toString()).apply()
        }
    }
}
