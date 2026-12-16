package ai.antigem.data.agent.team

import ai.antigem.domain.model.AgentKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.UUID

/** Queue admission is not proof the coordinator read the result or resumed. */
enum class TeamResultDelivery { NONE, UNCONFIRMED, QUEUED }

@Serializable
data class TeamAttemptReceipt(
    val taskId: String,
    val attemptId: String,
    val agentKind: AgentKind,
    val status: TeamSessionStatus,
    val observedAtMs: Long,
    val sessionId: String? = null,
    val delivery: TeamResultDelivery = TeamResultDelivery.NONE,
) {
    companion object {
        internal fun begin(kind: AgentKind, now: Long) = TeamAttemptReceipt(
            UUID.randomUUID().toString(), UUID.randomUUID().toString(), kind, TeamSessionStatus.PENDING, now,
        )
    }
}

internal fun teamReceiptScope(profile: String, runtime: String, workspace: String, root: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (value in listOf(profile, runtime, workspace.trimEnd('/').ifEmpty { "/" }, root)) {
        val bytes = value.encodeToByteArray()
        digest.update("${bytes.size}:".encodeToByteArray())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

internal class TeamDispatchClaimUnsettled : IllegalStateException()

/** Private recovery evidence. No prompts, paths, runtime handles, tokens or approvals. */
internal class TeamAttemptJournal(private val directory: File) {
    @Serializable
    private data class Entry(
        val scope: String,
        val receipt: TeamAttemptReceipt,
        val requestHash: String? = null,
    )

    @Serializable
    private data class Ledger(val version: Int, val entries: List<Entry>)

    private val file get() = directory.resolve("team-attempts.json").toPath()
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()

    private fun load(): List<Entry> {
        val path = file
        if (Files.notExists(path, NOFOLLOW_LINKS)) return emptyList()
        require(Files.isRegularFile(path, NOFOLLOW_LINKS))
        val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
        require(bytes.size <= MAX_BYTES)
        val ledger = Json.decodeFromString<Ledger>(bytes.decodeToString())
        require(ledger.version in 1..2 && ledger.entries.size <= MAX_RECEIPTS + MAX_KEYS)
        require(ledger.entries.count { it.requestHash != null } <= MAX_KEYS)
        return ledger.entries
    }

    @Synchronized
    fun read(scope: String): List<TeamAttemptReceipt> = runCatching {
        load().filter { it.scope == scope }.takeLast(MAX_RECEIPTS).map { it.receipt }
    }.getOrDefault(emptyList())

    /** A keyed claim is never silently evicted. If the private ledger is full or unreadable, refuse new claims. */
    @Synchronized
    fun replay(scope: String, key: String): Result<TeamAttemptReceipt?> = runCatching {
        val hash = requestHash(scope, key)
        load().firstOrNull { it.scope == scope && it.requestHash == hash }?.receipt
    }

    @Synchronized
    fun claim(scope: String, key: String, receipt: TeamAttemptReceipt): Result<TeamAttemptReceipt> = runCatching {
        val hash = requestHash(scope, key)
        val entries = load()
        entries.firstOrNull { it.scope == scope && it.requestHash == hash }?.receipt?.let { return@runCatching it }
        if (entries.any { it.scope == scope && it.requestHash != null && !it.receipt.confirmsNoActiveTurn() }) {
            throw TeamDispatchClaimUnsettled()
        }
        check(entries.count { it.requestHash != null } < MAX_KEYS)
        write(entries + Entry(scope, receipt, hash))
        receipt
    }

    @Synchronized
    fun save(scope: String, receipt: TeamAttemptReceipt): Boolean = runCatching {
        require(receipt.sessionId == null || receipt.sessionId.length <= 160)
        val entries = load()
        val match = entries.firstOrNull { it.scope == scope && it.receipt.attemptId == receipt.attemptId }
        val previous = match?.receipt
        if (previous == receipt) return true
        if (previous != null && (previous.taskId != receipt.taskId ||
                previous.observedAtMs > receipt.observedAtMs ||
                previous.status.isTerminal && previous.status != receipt.status ||
                previous.sessionId != null && previous.sessionId != receipt.sessionId ||
                previous.delivery == TeamResultDelivery.QUEUED && receipt.delivery != TeamResultDelivery.QUEUED)) return false
        write(entries.filterNot { it === match } + Entry(scope, receipt, match?.requestHash))
        true
    }.getOrDefault(false)

    private fun write(entries: List<Entry>) {
        val keepUnkeyed = entries.filter { it.requestHash == null }.takeLast(MAX_RECEIPTS).toSet()
        val data = Json.encodeToString(Ledger(2, entries.filter { it.requestHash != null || it in keepUnkeyed })).encodeToByteArray()
        require(data.size <= MAX_BYTES && Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
        val tmp = Files.createTempFile(directory.toPath(), ".team-receipt-", ".tmp")
        try {
            Files.write(tmp, data)
            FileChannel.open(tmp, WRITE).use { it.force(true) }
            Files.move(tmp, file, ATOMIC_MOVE, REPLACE_EXISTING)
            revision.value++
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    // A transport failure or generic cancellation is not sufficient to discard an unknown child.
    private fun TeamAttemptReceipt.confirmsNoActiveTurn(): Boolean =
        status == TeamSessionStatus.COMPLETED || status == TeamSessionStatus.REJECTED

    private fun requestHash(scope: String, key: String): String = teamReceiptScope(scope, "dispatch-key-v2", "/", key)

    private companion object {
        const val MAX_RECEIPTS = 128
        const val MAX_KEYS = 512
        const val MAX_BYTES = 384 * 1024
    }
}
