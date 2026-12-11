package ai.antigem.data.memory

import java.security.MessageDigest

/** Public-copy provenance, not a credential, account identity or permission grant.
 * Only hashed native identity and revisions are persisted, never raw source paths.
 */
data class NativeMemoryOrigin private constructor(
    val agent: String, val kind: String, val identity: String,
    val revision: String, val excerptDigest: String
) {
    val encoded: String get() = listOf("native-v1", agent, kind, identity, revision, excerptDigest).joinToString(":")
    fun isEdited(text: String): Boolean = digest(text) != excerptDigest
    fun sameSource(other: NativeMemoryOrigin): Boolean =
        agent == other.agent && kind == other.kind && identity == other.identity

    /** Project identity and global scope are compared independently of the native source. */
    fun sameScope(note: MemoryBridgeClient.Memory, project: String?): Boolean =
        if (project == null) !note.isProject
        else note.isProject && note.project.trimEnd('/') == project.trimEnd('/')

    /** Re-importing an original excerpt must not create another copy just because
     * the existing public note has since been edited by the user. */
    fun alreadyImported(notes: List<MemoryBridgeClient.Memory>, project: String?): Boolean =
        notes.any { note ->
            sameScope(note, project) && (digest(note.text) == excerptDigest ||
                note.nativeOrigin?.let { sameSource(it) && it.excerptDigest == excerptDigest } == true)
        }

    data class Review(val noteId: String, val name: String, val sourceChanged: Boolean,
        val publicEdited: Boolean, val originalExcerptPresent: Boolean?)

    fun review(notes: List<MemoryBridgeClient.Memory>, project: String?, sourceText: String): List<Review> {
        require(digest(sourceText) == revision) { "Source revision changed" }
        val normalizedSource = sourceText.replace("\r\n", "\n")
        return notes.asSequence().filter { sameScope(it, project) }.mapNotNull { note ->
            val previous = note.nativeOrigin?.takeIf(::sameSource) ?: return@mapNotNull null
            val edited = previous.isEdited(note.text)
            Review(note.id, note.name, previous.revision != revision, edited,
                if (edited) null else normalizedSource.contains(note.text.replace("\r\n", "\n").trim()))
        }.sortedBy { it.noteId }.toList()
    }
    val label: String get() = when (agent) {
        "agy" -> "Antigravity"
        "claude" -> "Claude Code"
        "codex" -> "Codex"
        else -> agent
    }

    companion object {
        private val kinds = mapOf("agy" to setOf("rule", "skill", "instructions"),
            "claude" to setOf("auto-memory"), "codex" to setOf("summary"))
        private val hash = Regex("[0-9a-f]{64}")
        private fun digest(text: String): String = MessageDigest.getInstance("SHA-256")
            .digest(text.replace("\r\n", "\n").trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }

        fun capture(agent: String, kind: String, sourceIdentity: String, sourceText: String, excerpt: String): NativeMemoryOrigin {
            require(kind in kinds[agent].orEmpty() && sourceIdentity.isNotBlank())
            return NativeMemoryOrigin(agent, kind, digest(sourceIdentity), digest(sourceText), digest(excerpt))
        }

        fun parse(value: String): NativeMemoryOrigin? {
            val parts = value.split(':')
            if (parts.size != 6 || parts[0] != "native-v1" ||
                parts[2] !in kinds[parts[1]].orEmpty() || !parts.drop(3).all { hash.matches(it) }) return null
            return NativeMemoryOrigin(parts[1], parts[2], parts[3], parts[4], parts[5])
        }
    }
}
