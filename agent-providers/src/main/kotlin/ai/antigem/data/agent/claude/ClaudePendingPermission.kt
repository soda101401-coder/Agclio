package ai.antigem.data.agent.claude

import ai.antigem.data.session.ApprovalItem
import ai.antigem.domain.model.ChoiceOption
import ai.antigem.domain.model.ChoiceQuestion
import ai.antigem.domain.model.ChoiceQuestionnaire
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** A permission prompt (`can_use_tool`) waiting for the user. */
data class ClaudePendingPermission(
    val requestId: String,
    val toolUseId: String,
    val toolName: String,
    val input: JsonObject,
    val suggestions: JsonArray?,
    val reason: String?,
    val blockedPath: String?,
    val conversationId: String? = null,
    val nativeRequest: ApprovalItem? = null,
    val nativeOwner: Any? = null,
) {
    /** Present the actual native questionnaire, without mirroring it into the transcript. */
    fun questionnaire(): ChoiceQuestionnaire? {
        if (toolName != "AskUserQuestion") return null
        val questions = (input["questions"] as? JsonArray).orEmpty().mapIndexedNotNull { index, element ->
            val q = element as? JsonObject ?: return@mapIndexedNotNull null
            val prompt = q.text("question") ?: return@mapIndexedNotNull null
            val options = (q["options"] as? JsonArray).orEmpty().mapIndexedNotNull options@{ i, item ->
                val row = item as? JsonObject ?: return@options null
                val label = row.text("label") ?: return@options null
                ChoiceOption(id = row.text("id") ?: "opt_$i", label = label, description = row.text("description"))
            }
            ChoiceQuestion(
                id = q.text("id") ?: "q_$index", prompt = prompt, description = q.text("header"),
                isMultiSelect = (q["multiSelect"] as? JsonPrimitive)?.booleanOrNull == true, options = options,
            )
        }
        return questions.takeIf { it.isNotEmpty() }?.let { ChoiceQuestionnaire(questions = it) }
    }

    companion object {
        fun fromNative(conversationId: String, item: ApprovalItem, owner: Any): ClaudePendingPermission? {
            if (item.kind != "can_use_tool") return null
            val payload = item.payload as? JsonObject ?: return null
            return ClaudePendingPermission(
                requestId = item.requestId,
                toolUseId = payload.text("tool_use_id") ?: return null,
                toolName = payload.text("tool_name") ?: return null,
                input = payload["input"] as? JsonObject ?: JsonObject(emptyMap()),
                suggestions = payload["permission_suggestions"] as? JsonArray,
                reason = payload.text("decision_reason"),
                blockedPath = payload.text("blocked_path"),
                conversationId = conversationId,
                nativeRequest = item,
                nativeOwner = owner,
            )
        }
    }
}

private fun JsonObject.text(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

/** Minimal type namespace preserved for callers referencing `ClaudeTranscript.PendingPermission` / `CacheInfo`. */
object ClaudeTranscript {
    typealias PendingPermission = ClaudePendingPermission

    data class CacheInfo(
        val anchorMs: Long,
        val ttlMs: Long,
        val recacheTokens: Long,
        val compacted: Boolean = false,
    )
}
