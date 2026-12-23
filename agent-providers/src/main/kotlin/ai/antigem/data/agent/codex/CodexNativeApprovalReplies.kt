package ai.antigem.data.agent.codex

import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.o
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Preserve exactly the CLI reply shape and the choices declared on that request. */
fun codexApprovalReply(request: CodexPending, allow: Boolean, forSession: Boolean = false): JsonObject? =
    when (request.method) {
        "item/tool/requestUserInput" -> null
        "item/permissions/requestApproval" -> buildJsonObject {
            put("permissions", if (allow) request.params.o("permissions") ?: JsonObject(emptyMap()) else JsonObject(emptyMap()))
            put("scope", if (allow && forSession) "session" else "turn")
        }
        "mcpServer/elicitation/request" -> if (allow) null else codexElicitationResponse(request.params, "decline", null)
        "applyPatchApproval", "execCommandApproval" -> codexApprovalDecision(
            request, JsonPrimitive(if (!allow) "denied" else if (forSession) "approved_for_session" else "approved")
        )
        else -> codexApprovalDecision(
            request, JsonPrimitive(if (!allow) "decline" else if (forSession) "acceptForSession" else "accept")
        )
    }

fun codexApprovalDecision(request: CodexPending, decision: JsonElement): JsonObject? {
    if (request.commandDecisions?.contains(decision) == false) return null
    return buildJsonObject { put("decision", decision) }
}

fun codexApprovalRuleReply(request: CodexPending): JsonObject? {
    val rule = request.params.a("proposedExecpolicyAmendment") ?: return null
    return codexApprovalDecision(request, buildJsonObject {
        put("acceptWithExecpolicyAmendment", buildJsonObject { put("execpolicy_amendment", rule) })
    })
}
