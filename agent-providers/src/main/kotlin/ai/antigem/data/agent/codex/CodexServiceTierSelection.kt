package ai.antigem.data.agent.codex

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

internal const val CODEX_FOLLOW_TIER = "inherit"

internal fun codexTierMatches(tier: JsonElement?, option: String): Boolean {
    val id = (tier as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
    return id == option || (id == "fast" && option == "priority") || (id == "priority" && option == "fast")
}

/** Absent readback is unknown; explicit JSON null inherits the advertised model default. */
internal fun codexQuickTier(inherited: JsonElement?, catalogDefault: String?, ids: List<String>): String? =
    when {
        inherited == JsonNull -> catalogDefault?.takeIf { it in ids }
        else -> ids.firstOrNull { codexTierMatches(inherited, it) }
    }
