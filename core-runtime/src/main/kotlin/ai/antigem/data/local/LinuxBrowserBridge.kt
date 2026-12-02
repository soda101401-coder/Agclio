package ai.antigem.data.local

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * The Linux equivalent of Termux's URL opener. No authentication or callback
 * proxy: the CLI opens a URL, Android displays it, the CLI handles OAuth.
 */
object LinuxBrowserBridge {
    internal const val GUEST_DIR = "/root/.agclio-browser"
    private val observers = mutableListOf<FileObserver>()
    private val main = Handler(Looper.getMainLooper())
    private var resumed: Activity? = null

    private val opener = """
        #!/bin/sh
        case "${'$'}{1:-}" in
            https://*|http://*) ;;
            *) printf '%s\n' 'Expected an HTTP or HTTPS URL' >&2; exit 1 ;;
        esac
        umask 077
        tmp=${'$'}(mktemp "$GUEST_DIR/.request.XXXXXX") || exit 1
        trap 'rm -f "${'$'}tmp"' EXIT HUP INT TERM
        printf '%s' "${'$'}1" > "${'$'}tmp" &&
            mv -f "${'$'}tmp" "${'$'}tmp.url"
    """.trimIndent() + "\n"

    /** One private inbox per environment, shared only with its Android opener. */
    internal fun directory(context: Context, distro: LinuxTerminalRuntime): File {
        val dir = File(context.filesDir, "linux-browser/" + distro.container)
        Files.createDirectories(dir.toPath())
        for (name in listOf("open-url", "xdg-open")) {
            val file = File(dir, name)
            if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.canExecute()) continue
            val stage = Files.createTempFile(dir.toPath(), ".opener-", ".tmp")
            try {
                Files.write(stage, opener.toByteArray(Charsets.UTF_8))
                check(stage.toFile().setExecutable(true, true))
                Files.move(stage, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally { Files.deleteIfExists(stage) }
        }
        return dir
    }

    /** Called only in the UI process. Never start an activity from a background CLI. */
    fun attach(app: Application) {
        if (observers.isNotEmpty()) return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) { resumed = activity }
            override fun onActivityPaused(activity: Activity) {
                if (resumed === activity) resumed = null
            }
            override fun onActivityDestroyed(activity: Activity) {
                if (resumed === activity) resumed = null
            }
            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
        })
        for (distro in LinuxTerminalRuntime.entries) {
            try {
                val dir = directory(app, distro)
                // Do not replay old authorization URLs after process death.
                dir.listFiles()?.filter { it.name.startsWith(".request.") }?.forEach { it.delete() }
                @Suppress("DEPRECATION")
                val observer = object : FileObserver(dir.absolutePath, FileObserver.MOVED_TO) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == null || !path.startsWith(".request.") || !path.endsWith(".url") || '/' in path) return
                        val request = File(dir, path).toPath()
                        val raw = try {
                            Files.newInputStream(request, NOFOLLOW_LINKS).use {
                                it.readNBytes(8193).decodeToString()
                            }
                        } catch (_: Exception) { return }
                        finally { runCatching { Files.deleteIfExists(request) } }
                        if (raw.length > 8192 || raw.any { it.isISOControl() }) return
                        val uri = Uri.parse(raw)
                        if (uri.scheme !in setOf("https", "http") ||
                            uri.host.isNullOrBlank() || uri.userInfo != null) return
                        main.post {
                            val activity = resumed ?: return@post
                            runCatching {
                                activity.startActivity(Intent(Intent.ACTION_VIEW, uri)
                                    .addCategory(Intent.CATEGORY_BROWSABLE))
                            }
                        }
                    }
                }
                observers += observer
                observer.startWatching()
            } catch (_: Exception) {
                android.util.Log.w("LinuxBrowserBridge", "Browser opener unavailable for " + distro.container)
            }
        }
    }
}
