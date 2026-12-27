package ai.antigem.data.session

import ai.antigem.domain.model.Conversation
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Display-only view of an exact provider's last live directory receipt. */
data class HistoryCatalogSlice(
    val provider: ProviderId,
    val rows: List<Conversation>,
    val confirmed: Boolean,
    val allowLocalProjection: Boolean,
)

internal fun decodeSessionCatalogResponse(obj: JsonObject, profile: String, provider: ProviderId?): List<SessionSummary> {
    check(obj["profile"]?.jsonPrimitive?.contentOrNull == profile) { "Session catalog profile mismatch" }
    val errors = obj["providerErrors"]?.jsonObject.orEmpty()
    check(if (provider == null) errors.isEmpty() else provider.wire !in errors) {
        "Session catalog refresh failed"
    }
    val rows = SessionRuntimeJson.decodeFromJsonElement<List<SessionSummary>>(
        obj["sessions"] ?: error("Missing sessions array")
    )
    check(rows.all { it.key.profile == profile && (provider == null || it.key.provider == provider) }) {
        "Session catalog owner mismatch"
    }
    return rows
}
