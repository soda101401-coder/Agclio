package ai.antigem.data.local

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * One existing catalog, not a separate Rust database. The caller serializes native
 * projection transactions. A snapshot pins the writer and its revision for the
 * whole transaction; a failed Rust request must never fall through to another writer.
 */
object SharedMcpCatalogStore {
    class Snapshot internal constructor(
        val content: String,
        internal val session: RustLocalBridge.Session?,
        internal val revision: String
    )

    private fun legacy(context: Context) = AtomicFile(File(context.noBackupFilesDir, "shared-mcp.json"))

    private fun recover(file: AtomicFile): String = try {
        file.readFully().toString(Charsets.UTF_8)
    } catch (failure: FileNotFoundException) {
        if (file.baseFile.exists()) throw failure
        "[]"
    }

    suspend fun read(context: Context): Snapshot = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        // AtomicFile restores any interrupted writes from versions before migration.
        val previous = recover(legacy(app))
        if (!LocalServerManager.rustHostAvailable(app)) {
            return@withContext Snapshot(previous, null, previous)
        }
        val session = LocalServerManager.ensureRustHost(app)
        check("shared-mcp-catalog-v1" in session.capabilities) { "Rust host lacks the shared MCP catalog contract" }
        val result = session.call("/api/local/shared-mcp/catalog")
        Snapshot(result.getJSONArray("catalog").toString(), session, result.getString("revision"))
    }

    suspend fun write(context: Context, snapshot: Snapshot, content: String): Snapshot = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val session = snapshot.session
        if (session != null) {
            val result = session.call("/api/local/shared-mcp/catalog", JSONObject()
                .put("revision", snapshot.revision).put("catalog", JSONArray(content)))
            return@withContext Snapshot(content, session, result.getString("revision"))
        }
        // Compatibility only: remote endpoint or APK without the Rust host.
        // Same file and existing AtomicFile format; never fall back after a Rust error.
        val file = legacy(app)
        check(recover(file) == snapshot.revision) { "Shared MCP catalog changed; reload before editing" }
        val stream = file.startWrite()
        try {
            stream.write(content.toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
        Snapshot(content, null, content)
    }
}
