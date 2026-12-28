package com.agclio.data.agent.codex

import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.sharedBridgeScope
import com.agclio.data.preferences.AuthPreferences
import com.agclio.data.session.AgclioV2ServicesClient
import com.agclio.data.session.CodexCloudWorkspaceMutationV2Request
import com.agclio.data.session.CodexCloudWorkspaceV2
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A saved Codex Cloud environment ID and display label. */
data class CodexCloudEnv(val id: String, val label: String)

/** Rust owns these product favorites. They are not a native cloud inventory
 * or a send destination. The old device-global preferences cannot establish
 * ownership, so they are never imported or used as a fallback. */
object CodexCloudWorkspace {
    const val DEFAULT_ENV_ID = "asenvcfg_base"
    data class Owner(val scope: String, val bridge: String, val profile: String, val remote: Boolean)
    data class Catalog(val owner: Owner?, val entries: List<CodexCloudEnv>, val error: String? = null)

    private val lock = Mutex()
    private val _catalog = MutableStateFlow(Catalog(null, emptyList()))
    val catalog = _catalog.asStateFlow()

    fun owner(context: Context): Owner {
        val remote = AuthPreferences.isRemoteEndpoint()
        return Owner(RustPublicServices.sharedBridgeScope(), AuthPreferences.currentBridgeHttpUrl.trimEnd('/'),
            if (remote) "default" else AgentPersistentStorage.activeProfile(context), remote)
    }

    fun currentCatalog(context: Context, snapshot: Catalog = _catalog.value): Catalog =
        snapshot.takeIf { it.owner == owner(context) } ?: Catalog(null, emptyList())

    private fun requireCurrent(context: Context, target: Owner) {
        check(owner(context) == target) { "Codex Cloud 收藏所属连接已切换" }
    }

    private fun map(rows: List<CodexCloudWorkspaceV2>) =
        rows.map { CodexCloudEnv(it.id, it.label.ifBlank { it.id }) }

    suspend fun syncFromRust(context: Context): Result<Unit> {
        val target = owner(context)
        return lock.withLock {
            runCatching {
                requireCurrent(context, target)
                if (_catalog.value.owner != target) _catalog.value = Catalog(target, emptyList())
                val rows = AgclioV2ServicesClient.forPinnedSharedBridge().codexCloudWorkspaces(target.profile).getOrThrow()
                requireCurrent(context, target)
                // An authoritative empty list is a valid result, not a migration signal.
                _catalog.value = Catalog(target, map(rows))
            }.onFailure { error ->
                if (error is CancellationException) throw error
                if (owner(context) == target) _catalog.value = currentCatalog(context).copy(owner = target, error = error.message ?: "Codex Cloud 收藏读取失败")
            }
        }
    }

    suspend fun addEnv(context: Context, id: String, label: String): Result<Unit> {
        val cleanId = id.trim()
        val cleanLabel = label.trim().ifBlank { cleanId }
        val target = owner(context)
        return lock.withLock {
            runCatching {
                require(cleanId.isNotBlank() && !cleanId.startsWith("-") && cleanId.none(Char::isWhitespace)) {
                    "请输入有效的环境 ID（不能含空格或以 - 开头）"
                }
                requireCurrent(context, target)
                val receipt = AgclioV2ServicesClient.forPinnedSharedBridge().mutateCodexCloudWorkspaces(
                    CodexCloudWorkspaceMutationV2Request(action = "upsert", id = cleanId, label = cleanLabel),
                    target.profile,
                ).getOrThrow()
                requireCurrent(context, target)
                check(receipt.workspaces.any { it.id == cleanId && it.label == cleanLabel }) {
                    "Codex Cloud 收藏保存未确认，请刷新后检查"
                }
                _catalog.value = Catalog(target, map(receipt.workspaces))
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    fun labelFor(context: Context, envId: String?, snapshot: Catalog = _catalog.value): String {
        val id = envId?.trim().orEmpty()
        if (id.isBlank() || id == DEFAULT_ENV_ID) return "Codex 云端"
        return currentCatalog(context, snapshot).entries.firstOrNull { it.id == id }?.label
            ?: "Codex 云端 · ${id.take(16)}"
    }
}
