package ai.antigem.data.local

import android.content.Context
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.UUID

/** Same-UID app-private receipt consumed by Rust on its next read.
 * No bridge startup, HTTP mutation, credential access or lifecycle action. */
object ProviderInventoryReceipt {
    private const val DIRECTORY = "provider-inventory-v1"

    // CLI binaries are shared by profiles inside the actual runtime.
    internal fun sharedActivation(context: Context, tool: String, runtime: RuntimeEnvironment) {
        val provider = when (tool) {
            "agy", "codex", "opencode", "claude", "dsh", "paseo" -> tool
            else -> return // gh, git and unrelated components are not Agent providers.
        }
        check(RuntimeEnvironments.byId(context, runtime.id)?.identity == runtime.identity) {
            "CLI inventory owner changed"
        }
        publish(context.filesDir.canonicalFile.toPath(), provider, null, runtime.id)
    }

    /** Call only after the existing native registry confirms installation. */
    fun acpRegistered(context: Context, profile: String, runtime: RuntimeEnvironment) {
        require(AgentPersistentStorage.normalizeProfile(profile) == profile)
        check(RuntimeEnvironments.byId(context, runtime.id)?.identity == runtime.identity) {
            "ACP inventory owner changed"
        }
        publish(context.filesDir.canonicalFile.toPath(), "acp", profile, runtime.id)
    }

    /** A managed ACP uninstall removes the shared package root, including its
     * runtime buckets, so all local ACP caches may have been affected. */
    fun acpSharedPackageRemoved(context: Context) {
        publish(context.filesDir.canonicalFile.toPath(), "acp", null, null)
    }

    internal fun receiptName(provider: String, profile: String?, runtimeId: String?): String {
        val key = "$provider\u0000${profile.orEmpty()}\u0000${runtimeId.orEmpty()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) } + ".json"
    }

    internal fun publish(home: Path, provider: String, profile: String?, runtimeId: String?) {
        require(runtimeId?.startsWith("app:") ?: (provider == "acp" && profile == null))
        require(Files.isDirectory(home, NOFOLLOW_LINKS) && home.toRealPath() == home)
        val directory = home.resolve(DIRECTORY)
        try { Files.createDirectory(directory) } catch (_: FileAlreadyExistsException) { }
        check(Files.isDirectory(directory, NOFOLLOW_LINKS) && directory.toRealPath() == directory) {
            "Provider inventory receipt directory redirected"
        }
        val revision = UUID.randomUUID().toString().replace("-", "")
        val bytes = JSONObject()
            .put("provider", provider).put("profile", profile ?: JSONObject.NULL)
            .put("runtimeId", runtimeId ?: JSONObject.NULL).put("revision", revision)
            .toString().toByteArray(Charsets.UTF_8)
        val target = directory.resolve(receiptName(provider, profile, runtimeId))
        val temp = directory.resolve(".$revision.tmp")
        try {
            FileChannel.open(temp, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use {
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) it.write(buffer)
                it.force(true)
            }
            Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
