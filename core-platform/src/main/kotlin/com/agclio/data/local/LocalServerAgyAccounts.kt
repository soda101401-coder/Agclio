package com.agclio.data.local

import com.agclio.data.local.LocalServerManager.AgyHubPreviewPhase
import com.agclio.data.local.LocalServerManager.AgyHubRpcBinding
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.util.sha256Hex
import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

// Durable cascade ownership is discovered from the authenticated native
// summary stream or reserved before StartCascade. Never infer it from the
// current settings selection when an existing cascade is opened.
private const val CLOUD_CASCADE = "cloud"

private fun LocalServerManager.cascadeOwners() = checkNotNull(agyHubContext) { "Hub context unavailable" }
    .getSharedPreferences("agy_hub_cascade_owners_v1", Context.MODE_PRIVATE)

private fun cascadeOwnerKey(context: Context, cascadeId: String): String {
    val profile = AgentPersistentStorage.activeProfileOrNull(context)?.trim().orEmpty()
    return if (profile.isEmpty()) cascadeId else "$profile::$cascadeId"
}

internal fun LocalServerManager.currentAgyHubRpcBindingImpl(runtimeId: String? = null): AgyHubRpcBinding? {
    val instance = if (runtimeId == null) foregroundHub else hubInstances[runtimeId] ?: return null
    val rpc = instance.rpc ?: return null
    val current = instance.binding ?: return null
    val context = agyHubContext ?: return null
    if (!current.selectionMatches(context)) return null
    return rpc.takeIf { ownsRustHostProcess(current.session) &&
        rpc.hostGeneration == current.session.generation && rpc.generation == current.generation &&
        rpc.port == current.port &&
        rpc.framedHeader == AuthPreferences.currentFramedHeader }
}

internal fun LocalServerManager.isCurrentAgyHubRpcBindingImpl(value: AgyHubRpcBinding): Boolean {
    val current = currentAgyHubRpcBinding(value.runtimeId) ?: return false
    return current.hostGeneration == value.hostGeneration && current.generation == value.generation &&
        current.port == value.port && current.framedHeader == value.framedHeader && current.csrf == value.csrf
}

internal fun LocalServerManager.agyHubCascadeRuntimeIdImpl(context: Context, cascadeId: String): String? =
    context.applicationContext.getSharedPreferences("agy_hub_cascade_owners_v1", Context.MODE_PRIVATE)
        .getString(cascadeOwnerKey(context, cascadeId), null)?.takeUnless { it == CLOUD_CASCADE }

internal fun LocalServerManager.observeAgyHubCascadeImpl(rpc: AgyHubRpcBinding, cascadeId: String, cloud: Boolean): Boolean {
    check(isCurrentAgyHubRpcBinding(rpc)) { "Hub binding changed" }
    require(cascadeId.isNotBlank())
    val owner = if (cloud) CLOUD_CASCADE else rpc.runtimeId
    val context = checkNotNull(agyHubContext) { "Hub context unavailable" }
    val key = cascadeOwnerKey(context, cascadeId)
    val prefs = cascadeOwners()
    val prior = prefs.getString(key, null)
    if (prior != null) {
        if (prior == owner) return true
        if (!cloud && prior != CLOUD_CASCADE &&
            AgentPersistentStorage.canAdoptHistoricalSession(prior, owner)) {
            prefs.edit().putString(key, owner).apply()
            return true
        }
        return false
    }
    prefs.edit().putString(key, owner).apply()
    return true
}

internal fun LocalServerManager.requireAgyHubCascadeImpl(rpc: AgyHubRpcBinding, cascadeId: String, createCloud: Boolean? = null) {
    check(isCurrentAgyHubRpcBinding(rpc)) { "Hub binding changed" }
    require(cascadeId.isNotBlank())
    val context = checkNotNull(agyHubContext) { "Hub context unavailable" }
    val key = cascadeOwnerKey(context, cascadeId)
    val prefs = cascadeOwners()
    val prior = prefs.getString(key, null)
    if (createCloud == null) {
        if (prior != null && prior != CLOUD_CASCADE && prior != rpc.runtimeId &&
            AgentPersistentStorage.canAdoptHistoricalSession(prior, rpc.runtimeId)) {
            prefs.edit().putString(key, rpc.runtimeId).apply()
        } else {
            check(prior == rpc.runtimeId || prior == CLOUD_CASCADE) {
                "AGY 会话所属运行环境无法确认或未连接，请切回原环境并刷新会话。"
            }
        }
    } else {
        val owner = if (createCloud) CLOUD_CASCADE else rpc.runtimeId
        check(prior == null || prior == owner) { "AGY 会话属于其他运行环境。" }
        if (prior == null) {
            check(prefs.edit().putString(key, owner).commit()) { "无法保存 AGY 会话运行环境。" }
        }
    }
}

internal fun LocalServerManager.inheritAgyHubCascadeImpl(rpc: AgyHubRpcBinding, sourceId: String, newId: String) {
    requireAgyHubCascade(rpc, sourceId)
    require(newId.isNotBlank())
    val context = checkNotNull(agyHubContext) { "Hub context unavailable" }
    val sourceKey = cascadeOwnerKey(context, sourceId)
    val newKey = cascadeOwnerKey(context, newId)
    val prefs = cascadeOwners()
    val owner = checkNotNull(prefs.getString(sourceKey, null))
    check(prefs.getString(newKey, owner) == owner && prefs.edit().putString(newKey, owner).commit()) {
        "无法确认分叉会话所属运行环境。"
    }
}

internal fun LocalServerManager.agyHubAuthRequestImpl(expected: AgyHubRpcBinding, login: Boolean): okhttp3.Request {
    check(isCurrentAgyHubRpcBinding(expected)) { "Hub authentication binding changed" }
    val binding = checkNotNull(hubInstances[expected.runtimeId]?.binding)
    check(binding.session.generation == expected.hostGeneration && binding.generation == expected.generation) {
        "Hub authentication binding changed"
    }
    return binding.session.agyHubAuthRequest(expected.runtimeId, expected.generation, login)
}

internal suspend fun <T> LocalServerManager.withStoppedAgyHubStoreImpl(
    isBusy: () -> Boolean,
    runtimeId: String? = null,
    operation: (File) -> T,
): T =
    withContext(Dispatchers.IO) {
        val instance = if (runtimeId == null) foregroundHub else checkNotNull(hubInstances[runtimeId])
        instance.operation.withLock {
            check(!isBusy()) { "AGY is running a task; stop it before using a native archive" }
            val context = checkNotNull(agyHubContext) { "Rust Hub is not ready" }
            val previous = checkNotNull(instance.binding) { "Rust Hub is not ready" }
            check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
            val runtime = previous.plan.environment
            val lease = (runtime as? RuntimeEnvironment.IndependentLinux)?.let {
                LinuxEnvironmentLease.use(context, it.distro)
            }
            try {
                val home = when (runtime) {
                    is RuntimeEnvironment.IndependentLinux -> AgentPersistentStorage.hostAgyHome(context)
                    else -> File(runtime.homePath)
                }.canonicalFile
                check(home.isDirectory) { "AGY environment HOME unavailable" }
                check(!isBusy()) { "AGY is running a task" }
                withContext(NonCancellable) {
                    stopAgyHubPreviewLocked(instance)
                    val result = runCatching {
                        check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                        check(!isBusy()) { "AGY is running a task" }
                        try {
                            previous.session.agyHubRequest(previous.plan.runtime.id, "reserve-store", previous.generation)
                            check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                            operation(home)
                        } finally {
                            // Release even after a lost reservation response.
                            // If release cannot be confirmed, the Rust host
                            // refuses another bind while the reservation remains.
                            previous.session.agyHubRequest(previous.plan.runtime.id, "release-store", previous.generation)
                        }
                    }
                    // Always attempt to rebind once, never repeat an archive mutation.
                    val resumed = try {
                        recoverAgyHubPreviewLocked(context, previous, unchangedBinary = true, instance = instance)
                    } catch (failure: Exception) {
                        publishAgyHubPreview(AgyHubPreviewPhase.FAILED, instance = instance)
                        if (result.isFailure) failure.addSuppressed(result.exceptionOrNull()!!)
                        throw IllegalStateException(
                            if (result.isSuccess) "Archive operation completed; Rust Hub restart failed"
                            else "Archive operation and Rust Hub restart failed", failure)
                    }
                    observeAgyHubPreview(resumed)
                    result.getOrThrow()
                }
            } finally {
                lease?.close()
            }
        }
    }

private fun sha256Email(email: String): String =
    sha256Hex(email.trim().lowercase(java.util.Locale.ROOT))

internal suspend fun LocalServerManager.agyHubAccountsImpl(
    action: String,
    body: JSONObject = JSONObject(),
    runtimeId: String? = null,
): JSONObject =
    withContext(Dispatchers.IO) {
        val instance = if (runtimeId == null) foregroundHub else checkNotNull(hubInstances[runtimeId])
        instance.operation.withLock {
            require(action in setOf("state", "save", "switch", "clear", "delete"))
            val context = checkNotNull(agyHubContext)
            val previous = checkNotNull(instance.binding)
            check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
            val observed = if (action == "state" && instance.status.phase == AgyHubPreviewPhase.READY)
                currentAgyHubRpcBinding(instance.runtimeId)?.takeIf {
                    it.loggedIn == false || (it.loggedIn == true && it.accountIdentity != null)
                } else null
            val rpc = observed ?: checkNotNull(previous.verifyRpc()) { "AGY 原生登录状态尚未确认" }.also {
                publishAgyHubPreview(AgyHubPreviewPhase.READY, previous, it, instance = instance)
            }
            val args = if (action == "save") JSONObject(body.toString()).also {
                if (it.has("expectedSaveEmail")) {
                    val expected = it.optString("expectedSaveEmail")
                    it.remove("expectedSaveEmail")
                    val expectedGeneration = it.optLong("expectedSaveGeneration", -1)
                    it.remove("expectedSaveGeneration")
                    val expectedHost = it.optString("expectedSaveHostGeneration")
                    it.remove("expectedSaveHostGeneration")
                    if (expectedGeneration != rpc.generation || expectedHost != rpc.hostGeneration || expected.isBlank() ||
                        rpc.loggedIn != true || sha256Email(expected) != rpc.accountIdentity)
                        return@withLock JSONObject().put("success", false).put("error", "account_changed")
                }
            } else body
            fun request(prepare: Boolean = false) =
                previous.session.agyHubAccounts(previous.generation, action, args, rpc, prepare)
            if (action !in setOf("switch", "clear")) {
                return@withLock request().also {
                    check(isCurrentAgyHubRpcBinding(rpc)) { "Hub binding changed" }
                }
            }
            val preflight = request(prepare = true)
            if (!preflight.optBoolean("success") || !preflight.optBoolean("requiresRestart", true))
                return@withLock preflight

            withContext(NonCancellable) {
                // Hold the existing guest lease across stop/rebind, so the
                // environment cannot be removed during account replacement.
                val runtime = previous.plan.environment
                val lease = (runtime as? RuntimeEnvironment.IndependentLinux)?.let {
                    LinuxEnvironmentLease.use(context, it.distro)
                }
                try {
                    stopAgyHubPreviewLocked(instance)
                    val result = runCatching {
                        check(previous.selectionMatches(context) && isCurrentRustHost(previous.session))
                        request()
                    }
                    // Even if preflight changed or a reply was lost, resume
                    // the same Hub once; do not repeat the account mutation.
                    val resumed = try {
                        recoverAgyHubPreviewLocked(context, previous, unchangedBinary = true, instance = instance)
                    } catch (failure: Exception) {
                        publishAgyHubPreview(AgyHubPreviewPhase.FAILED, instance = instance)
                        throw failure
                    }
                    try {
                        val changed = result.getOrThrow()
                        if (!changed.optBoolean("success")) return@withContext changed
                        val expected = if (action == "switch") sha256Email(body.optString("email")) else null
                        // A successful file update is not successful sign-in.
                        val verified = withTimeoutOrNull(30_000L) {
                            try {
                                resumed.observations().firstOrNull { status ->
                                    status.optBoolean("rpcReady") &&
                                        (if (expected == null) status.opt("loggedIn") == false
                                        else status.opt("loggedIn") == true && status.optString("accountIdentity") == expected)
                                }?.let { resumed.verifyRpc(observation = it) }
                            } catch (_: java.io.IOException) { null }
                        }
                        if (verified == null) {
                            return@withContext JSONObject().put("success", false)
                                .put("error", "账户文件已更新，但原生登录尚未确认；请检查登录状态")
                        }
                        publishAgyHubPreview(AgyHubPreviewPhase.READY, resumed, verified, instance = instance)
                        resumed.session.agyHubAccounts(resumed.generation, "state", JSONObject(), verified)
                    } finally {
                        observeAgyHubPreview(resumed)
                    }
                } finally {
                    lease?.close()
                }
            }
        }
    }
