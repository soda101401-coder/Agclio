package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.local.redactRuntimeDiagnostic
import com.agclio.ui.components.SecretMasking

internal data class DraftRecoveryFailure(val hintResource: Int, val detail: String)

/** Present one recovery notice, retaining actual rejection evidence as expandable detail. */
internal fun describeDraftRecoveryFailure(reason: String?): DraftRecoveryFailure? {
    val raw = reason?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val detail = SecretMasking.mask(redactRuntimeDiagnostic(raw)).maskedText.take(1200)
    val hint = when {
        raw in setOf(
            "The active storage profile changed",
            "The active conversation changed before sending",
            "The active execution environment changed",
            "The session runtime changed before dispatch",
            "The Codex runtime selection changed",
            "连接已切换，消息未发送。",
            "会话归属已变化，消息未发送。",
            "Codex 会话已切换，请重新操作。",
        ) -> R.string.chat_send_reason_owner
        raw == "The account or execution environment changed. Review the selected chat controls." ||
            raw == "The draft control scope changed. Review the selected chat controls." ->
            R.string.chat_send_reason_controls
        raw.startsWith("Codex project directory is unavailable:") ||
            raw.startsWith("Codex directory is unavailable:") ||
            raw.startsWith("Directory is not visible inside the selected Codex Linux environment:") ->
            R.string.chat_send_reason_workspace
        raw == "Pending input could not be saved" -> R.string.chat_send_pending_storage
        raw == "Pending attachment storage unavailable" || raw == "Pending attachments could not be retained" ->
            R.string.chat_send_unavailable
        raw == "The first native turn is still being submitted." || raw == "首条消息正在发送中，请稍候。" ->
            R.string.chat_send_reason_in_flight
        else -> R.string.chat_send_reason_native
    }
    return DraftRecoveryFailure(hint, detail)
}
