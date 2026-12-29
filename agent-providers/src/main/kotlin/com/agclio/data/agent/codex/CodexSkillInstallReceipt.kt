package com.agclio.data.agent.codex

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Native workspace receipt identity, not an application/profile-wide Skill registry. */
data class CodexExtensionReceiptOwner(
    val profile: String,
    val runtimeId: String,
    val conversationId: String,
    val cwd: String,
    val generation: Long,
)

@ConsistentCopyVisibility
data class CodexSkillInstallReceipt internal constructor(
    val receiptId: String,
    val owner: CodexExtensionReceiptOwner,
    val installed: List<String>,
    val needsDiscovery: Boolean,
) {
    fun skillPaths(): List<String> = installed.map { "${owner.cwd.trimEnd('/')}/.agents/skills/$it/SKILL.md" }
}

/** A mounted page already reads its inventory on entry. A new receipt may request one more read. */
class CodexExtensionReceiptCursor(initialReceiptId: String? = null) {
    private val seen = mutableSetOf<String>().apply { initialReceiptId?.let(::add) }
    fun needsRead(receipt: CodexSkillInstallReceipt): Boolean = needsReadId(receipt.receiptId)
    fun needsReadId(receiptId: String): Boolean = receiptId !in seen
    fun consume(receipt: CodexSkillInstallReceipt): Boolean = consumeId(receipt.receiptId)
    fun consumeId(receiptId: String): Boolean = seen.add(receiptId)
}

internal fun JsonObject.receiptScalar(key: String): String? = (get(key) as? JsonPrimitive)?.content
internal val extensionReceiptSha256 = Regex("[0-9a-f]{64}")
private val skillId = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")

internal fun scopedExtensionReceipt(
    ext: JsonObject,
    expected: CodexExtensionReceiptOwner,
): Pair<JsonObject, String>? {
    val native = ext["codexOwner"] as? JsonObject ?: return null
    if (native.receiptScalar("runtimeId") != expected.runtimeId || native.receiptScalar("generation")?.toLongOrNull() != expected.generation) return null
    val receipt = ext["extensionReceipt"] as? JsonObject ?: return null
    val scope = receipt["scope"] as? JsonObject ?: return null
    val actual = CodexExtensionReceiptOwner(
        scope.receiptScalar("profile") ?: return null, scope.receiptScalar("runtimeId") ?: return null,
        scope.receiptScalar("conversationId") ?: return null, scope.receiptScalar("cwd") ?: return null,
        scope.receiptScalar("generation")?.toLongOrNull() ?: return null,
    )
    if (actual != expected) return null
    val id = receipt.receiptScalar("receiptId")?.takeIf(extensionReceiptSha256::matches) ?: return null
    return receipt to id
}

internal fun decodeCodexSkillInstallReceipt(ext: JsonObject, expected: CodexExtensionReceiptOwner): CodexSkillInstallReceipt? {
    val (receipt, id) = scopedExtensionReceipt(ext, expected) ?: return null
    if (receipt["success"] != JsonPrimitive(true) || receipt.receiptScalar("action") != "install") return null
    val source = receipt["authoredSource"] as? JsonObject ?: return null
    if (source.receiptScalar("version")?.matches(extensionReceiptSha256) != true) return null
    val paths = receipt["installed"] as? JsonArray ?: return null
    val installed = paths.map { (it as? JsonPrimitive)?.content?.takeIf(skillId::matches) ?: return null }
    if (installed.isEmpty()) return null
    val pending = when (receipt.receiptScalar("availability")) {
        "native-discovered" -> if (receipt["nativeInventoryConfirmed"] == JsonPrimitive(true)) false else return null
        "next-session" -> if (receipt["nativeInventoryConfirmed"] == JsonPrimitive(false)) true else return null
        else -> return null
    }
    return CodexSkillInstallReceipt(id, expected, installed, pending)
}
