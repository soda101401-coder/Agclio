package ai.antigem.data.files

import android.content.Context
import java.io.File

/**
 * Keeps the app's temporary copies small: videos fetched from the bridge, chat attachments, and files copied so another
 * app can open or share them. Files older than a day go, then the oldest until the folder fits its budget. The newest
 * file always stays, since something (a player, a share target) may be using it right now.
 */
object CacheJanitor {

    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000
    private const val MAX_BYTES = 512L * 1024 * 1024
    /** An unfinished download this old was abandoned (the app was killed mid-way). */
    private const val PART_MAX_AGE_MS = 60L * 60 * 1000
    private const val MIN_INTERVAL_MS = 60_000L

    val FOLDERS = listOf("bridge-media", "claude-attachments", "explorer_open", "attachment-preview")

    @Volatile private var lastRun = 0L

    /** Trims every temporary folder; calls closer than a minute apart are skipped unless [force]. */
    @Synchronized
    fun trimAll(context: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastRun < MIN_INTERVAL_MS) return
        lastRun = now
        FOLDERS.forEach { trim(File(context.cacheDir, it)) }
    }

    @Synchronized
    fun trim(dir: File, maxBytes: Long = MAX_BYTES) {
        if (!dir.isDirectory) return
        val now = System.currentTimeMillis()
        val directories = mutableListOf<File>()
        val files = mutableListOf<Pair<File, Long>>()
        for (entry in dir.walkBottomUp()) {
            if (entry.isDirectory && entry != dir) {
                directories.add(entry)
            } else if (entry.isFile) {
                val modified = entry.lastModified()
                val partial = entry.name.endsWith(".part")
                val stale = now - modified > (if (partial) PART_MAX_AGE_MS else MAX_AGE_MS)
                if (stale && entry.delete()) continue
                if (!partial) files.add(entry to modified)
            }
        }
        // newest first: keep adding until the budget is used up, then drop the rest
        var total = 0L
        files.sortedByDescending { it.second }.forEachIndexed { i, (file, _) ->
            total += file.length()
            if (i > 0 && total > maxBytes) file.delete()
        }
        // walkBottomUp already collected children before their parents.
        directories.forEach { if (it.list().isNullOrEmpty()) it.delete() }
    }

    /** Marks a cached file as just used, so the size trim removes it last. */
    fun touch(file: File) {
        runCatching { file.setLastModified(System.currentTimeMillis()) }
    }
}
