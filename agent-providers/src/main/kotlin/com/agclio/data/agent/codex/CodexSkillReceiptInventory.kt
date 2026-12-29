package com.agclio.data.agent.codex

import com.agclio.data.local.RustCodexRuntime
import com.agclio.data.session.ProviderId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Read receipt IDs from the Rust snapshot; no file polling or Kotlin extension registry. */
fun CodexSessionFacade.currentSkillInstallReceiptId(): String? =
    (((rustBackend.nativeExt.value as? JsonObject)?.get("extensionReceipt") as? JsonObject)
        ?.get("receiptId") as? JsonPrimitive)?.content

private suspend fun CodexSessionFacade.settingsSkillOwner(thread: String, settingsTarget: String):
    Pair<CodexSkillReceiptOwner, RustCodexRuntime.Binding>? {
    if (settingsTarget != mcpSettingsTarget()) return null
    val binding = existingNativeThreadBinding(thread) ?: return null
    if (binding.runtime.id != settingsTarget) return null
    val cwd = nativePluginSettingsCwd(binding) ?: return null
    return CodexSkillReceiptOwner(binding.profile, binding.runtime.id, thread, cwd, binding.generation) to binding
}

@OptIn(ExperimentalCoroutinesApi::class)
fun CodexSessionFacade.observeSkillInstallReceipts(settingsTarget: String): Flow<CodexSkillInstallReceipt?> =
    store.currentConversation.map { it?.id?.takeIf(::isCurrentNativeThreadIntent) }.distinctUntilChanged()
        .flatMapLatest { thread ->
            if (thread == null) flowOf(null) else rustBackend.observeFocusedSnapshot(thread).map { snapshot ->
                if (snapshot?.key?.provider != ProviderId.CODEX) return@map null
                val ext = snapshot.nativeExt as? JsonObject ?: return@map null
                val receipt = ext["extensionReceipt"] as? JsonObject ?: return@map null
                val native = ext["codexOwner"] as? JsonObject ?: return@map null
                // Token/usage/other native deltas do not repeat binding or inventory reads.
                snapshot.key to JsonObject(mapOf("codexOwner" to native, "extensionReceipt" to receipt))
            }.distinctUntilChanged().map { event ->
                val (key, ext) = event ?: return@map null
                val (owner, _) = settingsSkillOwner(thread, settingsTarget) ?: return@map null
                if (key.profile != owner.profile || key.conversationId != owner.conversationId) return@map null
                decodeCodexSkillInstallReceipt(ext, owner)
            }
        }.distinctUntilChanged()

/** Only the still-existing, exactly matching native binding may answer an install event. */
suspend fun CodexSessionFacade.readSkillInstallInventory(
    receipt: CodexSkillInstallReceipt,
    settingsTarget: String,
): Result<List<CodexSessionFacade.NativeSkill>?> = runCatching {
    val (owner, binding) = settingsSkillOwner(receipt.owner.conversationId, settingsTarget) ?: return@runCatching null
    if (owner != receipt.owner) return@runCatching null
    val reply = runCatching {
        client.readOnBinding(binding, "skills/list", buildJsonObject {
            put("cwds", JsonArray(listOf(JsonPrimitive(owner.cwd))))
        }, timeoutMs = 7_000L)
    }.onFailure { if (it is CancellationException) throw it }
    val (after, current) = settingsSkillOwner(owner.conversationId, settingsTarget) ?: return@runCatching null
    if (after != owner || current.bindingId != binding.bindingId) return@runCatching null
    decodeCodexNativeSkillsInventory(reply.getOrThrow(), exactCwd = owner.cwd)
}.onFailure { if (it is CancellationException) throw it }
