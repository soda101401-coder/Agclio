package com.agclio.data.agent.codex

import com.agclio.data.agent.opencode.bool
import com.agclio.data.agent.opencode.o
import com.agclio.data.agent.opencode.obj
import com.agclio.data.agent.opencode.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal fun nativeAuthReadResult(receipt: JsonElement, runtimeId: String): JsonElement {
    val response = receipt.obj()
    check(response.bool("success") == true && response.str("runtimeId") == runtimeId) {
        "Codex authentication receipt does not match the current runtime"
    }
    return requireNotNull(response?.get("result")) { "Missing native Codex authentication result" }
}

internal fun codexAccountOf(response: JsonObject?): CodexAccount? = response.o("account")?.let {
    CodexAccount(it.str("type").orEmpty(), it.str("email"), it.str("planType"))
}
