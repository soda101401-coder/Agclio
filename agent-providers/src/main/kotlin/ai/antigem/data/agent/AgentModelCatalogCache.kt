package ai.antigem.data.agent

import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ModelFamily
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Shared JSON codec for lightweight local boot caches of [AiModel] catalogs across
 * Agent backends (AGY, Codex, OpenCode, etc.). Keeps field encoding consistent and
 * supports reading legacy compact OpenCode cache entries transparently.
 */
internal object AgentModelCatalogCache {

    fun encodeModel(
        model: AiModel,
        extra: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject = buildJsonObject {
        put("id", model.id)
        put("displayName", model.displayName)
        put("family", model.family.name)
        put("supportsThinking", model.supportsThinking)
        put("description", model.description)
        put("isDefault", model.isDefault)
        put("key", model.key)
        put("baseName", model.baseName)
        if (model.tier != null) put("tier", model.tier) else put("tier", JsonNull)
        if (model.supportsImages != null) put("supportsImages", model.supportsImages) else put("supportsImages", JsonNull)
        if (model.nativeMaxTokens != null) put("nativeMaxTokens", model.nativeMaxTokens) else put("nativeMaxTokens", JsonNull)
        if (model.nativeMaxOutputTokens != null) put("nativeMaxOutputTokens", model.nativeMaxOutputTokens) else put("nativeMaxOutputTokens", JsonNull)
        extra()
    }

    fun encodeModels(
        models: List<AiModel>,
        maxCount: Int = DEFAULT_MAX_MODELS,
        extra: JsonObjectBuilder.(AiModel) -> Unit = {},
    ): JsonArray = buildJsonArray {
        models.take(maxCount).forEach { model ->
            add(encodeModel(model) { extra(model) })
        }
    }

    fun decodeModel(
        obj: JsonObject,
        defaultFamily: ModelFamily = ModelFamily.OTHER,
        defaultKey: (String) -> String = { it },
        defaultBaseName: String = "",
        defaultModelId: String? = null,
    ): AiModel? {
        val id = obj.stringValue("id")?.takeIf { it.isNotBlank() } ?: return null
        val familyName = obj.stringValue("family") ?: defaultFamily.name
        val family = runCatching { ModelFamily.valueOf(familyName) }.getOrDefault(defaultFamily)
        val displayName = obj.stringValue("displayName")
            ?: obj.stringValue("name")
            ?: id
        val description = obj.stringValue("description")
            ?: obj.stringValue("desc")
            ?: ""
        val baseName = obj.stringValue("baseName")
            ?: obj.stringValue("base")
            ?: defaultBaseName
        val key = obj.stringValue("key") ?: defaultKey(id)
        val supportsThinking = obj.boolValue("supportsThinking")
            ?: obj.boolValue("thinking")
            ?: false
        val supportsImages = obj.boolValue("supportsImages")
            ?: obj.boolValue("images")
        val isDefault = (obj.boolValue("isDefault") ?: obj.boolValue("def") ?: false) ||
            (!defaultModelId.isNullOrBlank() && id == defaultModelId)
        val tier = obj.stringValue("tier")?.takeIf { it.isNotBlank() }
        val nativeMaxTokens = obj.intValue("nativeMaxTokens")?.takeIf { it > 0 }
        val nativeMaxOutputTokens = obj.intValue("nativeMaxOutputTokens")?.takeIf { it > 0 }
        return AiModel(
            id = id,
            displayName = displayName,
            family = family,
            supportsThinking = supportsThinking,
            description = description,
            isDefault = isDefault,
            key = key,
            baseName = baseName,
            tier = tier,
            supportsImages = supportsImages,
            nativeMaxTokens = nativeMaxTokens,
            nativeMaxOutputTokens = nativeMaxOutputTokens,
        )
    }

    fun parseElement(raw: String): JsonElement? = runCatching {
        Json.parseToJsonElement(raw)
    }.getOrNull()

    fun JsonObject.stringValue(key: String): String? {
        val prim = this[key] as? JsonPrimitive ?: return null
        if (prim is JsonNull) return null
        return prim.contentOrNull
    }

    fun JsonObject.boolValue(key: String): Boolean? {
        val prim = this[key] as? JsonPrimitive ?: return null
        if (prim is JsonNull) return null
        return prim.booleanOrNull
    }

    fun JsonObject.intValue(key: String): Int? {
        val prim = this[key] as? JsonPrimitive ?: return null
        if (prim is JsonNull) return null
        return prim.intOrNull
    }

    fun JsonObject.objectValue(key: String): JsonObject? = this[key] as? JsonObject

    fun JsonObject.arrayValue(key: String): JsonArray? = this[key] as? JsonArray

    fun JsonElement.asJsonObjectOrNull(): JsonObject? = runCatching { this.jsonObject }.getOrNull()

    fun JsonElement.asStringOrNull(): String? = runCatching { this.jsonPrimitive.contentOrNull }.getOrNull()

    const val DEFAULT_MAX_MODELS = 100
}
