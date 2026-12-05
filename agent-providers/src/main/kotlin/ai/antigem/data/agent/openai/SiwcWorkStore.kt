package ai.antigem.data.agent.openai

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.PlanStepItem
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** User-selected local task budgets, not unsupported Responses max_tool_calls parameters. */
@Serializable
enum class SiwcWorkBudget(val rounds: Int, val calls: Int) {
    QUICK(4, 8), WORK(16, 32), EXTENDED(32, 64)
}

@Serializable
internal data class SiwcWorkSnapshot(
    val conversation: Conversation,
    val messages: List<ChatMessage>,
    val completed: List<SiwcMessage>,
    val run: AgentRunSnapshot,
    val model: String,
    val effort: String? = null,
    val budget: SiwcWorkBudget = SiwcWorkBudget.QUICK,
    val notice: SiwcDirectChat.Notice? = null,
    val plan: List<PlanStepItem> = emptyList(),
    val artifacts: List<SiwcWorkArtifact> = emptyList(),
    val projectId: String? = null
) {
    /** In-flight external operations are never resubmitted on restore. */
    fun recovered(): SiwcWorkSnapshot {
        if (!run.isActive && messages.none { it.isStreaming }) return this
        return copy(conversation = conversation.copy(isRunning = false, notFullyIdle = false,
            runPhase = AgentRunPhase.INTERRUPTED), run = run.copy(phase = AgentRunPhase.INTERRUPTED,
            updatedAtMs = System.currentTimeMillis(), pendingApprovalCount = 0),
            notice = SiwcDirectChat.Notice.INCOMPLETE,
            plan = plan.map { if (it.status == "in_progress") it.copy(status = "pending") else it },
            messages = messages.map { message -> message.copy(isStreaming = false,
                toolCalls = message.toolCalls.map { call ->
                    if (call.status == "RUNNING") call.copy(status = "TERMINATED",
                        output = "Interrupted; remote execution outcome may be unknown. Do not retry automatically.")
                    else call
                }) })
    }
    fun withPreviewBytes(): List<ChatMessage> {
        val payloads = completed.flatMap { it.attachments }.associateBy { it.id }
        return messages.map { message -> message.copy(attachments = message.attachments.map { attachment ->
            // Completed requests own replay bytes; older snapshots may already contain
            // display-only bytes. Preserve those without adding them to completed requests.
            attachment.copy(base64 = payloads[attachment.id]?.base64 ?: attachment.base64)
        }) }
    }
}

data class SiwcWorkHistoryItem(val id: String, val title: String, val updatedAt: Long, val phase: AgentRunPhase,
    val unreadable: Boolean = false, val projectId: String? = null)

/** Same atomic snapshot approach as ACP, with a separate Keystore key and account-bound AAD.
 * Never persist OAuth tokens, server credentials, enabled tools, or pending approvals.
 */
internal class SiwcWorkStore(context: Context, accountId: String) {
    private val account = MessageDigest.getInstance("SHA-256").digest(accountId.encodeToByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private val directory = File(context.noBackupFilesDir, "siwc-work/$account")
    private val json = Json { ignoreUnknownKeys = true }
    private fun valid(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    private fun file(id: String): AtomicFile {
        require(valid(id))
        return AtomicFile(File(directory, "$id.enc"))
    }
    private fun ids(): List<String> = directory.listFiles().orEmpty().map { it.name.removeSuffix(".bak").removeSuffix(".new") }
        .filter { it.endsWith(".enc") }.map { it.removeSuffix(".enc") }.filter(::valid).distinct()
    private fun aad(id: String) = "Agclio SIWC Work v1:$account:$id".encodeToByteArray()

    suspend fun save(snapshot: SiwcWorkSnapshot) = withContext(Dispatchers.IO) {
        val id = snapshot.conversation.id
        check(directory.isDirectory || directory.mkdirs())
        val data = json.encodeToString(SiwcWorkSnapshot.serializer(), snapshot.copy(
            messages = snapshot.messages.map { message -> message.copy(attachments = message.attachments.map {
                it.copy(base64 = null)
            }) })).encodeToByteArray()
        writeEncrypted(file(id), aad(id), data, MAX_BYTES)
    }

    private fun writeEncrypted(target: AtomicFile, associatedData: ByteArray, data: ByteArray, maxBytes: Int) {
        check(directory.isDirectory || directory.mkdirs())
        require(data.size <= maxBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(associatedData)
        check(cipher.iv.size == 12)
        val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(data)
        val out = target.startWrite()
        try { out.write(bytes); target.finishWrite(out) }
        catch (failure: Exception) { target.failWrite(out); throw failure }
    }

    private fun readEncrypted(target: AtomicFile, associatedData: ByteArray, maxBytes: Int): String {
        val bytes = target.openRead().use { it.readNBytes(maxBytes + 30) }
        require(bytes.size in 29..maxBytes + 29 && bytes[0] == 1.toByte())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
        cipher.updateAAD(associatedData)
        return cipher.doFinal(bytes.copyOfRange(13, bytes.size)).decodeToString()
    }

    private fun read(id: String): SiwcWorkSnapshot {
        val snapshot = json.decodeFromString(SiwcWorkSnapshot.serializer(), readEncrypted(file(id), aad(id), MAX_BYTES))
        require(snapshot.conversation.id == id)
        return snapshot.recovered()
    }

    suspend fun load(id: String): SiwcWorkSnapshot = withContext(Dispatchers.IO) { read(id) }
    suspend fun latest(): SiwcWorkSnapshot? = withContext(Dispatchers.IO) {
        ids().maxByOrNull { file(it).baseFile.lastModified() }?.let(::read)
    }
    suspend fun list(): List<SiwcWorkHistoryItem> = withContext(Dispatchers.IO) {
        ids().map { id ->
            try {
                val snapshot = read(id)
                SiwcWorkHistoryItem(id, snapshot.conversation.title, snapshot.conversation.updatedAt, snapshot.run.phase,
                    projectId = snapshot.projectId)
            } catch (_: Exception) {
                SiwcWorkHistoryItem(id, id.take(8), file(id).baseFile.lastModified(), AgentRunPhase.FAILED, unreadable = true)
            }
        }.sortedByDescending { it.updatedAt }
    }
    suspend fun conversations(): List<Conversation> = withContext(Dispatchers.IO) {
        ids().mapNotNull { id -> runCatching { read(id).conversation }.getOrNull() }
            .sortedByDescending { it.updatedAt }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) { file(id).delete() }

    private val projectFile get() = AtomicFile(File(directory, "projects.enc"))
    private val projectAad get() = "Agclio SIWC Work projects v1:$account".encodeToByteArray()

    suspend fun loadProjects(): List<SiwcWorkProject> = withContext(Dispatchers.IO) {
        val raw = try { readEncrypted(projectFile, projectAad, MAX_PROJECT_BYTES) }
        catch (missing: java.io.FileNotFoundException) {
            if (projectFile.baseFile.exists() || File(projectFile.baseFile.path + ".bak").exists() ||
                File(projectFile.baseFile.path + ".new").exists()) throw missing
            return@withContext emptyList()
        }
        json.decodeFromString(SiwcWorkProjectCatalog.serializer(), raw).projects.also(SiwcProjectPolicy::validate)
    }
    suspend fun saveProjects(projects: List<SiwcWorkProject>) = withContext(Dispatchers.IO) {
        SiwcProjectPolicy.validate(projects)
        val data = json.encodeToString(SiwcWorkProjectCatalog.serializer(), SiwcWorkProjectCatalog(projects)).encodeToByteArray()
        writeEncrypted(projectFile, projectAad, data, MAX_PROJECT_BYTES)
    }

    private companion object {
        const val MAX_BYTES = 64 * 1024 * 1024
        const val MAX_PROJECT_BYTES = 16 * 1024 * 1024
        const val ALIAS = "agclio-siwc-work-v1"
        @Synchronized fun key(create: Boolean): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            check(create) { "SIWC work storage key unavailable" }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            }.generateKey()
        }
    }
}
