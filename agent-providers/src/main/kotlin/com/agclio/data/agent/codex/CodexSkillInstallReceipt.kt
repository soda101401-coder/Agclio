package com.agclio.data.agent.codex

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Native workspace receipt identity, not an application/profile-wide Skill registry. */
data class CodexSkillReceiptOwner(
    val profile: String,
    val runtimeId: String,
    val conversationId: String,
    val cwd: String,
    val generation: Long,
)

@ConsistentCopyVisibility
data class CodexSkillInstallReceipt internal constructor(
    val receiptId: String,
    val owner: CodexSkillReceiptOwner,
    val installed: List<String>,
    val needsDiscovery: Boolean,
) {
    fun skillPaths(): List<String> = installed.map { "${owner.cwd.trimEnd('/')}/.agents/skills/$it/SKILL.md" }
}

/** A mounted page already reads its inventory on entry. A new receipt may request one more read. */
class CodexSkillReceiptCursor(initialReceiptId: String? = null) {
    private val seen = mutableSetOf<String>().apply { initialReceiptId?.let(::add) }
    fun needsRead(receipt: CodexSkillInstallReceipt): Boolean = receipt.receiptId !in seen
    fun consume(receipt: CodexSkillInstallReceipt): Boolean = consumeId(receipt.receiptId)
    fun consumeId(receiptId: String): Boolean = seen.add(receiptId)
}

private fun JsonObject.scalar(key: String): String? = (get(key) as? JsonPrimitive)?.content
private val sha256 = Regex("[0-9a-f]{64}")
private val skillId = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")

internal fun decodeCodexSkillInstallReceipt(
    ext: JsonObject,
    expected: CodexSkillReceiptOwner,
): CodexSkillInstallReceipt? {
    val native = ext["codexOwner"] as? JsonObject ?: return null
    if (native.scalar("runtimeId") != expected.runtimeId || native.scalar("generation")?.toLongOrNull() != expected.generation) return null
    val receipt = ext["extensionReceipt"] as? JsonObject ?: return null
    if (receipt["success"] != JsonPrimitive(true) || receipt.scalar("action") != "install") return null
    val scope = receipt["scope"] as? JsonObject ?: return null
    val actual = CodexSkillReceiptOwner(
        scope.scalar("profile") ?: return null, scope.scalar("runtimeId") ?: return null,
        scope.scalar("conversationId") ?: return null, scope.scalar("cwd") ?: return null,
        scope.scalar("generation")?.toLongOrNull() ?: return null,
    )
    if (actual != expected) return null
    val id = receipt.scalar("receiptId")?.takeIf(sha256::matches) ?: return null
    val source = receipt["authoredSource"] as? JsonObject ?: return null
    if (source.scalar("version")?.matches(sha256) != true) return null
    val paths = receipt["installed"] as? JsonArray ?: return null
    val installed = paths.map { (it as? JsonPrimitive)?.content?.takeIf(skillId::matches) ?: return null }
    if (installed.isEmpty()) return null
    val pending = when (receipt.scalar("availability")) {
        "native-discovered" -> if (receipt["nativeInventoryConfirmed"] == JsonPrimitive(true)) false else return null
        "next-session" -> if (receipt["nativeInventoryConfirmed"] == JsonPrimitive(false)) true else return null
        else -> return null
    }
    return CodexSkillInstallReceipt(id, actual, installed, pending)
}
