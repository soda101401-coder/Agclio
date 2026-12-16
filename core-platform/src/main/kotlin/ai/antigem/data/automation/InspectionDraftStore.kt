package ai.antigem.data.automation

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.security.MessageDigest

private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

/** Draft only: not a task, a remembered authorization, or a scheduled action. */
data class InspectionDraftScope(
    val profileId: String,
    val runtimeIdentity: String,
    val projectId: String,
    val guestProjectRoot: String,
    val agentId: String,
) {
    init {
        require(listOf(profileId, runtimeIdentity, projectId, guestProjectRoot, agentId).all {
            it.isNotBlank() && it.toByteArray().size <= 2048 && it.none(Char::isISOControl)
        })
        val relative = guestProjectRoot.removePrefix("/opt/agclio/projects/")
        require(relative != guestProjectRoot && relative.split('/').all { it.isNotEmpty() && it != "." && it != ".." })
    }

    internal fun key(): ByteArray =
        digest(listOf(profileId, runtimeIdentity, projectId, guestProjectRoot, agentId)
            .joinToString("\u0000").toByteArray())
}

data class InspectionDraft(val prompt: String) {
    init {
        require(prompt.isNotBlank() && prompt.toByteArray().size <= MAX_PROMPT_BYTES &&
            prompt.none { it.isISOControl() && it !in "\n\r\t" })
    }

    companion object { const val MAX_PROMPT_BYTES = 4096 }
}

sealed interface InspectionDraftLoad {
    data object Missing : InspectionDraftLoad
    data class Stored(val draft: InspectionDraft) : InspectionDraftLoad
    data object Unavailable : InspectionDraftLoad
}

enum class InspectionDraftSave { SAVED, UNAVAILABLE }

/** Caller uses App-private, no-backup directory. Only user-entered text and integrity bytes;
 * scope is hashed, not stored as paths or credentials. */
class InspectionDraftStore(baseDirectory: File) {
    private val directory = baseDirectory.absoluteFile.toPath().normalize()

    fun load(scope: InspectionDraftScope): InspectionDraftLoad = runCatching {
        val key = scope.key()
        if (Files.notExists(directory, NOFOLLOW_LINKS)) return InspectionDraftLoad.Missing
        requirePrivateDirectory()
        val target = file(key)
        if (Files.notExists(target, NOFOLLOW_LINKS)) return InspectionDraftLoad.Missing
        require(Files.isRegularFile(target, NOFOLLOW_LINKS))
        val draft = DataInputStream(Files.newInputStream(target, READ, NOFOLLOW_LINKS)).use { input ->
            require(input.readInt() == VERSION && input.readNBytes(32).contentEquals(key))
            val length = input.readInt()
            require(length in 1..InspectionDraft.MAX_PROMPT_BYTES)
            val bytes = input.readNBytes(length)
            require(bytes.size == length && input.readNBytes(32).contentEquals(digest(bytes)) && input.read() == -1)
            InspectionDraft(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString())
        }
        InspectionDraftLoad.Stored(draft)
    }.getOrDefault(InspectionDraftLoad.Unavailable)

    fun save(scope: InspectionDraftScope, draft: InspectionDraft): InspectionDraftSave = runCatching {
        require(directory.parent.toFile().canonicalFile.toPath() == directory.parent)
        if (Files.notExists(directory, NOFOLLOW_LINKS)) {
            try { Files.createDirectory(directory) }
            catch (_: java.nio.file.FileAlreadyExistsException) { /* concurrent save */ }
        }
        requirePrivateDirectory()
        // Preserve the last artifact if it is unreadable, a link, or belongs to a different scope.
        require(load(scope) != InspectionDraftLoad.Unavailable)
        val key = scope.key()
        val bytes = draft.prompt.toByteArray()
        val temp = Files.createTempFile(directory, ".inspection-", ".tmp")
        try {
            FileOutputStream(temp.toFile()).use { stream ->
                val output = DataOutputStream(stream)
                output.writeInt(VERSION)
                output.write(key)
                output.writeInt(bytes.size)
                output.write(bytes)
                output.write(digest(bytes))
                output.flush()
                stream.fd.sync()
            }
            Files.move(temp, file(key), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
        InspectionDraftSave.SAVED
    }.getOrDefault(InspectionDraftSave.UNAVAILABLE)

    private fun requirePrivateDirectory() {
        require(Files.isDirectory(directory, NOFOLLOW_LINKS) &&
            directory.toFile().canonicalFile.toPath() == directory)
    }

    private fun file(key: ByteArray): Path =
        directory.resolve(key.joinToString("") { "%02x".format(it.toInt() and 0xff) } + ".draft")

    private companion object { const val VERSION = 1 }
}
