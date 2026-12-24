package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.coroutineContext

/** Kotlin observes the local Rust repository owner and performs the Android environment handoff only. */
internal fun SharedTools.installFromRepository(
    app: Context, tool: SharedTool, licenseAccepted: Boolean, requestedVersion: String?,
    origin: RuntimeEnvironmentIdentity = RuntimeEnvironments.current(app).identity,
) {
    val failure = SharedToolState(retryInstall = true, requestedVersion = requestedVersion)
    startJob(tool, failure) {
        val host = LocalServerManager.ensureRustHost(app)
        val request = JSONObject().put("tool", tool.id).put("acceptSdkLicense", licenseAccepted)
            .put("version", requestedVersion ?: JSONObject.NULL)
        val accepted = host.call("/api/components/install", request, timeoutSeconds = 10).getJSONObject("job")
        val id = accepted.getString("id")
        val result = try {
            update(tool, accepted.forAndroid())
            coroutineContext.ensureActive()
            followRepositoryJob(app, host, tool, accepted)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { host.cancelInstall(tool, id) }
            }
            throw cancelled
        }
        val final = result.forAndroid()
        if (result.optInt("exitCode", -1) != 0) return@startJob final
        update(tool, final.copy(running = true, extracting = true, message = "正在导入到当前 Linux 环境…"))
        val importNote = try {
            autoImportToEnvironment(app, tool, origin, result.optString("version").takeIf { it.isNotBlank() }
                ?: error("Repository job did not return its selected release version"))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            "已下载到仓库，自动导入当前环境失败：${failure.message ?: failure.javaClass.simpleName}"
        }
        final.copy(message = importNote?.takeIf { it.isNotBlank() } ?: final.message)
    }
}

/** Visibility changes never stop, retry, or relaunch the Rust job. */
internal suspend fun SharedTools.restoreRepositoryJobsImpl(context: Context) = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    if (!supported(app) || LocalServerManager.rustHostPaused) return@withContext
    val host = try {
        LocalServerManager.ensureRustHost(app)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return@withContext
    }
    val jobs = try {
        host.call("/api/components/jobs", timeoutSeconds = 5).getJSONArray("jobs")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return@withContext
    }
    for (index in 0 until jobs.length()) {
        val job = jobs.optJSONObject(index) ?: continue
        val tool = SharedTool.entries.firstOrNull { it.id == job.optString("tool") } ?: continue
        synchronized(lock) {
            val current = _states.value[tool]
            if (current?.running == true || current?.repositoryJobId == job.optString("id")) return@synchronized
            if (job.optBoolean("running")) {
                startJob(tool, job.forAndroid().copy(running = false)) {
                    followRepositoryJob(app, host, tool, job).forAndroid()
                }
            } else if (current == null || current.repositoryJobId != null) {
                update(tool, job.forAndroid())
            }
        }
    }
}

private suspend fun SharedTools.followRepositoryJob(
    app: Context, initialHost: RustLocalBridge.Session, tool: SharedTool, accepted: JSONObject,
): JSONObject {
    val id = accepted.getString("id")
    var host = initialHost
    var job = accepted
    while (job.optBoolean("running")) {
        coroutineContext.ensureActive()
        check(job.getString("id") == id && job.getString("tool") == tool.id) { "Component job owner changed" }
        update(tool, job.forAndroid())
        val path = "/api/components/jobs/${tool.id}?wait_ms=20000&id=$id"
        val response = try {
            host.call(path, timeoutSeconds = 25)
        } catch (failure: Exception) {
            if (failure is CancellationException || host.isAlive) throw failure
            host = LocalServerManager.ensureRustHost(app)
            host.call(path, timeoutSeconds = 25)
        }
        job = response.optJSONObject("job")
            ?: throw IOException("Component installation receipt is unavailable: $id")
    }
    check(job.getString("id") == id && job.getString("tool") == tool.id) { "Component job owner changed" }
    return job
}

internal fun SharedTools.cancelRepositoryInstall(tool: SharedTool) {
    val state = _states.value[tool]
    val id = state?.takeIf { it.running && !it.extracting }?.repositoryJobId
    if (id == null) {
        ComponentTasks.cancel(tool.id)
        return
    }
    val host = LocalServerManager.activeRustHost() ?: return
    LocalServerManager.managerScope.launch(Dispatchers.IO) {
        runCatching { host.cancelInstall(tool, id) }
    }
}

data class ComponentInventoryItem(
    val tool: String,
    val kind: String,
    val missing: Boolean,
    val active: String?,
    val bytes: Long,
    val cacheBytes: Long,
)

/** Reads the Rust-owned component inventory (`/api/components/inventory`) for Settings and onboarding. */
suspend fun SharedTools.fetchRepositoryInventory(context: Context): Result<List<ComponentInventoryItem>> =
    withContext(Dispatchers.IO) {
        try {
            val host = LocalServerManager.ensureRustHost(context.applicationContext)
            val payload = host.call("/api/components/inventory", timeoutSeconds = 10)
            val arr = payload.optJSONArray("components") ?: return@withContext Result.success(emptyList())
            val items = buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val tool = item.optString("tool").takeIf { it.isNotBlank() } ?: continue
                    val active = item.optString("active").takeUnless { item.isNull("active") || it.isBlank() }
                    add(
                        ComponentInventoryItem(
                            tool = tool,
                            kind = item.optString("kind").ifBlank { "shared" },
                            missing = if (item.has("missing")) item.optBoolean("missing") else active == null,
                            active = active,
                            bytes = item.optLong("bytes", 0L),
                            cacheBytes = item.optLong("cacheBytes", 0L),
                        )
                    )
                }
            }
            Result.success(items)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }

private fun RustLocalBridge.Session.cancelInstall(tool: SharedTool, id: String) =
    call("/api/components/jobs/${tool.id}/cancel", JSONObject().put("id", id), timeoutSeconds = 5)

private fun JSONObject.forAndroid(): SharedToolState {
    val running = getBoolean("running")
    val exit = optInt("exitCode", -1)
    if (!running && exit == 130) return SharedToolState(repositoryJobId = getString("id"))
    val failed = !running && exit != 0
    val logs = optString("log")
    return SharedToolState(
        running = running,
        message = when {
            running -> logs.lineSequence().lastOrNull().orEmpty().takeLast(512)
            failed -> logs.takeLast(512).ifBlank { "Component installation failed (exit $exit)" }
            else -> logs.takeLast(512)
        },
        failed = failed,
        downloadedBytes = optLong("downloadedBytes", -1).takeIf { it >= 0 },
        totalBytes = optLong("totalBytes", -1).takeIf { it > 0 },
        extracting = optBoolean("extracting"),
        retryInstall = failed,
        requestedVersion = optString("requestedVersion").takeUnless { isNull("requestedVersion") || it.isBlank() },
        repositoryJobId = getString("id"),
    )
}
