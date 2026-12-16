package ai.antigem.data.agent.acp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** AGY reports this native spelling in otherwise standard ACP configOptions. */
internal fun AcpProvider.agyAcpOptionCategory(id: String, declared: String?): String? =
    "thought_level".takeIf {
        this.id == "agy" && (declared == "thinking_level" || (declared == null && id == "thinking_level"))
    }

/** AGY's native Auto mode depends on its existing terminal sandbox gate. */
internal fun AcpProvider.allowsAcpSessionMode(modeId: String, allowAgySandboxMode: Boolean): Boolean =
    id != "agy" || modeId != "auto" || allowAgySandboxMode

internal fun JsonObject.agyNonSandboxMode(): String? {
    val config = modeOption()
    val ids = if (config != null) config.acpSelectEntries().mapNotNull { it.string("value") }
        else (obj("modes")?.get("availableModes") as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            .mapNotNull { it.text("id") }
    return listOf("default", "").firstOrNull { it in ids }
}
