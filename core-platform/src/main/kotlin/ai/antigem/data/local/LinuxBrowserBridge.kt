package ai.antigem.data.local

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * The Linux equivalent of Termux's URL opener. No authentication or callback
 * proxy: the CLI opens a URL, Android displays it, the CLI handles OAuth.
 */
object LinuxBrowserBridge {
    data class BrowserOpenEvent(
        val url: String,
        val openedByBridge: Boolean,
        val timestampMs: Long = System.currentTimeMillis(),
    )

    internal const val GUEST_DIR = "/root/.agclio-browser"
    private val observers = mutableListOf<FileObserver>()
    private val main = Handler(Looper.getMainLooper())
    private var resumed: Activity? = null
    private val pendingOpeners = mutableMapOf<java.nio.file.Path, Runnable>()
    private val activeRequests = java.util.Collections.synchronizedSet(mutableSetOf<java.nio.file.Path>())
    private val mutableOpenEvents = MutableSharedFlow<BrowserOpenEvent>(extraBufferCapacity = 8)
    val openEvents: SharedFlow<BrowserOpenEvent> = mutableOpenEvents.asSharedFlow()

    internal fun openerScript(directory: String = GUEST_DIR): String = """
        #!/bin/sh
        url=""
        for arg in "${'$'}@"; do
            case "${'$'}arg" in
                https://*|http://*) url="${'$'}arg"; break ;;
            esac
        done
        if [ -z "${'$'}url" ]; then
            printf '%s\n' 'Expected an HTTP or HTTPS URL' >&2
            exit 1
        fi
        umask 077
        tmp=${'$'}(mktemp "$directory/.request.XXXXXX") || exit 1
        trap 'rm -f "${'$'}tmp" "${'$'}tmp.url" "${'$'}tmp.ok" "${'$'}tmp.fail"' EXIT
        trap 'exit 1' HUP INT TERM
        printf '%s' "${'$'}url" > "${'$'}tmp" &&
            mv -f "${'$'}tmp" "${'$'}tmp.url" || exit 1
        # Only an actual browser request waits for Android's reply, never startup.
        i=0
        while [ "${'$'}i" -lt 50 ]; do
            [ ! -e "${'$'}tmp.ok" ] || exit 0
            [ ! -e "${'$'}tmp.fail" ] || break
            sleep 0.1
            i=${'$'}((i + 1))
        done
        printf '%s\n' 'Android could not open the browser. Open the authorization URL manually:' "${'$'}url" >&2
        exit 4
    """.trimIndent() + "\n"

    /** One private inbox per environment, shared only with its Android opener. */
    internal fun directory(context: Context, distro: LinuxTerminalRuntime): File {
        val dir = File(context.filesDir, "linux-browser/" + distro.container)
        Files.createDirectories(dir.toPath())
        val openerBytes = openerScript().toByteArray(Charsets.UTF_8)
        for (name in listOf("open-url", "xdg-open", "sensible-browser", "x-www-browser")) {
            val file = File(dir, name)
            if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.canExecute() &&
                file.length() == openerBytes.size.toLong() &&
                runCatching { file.readBytes().contentEquals(openerBytes) }.getOrDefault(false)) continue
            val stage = Files.createTempFile(dir.toPath(), ".opener-", ".tmp")
            try {
                Files.write(stage, openerBytes)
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
            override fun onActivityResumed(activity: Activity) {
                resumed = activity
                val waiting = pendingOpeners.values.toList()
                pendingOpeners.clear()
                waiting.forEach { it.run() }
            }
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
                // Install opener scripts only when this guest actually launches.
                val dir = File(app.filesDir, "linux-browser/" + distro.container)
                Files.createDirectories(dir.toPath())
                // Do not replay old authorization URLs after process death.
                dir.listFiles()?.filter { it.name.startsWith(".request.") }?.forEach { it.delete() }
                fun handleEvent(path: String?) {
                    if (path == null || !path.startsWith(".request.") || !path.endsWith(".url") || '/' in path) return
                    val request = File(dir, path).toPath()
                    if (!activeRequests.add(request)) return
                    val raw = runCatching {
                        Files.newInputStream(request, NOFOLLOW_LINKS).use {
                            it.readNBytes(8193).decodeToString()
                        }
                    }.getOrNull()
                    val uri = raw?.takeIf { it.length <= 8192 && it.none(Char::isISOControl) }
                        ?.let(Uri::parse)?.takeIf {
                            it.scheme in setOf("https", "http") &&
                                !it.host.isNullOrBlank() && it.userInfo == null
                        }
                    val open = Runnable {
                        activeRequests.remove(request)
                        // The CLI removes the request when it times out or is cancelled.
                        if (!Files.isRegularFile(request, NOFOLLOW_LINKS)) return@Runnable
                        val activity = resumed
                        val opened = uri != null && activity != null && runCatching {
                            activity.startActivity(Intent(Intent.ACTION_VIEW, uri)
                                .addCategory(Intent.CATEGORY_BROWSABLE))
                        }.isSuccess
                        if (uri != null) {
                            mutableOpenEvents.tryEmit(BrowserOpenEvent(uri.toString(), opened))
                        }
                        runCatching {
                            Files.deleteIfExists(request)
                            Files.createFile(File(dir, path.removeSuffix(".url") +
                                if (opened) ".ok" else ".fail").toPath())
                        }
                    }
                    main.post {
                        if (uri == null || resumed != null) open.run()
                        else {
                            // Surface the URL immediately so the login dialog can offer manual open/copy even during transitions.
                            mutableOpenEvents.tryEmit(BrowserOpenEvent(uri.toString(), openedByBridge = false))
                            // Allow a short activity transition, within the CLI's existing deadline.
                            pendingOpeners[request] = open
                            main.postDelayed({
                                pendingOpeners.remove(request)
                                activeRequests.remove(request)
                            }, 5_000L)
                        }
                    }
                }
                val watchMask = FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE
                val observer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    object : FileObserver(dir, watchMask) {
                        override fun onEvent(event: Int, path: String?) = handleEvent(path)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    object : FileObserver(dir.absolutePath, watchMask) {
                        override fun onEvent(event: Int, path: String?) = handleEvent(path)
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
