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
private fun CodexSessionFacade.currentExtensionReceipt(): JsonObject? =
    (rustBackend.nativeExt.value as? JsonObject)?.get("extensionReceipt") as? JsonObject

fun CodexSessionFacade.currentExtensionReceiptId(): String? = currentExtensionReceipt()?.receiptScalar("receiptId")

/** An unregistered staged source did not change native inventory, so it cannot consume the entry's read. */
fun CodexSessionFacade.currentRegisteredPluginReceiptId(): String? = currentExtensionReceipt()?.takeIf {
    it.receiptScalar("action") == "plugin_install" && it["marketplaceRegistered"] == JsonPrimitive(true)
}?.receiptScalar("receiptId")

private suspend fun CodexSessionFacade.settingsExtensionOwner(thread: String, settingsTarget: String):
    Pair<CodexExtensionReceiptOwner, RustCodexRuntime.Binding>? {
    if (settingsTarget != mcpSettingsTarget()) return null
    val binding = existingNativeThreadBinding(thread) ?: return null
    if (binding.runtime.id != settingsTarget) return null
    val cwd = nativePluginSettingsCwd(binding) ?: return null
    return CodexExtensionReceiptOwner(binding.profile, binding.runtime.id, thread, cwd, binding.generation) to binding
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun <T> CodexSessionFacade.observeExtensionReceipts(
    settingsTarget: String,
    expectedBindingId: String? = null,
    decode: (JsonObject, CodexExtensionReceiptOwner) -> T?,
): Flow<T?> =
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
                val (owner, binding) = settingsExtensionOwner(thread, settingsTarget) ?: return@map null
                if (expectedBindingId != null && binding.bindingId != expectedBindingId) return@map null
                if (key.profile != owner.profile || key.conversationId != owner.conversationId) return@map null
                decode(ext, owner)
            }
        }.distinctUntilChanged()

fun CodexSessionFacade.observeSkillInstallReceipts(settingsTarget: String): Flow<CodexSkillInstallReceipt?> =
    observeExtensionReceipts(settingsTarget, decode = ::decodeCodexSkillInstallReceipt)

fun CodexSessionFacade.observePluginInstallReceipts(settingsTarget: String, bindingId: String): Flow<CodexPluginInstallReceipt?> =
    observeExtensionReceipts(settingsTarget, bindingId, ::decodeCodexPluginInstallReceipt)

/** Only the still-existing, exactly matching native binding may answer an install event. */
suspend fun CodexSessionFacade.readSkillInstallInventory(
    receipt: CodexSkillInstallReceipt,
    settingsTarget: String,
): Result<List<CodexSessionFacade.NativeSkill>?> = runCatching {
    val (owner, binding) = settingsExtensionOwner(receipt.owner.conversationId, settingsTarget) ?: return@runCatching null
    if (owner != receipt.owner) return@runCatching null
    val reply = runCatching {
        client.readOnBinding(binding, "skills/list", buildJsonObject {
            put("cwds", JsonArray(listOf(JsonPrimitive(owner.cwd))))
        }, timeoutMs = 7_000L)
    }.onFailure { if (it is CancellationException) throw it }
    val (after, current) = settingsExtensionOwner(owner.conversationId, settingsTarget) ?: return@runCatching null
    if (after != owner || current.bindingId != binding.bindingId) return@runCatching null
    decodeCodexNativeSkillsInventory(reply.getOrThrow(), exactCwd = owner.cwd)
}.onFailure { if (it is CancellationException) throw it }

/** Observe the existing local catalog only; native core already performed its refresh. */
suspend fun CodexSessionFacade.readPluginInstallInventory(
    receipt: CodexPluginInstallReceipt,
    settingsTarget: String,
    expectedBindingId: String,
): Result<kotlinx.serialization.json.JsonElement?> = runCatching {
    if (!receipt.marketplaceRegistered) return@runCatching null
    val (owner, binding) = settingsExtensionOwner(receipt.owner.conversationId, settingsTarget) ?: return@runCatching null
    if (owner != receipt.owner || binding.bindingId != expectedBindingId) return@runCatching null
    val reply = runCatching {
        client.readOnBinding(binding, "plugin/list", buildJsonObject {
            put("cwds", JsonArray(listOf(JsonPrimitive(owner.cwd))))
            put("marketplaceKinds", JsonArray(listOf(JsonPrimitive("local"))))
            put("forceRefetch", false)
        }, timeoutMs = 20_000L)
    }.onFailure { if (it is CancellationException) throw it }
    val (after, current) = settingsExtensionOwner(owner.conversationId, settingsTarget) ?: return@runCatching null
    if (after != owner || current.bindingId != expectedBindingId) return@runCatching null
    reply.getOrThrow()
}.onFailure { if (it is CancellationException) throw it }
