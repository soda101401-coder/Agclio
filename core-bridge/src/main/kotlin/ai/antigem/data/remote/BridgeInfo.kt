package ai.antigem.data.remote

import android.content.Context
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * What the connected IDE bridge (local or on a server) says about itself:
 *  - its version, which must be the app's version (the bridge is built with the app's version.json),
 *  - the Antigravity CLI (`agy`) on its machine: where it is, its `agy --version`, and a way to install it.
 */
object BridgeInfo {

    data class AgyCli(val installed: Boolean, val path: String, val version: String,
        val deployed: Boolean? = null, val executionVerified: Boolean? = null)
    data class Job(val kind: String, val running: Boolean, val exitCode: Int?, val log: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val appVersion: String get() = ai.antigem.data.preferences.AppBuildConfig.versionName

    private val _version = MutableStateFlow<String?>(null)
    /** Version reported by the connected bridge, or null while unknown / not connected. */
    val version: StateFlow<String?> = _version.asStateFlow()

    private val _agyCli = MutableStateFlow<AgyCli?>(null)
    val agyCli: StateFlow<AgyCli?> = _agyCli.asStateFlow()

    private val _agyError = MutableStateFlow<String?>(null)
    val agyError: StateFlow<String?> = _agyError.asStateFlow()

    private val _job = MutableStateFlow<Job?>(null)
    val job: StateFlow<Job?> = _job.asStateFlow()

    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking.asStateFlow()

    private fun base() = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')

    private val versionLock = Any()
    private var versionRequest = 0L

    /** Forget what was learned (the bridge went away or is about to restart). */
    fun reset() = synchronized(versionLock) {
        versionRequest++
        _version.value = null
    }

    fun refreshVersion() {
        val remote = AuthPreferences.isRemoteEndpoint()
        val url = base()
        val generation = if (remote) null else LocalServerManager.rustHostConnection().generation
        val request = synchronized(versionLock) { ++versionRequest }
        scope.launch {
            val v = if (!remote) LocalServerManager.rustHostVersion(generation) else runCatching {
                fun readVersion(path: String): String? {
                    val req = Request.Builder().url("$url$path").get().build()
                    return AgyBridgeService.instance.fastClient.newCall(req).execute().use { r ->
                        if (!r.isSuccessful) null else JSONObject(r.body?.string().orEmpty()).optString("version").takeIf { it.isNotBlank() }
                    }
                }
                readVersion("/api/health") ?: readVersion("/api/status")
            }.getOrNull()
            synchronized(versionLock) {
                if (request == versionRequest && remote == AuthPreferences.isRemoteEndpoint() &&
                    (if (remote) url == base() else generation == LocalServerManager.rustHostConnection().generation)) {
                    _version.value = v
                }
            }
        }
    }

    fun refreshVersionIfUnknown() {
        if (_version.value == null) refreshVersion()
    }

    private fun parseJob(o: JSONObject?): Job? = o?.let {
        Job(it.optString("kind"), it.optBoolean("running"), if (it.isNull("exit_code")) null else it.getInt("exit_code"), cleanAgyLog(it.optString("log")))
    }

    /**
     * agy writes a startup log line before it is set up, on Android "ERROR: logging before google.Init: I… Initialized
     * Android local timezone…". It is not an error; it is left out of what the app shows.
     */
    private fun isAgyStartupLog(line: String) = line.trimStart().startsWith("ERROR: logging before google.Init")

    private fun cleanAgyLog(log: String): String =
        if (!log.contains("logging before google.Init")) log else log.lines().filterNot(::isAgyStartupLog).joinToString("\n")

    private val versionRe = Regex("""^v?\d+(\.\d+)+\S*$""")

    /** The version from `agy --version` (an older bridge may hand over the startup log line instead: "" then). */
    private fun agyVersionOf(raw: String): String =
        raw.lines().map { it.trim() }.firstOrNull { versionRe.matches(it) } ?: ""

    private val agyStatusLock = Any()
    private var agyStatusRequest = 0L

    /** Reads the selected environment component or the remote server's CLI status. */
    fun refreshAgyCli() {
        val url = base()
        val remote = AuthPreferences.isRemoteEndpoint()
        val runtimeId = if (remote) null else LocalCliJobs.selectedRuntimeId()
        val request = synchronized(agyStatusLock) {
            _checking.value = true
            ++agyStatusRequest
        }
        scope.launch {
            try {
                val res = runCatching {
                    if (!remote) {
                        val local = LocalCliJobs.agyStatus()
                        AgyCli(local.installed, local.path, local.version, local.installed,
                            local.executionVerified) to null
                    } else {
                        val req = Request.Builder().url("$url/api/agy/cli").get().build()
                        AgyBridgeService.instance.client.newCall(req).execute().use { r ->
                            when {
                                r.code == 404 -> error("桥接比应用旧（不支持 agy）。请更新桥接。")
                                !r.isSuccessful -> error("桥接返回了 HTTP ${r.code}")
                                else -> {
                                    val body = JSONObject(r.body?.string().orEmpty())
                                    AgyCli(body.optBoolean("installed"), body.optString("path"),
                                        agyVersionOf(body.optString("version"))) to parseJob(body.optJSONObject("job"))
                                }
                            }
                        }
                    }
                }
                synchronized(agyStatusLock) {
                    if (request != agyStatusRequest || remote != AuthPreferences.isRemoteEndpoint() ||
                        (if (remote) url != base() else runtimeId != LocalCliJobs.selectedRuntimeId())) return@synchronized
                    res.onSuccess { (cli, job) ->
                        _agyCli.value = cli
                        _agyError.value = null
                        if (job != null && _job.value?.running != true) _job.value = job
                    }.onFailure {
                        val reason = it.message ?: it.javaClass.simpleName
                        _agyError.value = if (remote) "无法连接桥接服务：$reason" else "无法查询本地 AGY CLI：$reason"
                    }
                }
            } finally {
                synchronized(agyStatusLock) {
                    if (request == agyStatusRequest) _checking.value = false
                }
            }
        }
    }

    /** Runs the official installer on the bridge's machine and follows its output. */
    fun installAgy(onFinished: (Boolean) -> Unit = {}) = runAgyJob("install", onFinished)

    private val _agyUpdatedTo = MutableStateFlow<String?>(null)
    /** The agy version the last Check for updates installed (the server was restarted for it), or null. */
    val agyUpdatedTo: StateFlow<String?> = _agyUpdatedTo.asStateFlow()

    /**
     * Runs `agy update` on the bridge's machine (agy's own updater: Google's newest release for that platform, the
     * Android build on Termux) and follows its output. A running hub keeps the agy it started with, so when a newer
     * agy was installed the server restarts right away (chats running a reply are stopped); already up to date:
     * nothing restarts.
     */
    fun updateAgy(context: Context) {
        if (!AuthPreferences.isRemoteEndpoint()) {
            runAgyJob("update") {}
            return
        }
        val app = context.applicationContext
        val endpoint = base()
        runAgyJob("update") { ok ->
            if (!AuthPreferences.isRemoteEndpoint() || endpoint != base()) return@runAgyJob
            // the bridge writes "Updated agy <old> -> <new>." only when the version changed
            val to = _job.value?.log?.let { log ->
                Regex("""^Updated agy (\S+) -> (\S+)\.$""", RegexOption.MULTILINE).findAll(log).lastOrNull()?.groupValues?.get(2)
            }
            if (!ok || to == null) return@runAgyJob
            _agyUpdatedTo.value = to
            DataUiBridge.showToast("agy 已更新到 $to。正在重启服务器以使用它…", false, true)
            ai.antigem.data.local.LocalServerManager.restartServer(app)
        }
    }

    private fun runAgyJob(action: String, onFinished: (Boolean) -> Unit) {
        val label = action.replaceFirstChar { it.uppercase() }
        if (action == "update") _agyUpdatedTo.value = null
        scope.launch {
            if (!AuthPreferences.isRemoteEndpoint()) {
                val started = LocalCliJobs.start("agy", action)
                val runtimeId = started?.runtimeId
                if (started == null || runtimeId == null) {
                    _agyError.value = "$label 启动失败：本地组件管理器不可用或已有任务正在运行"
                    return@launch
                }
                _agyError.value = null
                val finished = LocalCliJobs.observeJob(runtimeId, "agy")
                    .first { it?.id != started.id || it?.running != true }
                refreshAgyCli()
                onFinished(finished?.id == started.id && finished?.exitCode == 0)
                return@launch
            }
            val started = runCatching {
                val req = Request.Builder().url("${base()}/api/agy/cli/$action").post("{}".toRequestBody(null)).build()
                AgyBridgeService.instance.client.newCall(req).execute().use { r ->
                    if (r.code == 404) error("桥接比应用旧（不支持 agy $action）。请更新桥接。")
                    JSONObject(r.body?.string().orEmpty())
                }
            }
            val o = started.getOrElse { _agyError.value = "$label 启动失败：${it.message}"; return@launch }
            if (!o.optBoolean("success")) {
                _agyError.value = o.optString("error").ifBlank { "$label 启动失败" }
                return@launch
            }
            _agyError.value = null
            _job.value = parseJob(o.optJSONObject("job"))
            var consecutiveFailures = 0
            while (true) {
                delay(1500)
                val snap = try {
                    val req = Request.Builder().url("${base()}/api/agy/cli").get().build()
                    AgyBridgeService.instance.client.newCall(req).execute().use { r -> JSONObject(r.body?.string().orEmpty()) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                val j = snap?.let { parseJob(it.optJSONObject("job")) }
                if (snap == null || j == null) {
                    if (++consecutiveFailures >= 20) {
                        _agyError.value = "$label 状态轮询中断，请检查桥接连接后重试"
                        onFinished(false)
                        break
                    }
                    continue
                }
                consecutiveFailures = 0
                _job.value = j
                if (!j.running) {
                    _agyCli.value = AgyCli(snap.optBoolean("installed"), snap.optString("path"), agyVersionOf(snap.optString("version")))
                    onFinished(j.exitCode == 0)
                    break
                }
            }
        }
    }

    // -------------------------------------------------------------------------------- version comparison

    /** `-1` when the bridge is older than the app, `1` when newer, `0` when equal. */
    fun compareBridgeToApp(bridge: String): Int {
        if (bridge == appVersion) return 0
        // bridges built before versioning always reported a fixed "2.0.0": that is an old bridge, not a newer one
        if (bridge == LEGACY_VERSION) return -1
        fun parts(v: String) = v.split('.', '-', '+').map { it.toIntOrNull() ?: 0 }
        val a = parts(bridge); val b = parts(appVersion)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return if (x < y) -1 else 1
        }
        return 0
    }

    // -------------------------------------------------------------------------------- "Later"

    private const val LEGACY_VERSION = "2.0.0"

    private val _snoozedFor = MutableStateFlow<String?>(null)
    /** The bridge version whose update dialog was answered with "Later". Lives only until the app process ends, so the dialog comes back on the next launch. */
    val snoozedFor: StateFlow<String?> = _snoozedFor.asStateFlow()

    fun snooze(bridgeVersion: String) {
        _snoozedFor.value = bridgeVersion
    }
}
