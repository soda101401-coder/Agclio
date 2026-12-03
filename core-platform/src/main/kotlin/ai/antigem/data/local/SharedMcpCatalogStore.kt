package ai.antigem.data.local

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** One catalog and compare-and-swap revision. The Android credential layer
 * only reveals values for the existing native projections, never another store. */
object SharedMcpCatalogStore {
    private val gate = Mutex()

    class Snapshot internal constructor(
        val content: String,
        internal val binding: PublicServiceBinding?,
        internal val revision: String,
        internal val encrypted: Boolean
    )

    private fun legacy(context: Context) = AtomicFile(File(context.noBackupFilesDir, "shared-mcp.json"))

    private fun recover(file: AtomicFile): String = try {
        file.readFully().toString(Charsets.UTF_8)
    } catch (failure: FileNotFoundException) {
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) throw failure
        "[]"
    }

    private fun persistLegacy(file: AtomicFile, expected: String, content: String) {
        check(recover(file) == expected) { "Shared MCP catalog changed; reload before editing" }
        val stream = file.startWrite()
        try {
            stream.write(content.toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
    }

    suspend fun read(context: Context): Snapshot = withContext(Dispatchers.IO) {
        gate.withLock {
            val app = context.applicationContext
            val file = legacy(app)
            // Recover the previous APK's AtomicFile transaction before switching.
            val previous = recover(file)
            val binding = if (LocalServerManager.rustHostAvailable(app)) {
                PublicServiceBinding.acquire(app, "shared-mcp-credentials-v1")
            } else null
            val result = binding?.call("/api/local/shared-mcp/catalog")
            val raw = result?.getJSONArray("catalog") ?: JSONArray(previous)
            val revision = result?.getString("revision") ?: previous
            val hadCiphertext = SharedMcpCredentials.encrypted(raw)
            val revealed = SharedMcpCredentials.reveal(raw)
            // One-time in-place CAS migration: decode all records before saving.
            // Failure (including lost key) leaves the existing file intact.
            if (!SharedMcpCredentials.plaintext(raw)) {
                return@withLock Snapshot(revealed.toString(), binding, revision, hadCiphertext)
            }
            val protected = SharedMcpCredentials.protect(revealed, hadCiphertext)
            val next = if (binding != null) {
                binding.call("/api/local/shared-mcp/catalog", JSONObject()
                    .put("revision", revision).put("catalog", protected)).getString("revision")
            } else {
                check(!LocalServerManager.rustHostAvailable(app)) { "Catalog writer changed; reload" }
                protected.toString().also { persistLegacy(file, revision, it) }
            }
            Snapshot(revealed.toString(), binding, next, SharedMcpCredentials.encrypted(protected))
        }
    }

    suspend fun write(context: Context, snapshot: Snapshot, content: String): Snapshot = withContext(Dispatchers.IO) {
        gate.withLock {
            val app = context.applicationContext
            val binding = snapshot.binding
            val protected = SharedMcpCredentials.protect(JSONArray(content), snapshot.encrypted)
            val revision = if (binding != null) {
                binding.call("/api/local/shared-mcp/catalog", JSONObject()
                    .put("revision", snapshot.revision).put("catalog", protected)).getString("revision")
            } else {
                check(!LocalServerManager.rustHostAvailable(app)) { "Catalog writer changed; reload before editing" }
                protected.toString().also { persistLegacy(legacy(app), snapshot.revision, it) }
            }
            Snapshot(content, binding, revision, SharedMcpCredentials.encrypted(protected))
        }
    }
}
