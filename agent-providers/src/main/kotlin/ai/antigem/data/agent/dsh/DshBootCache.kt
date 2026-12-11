package ai.antigem.data.agent.dsh

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.Conversation
import ai.antigem.protocol.dsh.DshAccountBalance
import ai.antigem.protocol.dsh.DshAccountProfile
import ai.antigem.protocol.dsh.DshAccountWallet
import ai.antigem.protocol.dsh.DshAgentPreset
import ai.antigem.protocol.dsh.DshModelCatalog
import ai.antigem.protocol.dsh.DshModelSelection
import ai.antigem.protocol.dsh.DshModelSpec
import ai.antigem.protocol.dsh.DshPermissionPreset
import ai.antigem.protocol.dsh.DshProviderCatalog
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight SharedPreferences boot cache for DSH so the UI can immediately display
 * the last known model catalog, presets, session list, and account profile/balance
 * while the on-device `dsh web` daemon warms up in the background.
 */
internal class DshBootCache(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    data class CachedPermissionPresets(
        val presets: List<DshPermissionPreset>,
        val defaultId: String?
    )

    data class CachedAccount(
        val profile: DshAccountProfile?,
        val balance: DshAccountBalance?
    )

    fun saveModelCatalog(origin: String, catalog: DshModelCatalog) {
        if (catalog.providers.isEmpty()) return
        runCatching {
            val providersJson = JSONArray()
            catalog.providers.forEach { p ->
                val modelsJson = JSONArray()
                p.models.take(MAX_CACHED_MODELS_PER_PROVIDER).forEach { m ->
                    val efforts = JSONArray().apply { m.reasoningEfforts.forEach { put(it) } }
                    modelsJson.put(
                        JSONObject()
                            .put("providerId", m.providerId)
                            .put("providerName", m.providerName)
                            .put("modelId", m.modelId)
                            .put("displayName", m.displayName)
                            .put("contextWindow", m.contextWindow ?: JSONObject.NULL)
                            .put("maxOutputTokens", m.maxOutputTokens ?: JSONObject.NULL)
                            .put("reasoningEfforts", efforts)
                            .put("defaultReasoningEffort", m.defaultReasoningEffort ?: JSONObject.NULL)
                            .put("supportsImages", m.supportsImages ?: JSONObject.NULL)
                    )
                }
                providersJson.put(
                    JSONObject()
                        .put("id", p.id)
                        .put("name", p.name)
                        .put("available", p.available)
                        .put("models", modelsJson)
                )
            }
            val root = JSONObject()
                .put("schemaVersion", 2)
                .put("providers", providersJson)
            catalog.defaultSelection?.let { def ->
                root.put(
                    "defaultSelection",
                    JSONObject()
                        .put("provider", def.provider)
                        .put("model", def.model)
                        .put("reasoningEffort", def.reasoningEffort ?: JSONObject.NULL)
                )
            }
            prefs.edit().putString("catalog:$origin", root.toString()).apply()
        }
    }

    fun loadModelCatalog(origin: String): DshModelCatalog? = runCatching {
        val raw = prefs.getString("catalog:$origin", null) ?: return null
        val root = JSONObject(raw)
        val schemaVersion = root.optInt("schemaVersion", 1)
        val providersArr = root.optJSONArray("providers") ?: return null
        val providers = buildList {
            for (i in 0 until providersArr.length()) {
                val pObj = providersArr.optJSONObject(i) ?: continue
                val id = pObj.optString("id").takeIf { it.isNotBlank() } ?: continue
                val name = pObj.optString("name", id)
                val available = pObj.optBoolean("available", true)
                val modelsArr = pObj.optJSONArray("models")
                val models = buildList {
                    if (modelsArr != null) {
                        for (j in 0 until modelsArr.length()) {
                            val mObj = modelsArr.optJSONObject(j) ?: continue
                            val modelId = mObj.optString("modelId").takeIf { it.isNotBlank() } ?: continue
                            val effortsArr = mObj.optJSONArray("reasoningEfforts")
                            val efforts = buildList {
                                if (effortsArr != null) {
                                    for (k in 0 until effortsArr.length()) {
                                        effortsArr.optString(k).takeIf { it.isNotBlank() }?.let { add(it) }
                                    }
                                }
                            }
                            add(
                                DshModelSpec(
                                    providerId = mObj.optString("providerId", id),
                                    providerName = mObj.optString("providerName", name),
                                    modelId = modelId,
                                    displayName = mObj.optString("displayName", modelId),
                                    contextWindow = mObj.optNullableInt("contextWindow"),
                                    maxOutputTokens = mObj.optNullableInt("maxOutputTokens"),
                                    reasoningEfforts = efforts,
                                    defaultReasoningEffort = mObj.optNullableString("defaultReasoningEffort"),
                                    supportsImages = when {
                                        mObj.isNull("supportsImages") -> null
                                        schemaVersion < 2 && !mObj.optBoolean("supportsImages", false) -> null
                                        else -> mObj.optBoolean("supportsImages")
                                    }
                                )
                            )
                        }
                    }
                }
                add(DshProviderCatalog(id = id, name = name, available = available, models = models))
            }
        }
        if (providers.isEmpty()) return null
        val defObj = root.optJSONObject("defaultSelection")
        val defaultSelection = defObj?.let {
            val provider = it.optString("provider").takeIf { s -> s.isNotBlank() }
            val model = it.optString("model").takeIf { s -> s.isNotBlank() }
            if (provider != null && model != null) {
                DshModelSelection(
                    provider = provider,
                    model = model,
                    reasoningEffort = it.optNullableString("reasoningEffort")
                )
            } else null
        }
        DshModelCatalog(providers = providers, defaultSelection = defaultSelection)
    }.getOrNull()

    fun savePermissionPresets(origin: String, presets: List<DshPermissionPreset>, defaultId: String?) {
        if (presets.isEmpty()) return
        runCatching {
            val arr = JSONArray()
            presets.forEach { p ->
                arr.put(
                    JSONObject()
                        .put("id", p.id)
                        .put("label", p.label)
                        .put("description", p.description)
                )
            }
            val root = JSONObject()
                .put("presets", arr)
                .put("defaultId", defaultId ?: JSONObject.NULL)
            prefs.edit().putString("perm_presets:$origin", root.toString()).apply()
        }
    }

    fun loadPermissionPresets(origin: String): CachedPermissionPresets? = runCatching {
        val raw = prefs.getString("perm_presets:$origin", null) ?: return null
        val root = JSONObject(raw)
        val arr = root.optJSONArray("presets") ?: return null
        val presets = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                add(
                    DshPermissionPreset(
                        id = id,
                        label = obj.optString("label", id),
                        description = obj.optString("description", "")
                    )
                )
            }
        }
        if (presets.isEmpty()) return null
        CachedPermissionPresets(presets = presets, defaultId = root.optNullableString("defaultId"))
    }.getOrNull()

    fun saveAgentPresets(origin: String, presets: List<DshAgentPreset>) {
        if (presets.isEmpty()) return
        runCatching {
            val arr = JSONArray()
            presets.forEach { p ->
                arr.put(
                    JSONObject()
                        .put("id", p.id)
                        .put("name", p.name)
                        .put("description", p.description)
                        .put("isDefault", p.isDefault)
                )
            }
            prefs.edit().putString("agent_presets:$origin", arr.toString()).apply()
        }
    }

    fun loadAgentPresets(origin: String): List<DshAgentPreset> = runCatching {
        val raw = prefs.getString("agent_presets:$origin", null) ?: return emptyList()
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                add(
                    DshAgentPreset(
                        id = id,
                        name = obj.optString("name", id),
                        description = obj.optString("description", ""),
                        isDefault = obj.optBoolean("isDefault", false)
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    fun saveConversations(origin: String, conversations: List<Conversation>) {
        runCatching {
            val arr = JSONArray()
            conversations.take(MAX_CACHED_CONVERSATIONS).forEach { c ->
                arr.put(
                    JSONObject()
                        .put("id", c.id)
                        .put("title", c.title)
                        .put("createdAt", c.createdAt)
                        .put("updatedAt", c.updatedAt)
                        .put("archived", c.archived)
                        .put("parentId", c.parentConversationId ?: JSONObject.NULL)
                        .put("subagentRole", c.subagentRole ?: JSONObject.NULL)
                        .put("subagentTypeName", c.subagentTypeName ?: JSONObject.NULL)
                        .put("nestingDepth", c.nestingDepth)
                        .put("workspaceUri", c.workspaceUri)
                        .put("workingDirectory", c.workingDirectory ?: JSONObject.NULL)
                )
            }
            prefs.edit().putString("sessions:$origin", arr.toString()).apply()
        }
    }

    fun loadConversations(origin: String): List<Conversation> = runCatching {
        val raw = prefs.getString("sessions:$origin", null) ?: return emptyList()
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                add(
                    Conversation(
                        id = id,
                        title = obj.optString("title", "DeepSeek DSH"),
                        sessionId = id,
                        createdAt = obj.optLong("createdAt", 0L),
                        updatedAt = obj.optLong("updatedAt", 0L),
                        isRunning = false,
                        agent = AgentKind.DSH,
                        archived = obj.optBoolean("archived", false),
                        parentConversationId = obj.optNullableString("parentId"),
                        subagentRole = obj.optNullableString("subagentRole"),
                        subagentTypeName = obj.optNullableString("subagentTypeName"),
                        nestingDepth = obj.optInt("nestingDepth", 0),
                        workspaceUri = obj.optString("workspaceUri", ""),
                        workingDirectory = obj.optNullableString("workingDirectory")
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    fun saveAccount(profile: DshAccountProfile?, balance: DshAccountBalance?) {
        if (profile == null && balance == null) return
        runCatching {
            val root = JSONObject()
            profile?.let { p ->
                root.put(
                    "profile",
                    JSONObject()
                        .put("id", p.id ?: JSONObject.NULL)
                        .put("name", p.name ?: JSONObject.NULL)
                        .put("contact", p.contact ?: JSONObject.NULL)
                        .put("avatarUrl", p.avatarUrl ?: JSONObject.NULL)
                )
            }
            balance?.let { b ->
                root.put(
                    "balance",
                    JSONObject()
                        .put("recharge", encodeWallets(b.recharge))
                        .put("bonus", encodeWallets(b.bonus))
                )
            }
            prefs.edit().putString(KEY_ACCOUNT, root.toString()).apply()
        }
    }

    fun loadAccount(): CachedAccount? = runCatching {
        val raw = prefs.getString(KEY_ACCOUNT, null) ?: return null
        val root = JSONObject(raw)
        val profile = root.optJSONObject("profile")?.let { p ->
            DshAccountProfile(
                id = p.optNullableString("id"),
                name = p.optNullableString("name"),
                contact = p.optNullableString("contact"),
                avatarUrl = p.optNullableString("avatarUrl")
            )
        }
        val balance = root.optJSONObject("balance")?.let { b ->
            DshAccountBalance(
                recharge = decodeWallets(b.optJSONArray("recharge")),
                bonus = decodeWallets(b.optJSONArray("bonus"))
            )
        }
        if (profile == null && balance == null) null else CachedAccount(profile, balance)
    }.getOrNull()

    fun clearAccount() {
        prefs.edit().remove(KEY_ACCOUNT).apply()
    }

    private fun encodeWallets(wallets: List<DshAccountWallet>): JSONArray = JSONArray().apply {
        wallets.forEach { w ->
            put(JSONObject().put("currency", w.currency).put("balance", w.balance))
        }
    }

    private fun decodeWallets(arr: JSONArray?): List<DshAccountWallet> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val currency = obj.optString("currency").takeIf { it.isNotBlank() } ?: continue
                val balance = obj.optString("balance").takeIf { it.isNotBlank() } ?: continue
                add(DshAccountWallet(currency = currency, balance = balance))
            }
        }
    }

    private fun JSONObject.optNullableString(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private fun JSONObject.optNullableInt(key: String): Int? =
        if (isNull(key)) null else optInt(key).takeIf { it > 0 }

    companion object {
        private const val PREFS_NAME = "dsh_boot_cache_v1"
        private const val KEY_ACCOUNT = "account_snapshot"
        private const val MAX_CACHED_MODELS_PER_PROVIDER = 64
        private const val MAX_CACHED_CONVERSATIONS = 80
    }
}
