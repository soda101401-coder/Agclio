package ai.antigem.data.remote

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.local.AgentAccountVault
import ai.antigem.data.local.LocalServerManager
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Antigravity account switcher (Settings > Antigravity > Account & CLI). The bridge does the work: it keeps copies of
 * agy's login file in ~/.gemini/antigem-accounts and swaps them in through the native Hub. The app only gets emails
 * and dates, never tokens. After a switch the app re-checks the sign-in right away ([AgyBridgeService.agyAccountEvents]).
 */
object AgyAccounts {

    data class Account(
        val name: String,
        val email: String,
        val authMethod: String,
        val savedAt: Long,
        val usedAt: Long,
        val active: Boolean,
        val avatarUrl: String? = null,
    )
    data class Current(val signedIn: Boolean, val email: String, val saved: Boolean, val error: String?)
    data class State(
        val supported: Boolean,
        val current: Current,
        val accounts: List<Account>,
        val partial: Boolean = false,
        val saveBlocked: Boolean = false,
    )

    /** The signed-in login has no saved copy: the caller asks to save it first or to go on without it. */
    class NotSavedException(val email: String) : Exception("$email is not saved")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jsonType = "application/json".toMediaType()

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val accountGeneration = java.util.concurrent.atomic.AtomicLong()
    val executionGeneration: Long get() = accountGeneration.get()
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    @Volatile private var busyRuntimeId: String? = null
    fun busyForRuntime(runtimeId: String): Boolean =
        _busy.value && (busyRuntimeId == null || busyRuntimeId == runtimeId)

    /** Set by the Antigravity backend while it lives (reset in its dispose): a reply is running right now. */
    @Volatile
    var replyRunning: () -> Boolean = { false }
    @Volatile var replyRunningForRuntime: (String) -> Boolean = { replyRunning() }

    @Volatile
    var versionChanging: Boolean = false

    /**
     * After "Add account" cleared the login: the next account that signs in is saved on its own. Only for that
     * sign-in; forgotten once used.
     */
    private data class SaveTarget(
        val scope: String,
        val endpoint: String,
        val headerDigest: String,
        val localGeneration: Long?,
        val hostGeneration: String?,
        val managed: Boolean,
    )
    private data class PendingSave(
        val target: SaveTarget,
        val signedOutObserved: Boolean = false,
        val attemptedEmail: String? = null,
    )
    private val pendingSave = java.util.concurrent.atomic.AtomicReference<PendingSave?>()
    private fun selectedScope(): String = if (LocalServerManager.ownsAgyHub())
        LocalServerManager.agyHubPreviewStatus.value.runtimeId.orEmpty() else base()
    private fun saveTarget(): SaveTarget {
        val binding = if (LocalServerManager.ownsAgyHub()) LocalServerManager.currentAgyHubRpcBinding() else null
        return SaveTarget(
            selectedScope(), base(), java.security.MessageDigest.getInstance("SHA-256")
                .digest(AuthPreferences.currentFramedHeader.orEmpty().toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) },
            binding?.generation, binding?.hostGeneration, managedHub(),
        )
    }
    private fun managedHub() = LocalServerManager.ownsAgyHub() || RemoteServerManager.usesManagedRustAgy()

    fun observeSignedOutForAutoSave() {
        val target = saveTarget()
        pendingSave.updateAndGet { if (it?.target == target) it.copy(signedOutObserved = true) else it }
    }

    fun cancelPendingAutoSave() {
        val target = saveTarget()
        pendingSave.updateAndGet { if (it?.target == target) null else it }
    }

    private fun base() = AuthPreferences.currentBridgeHttpUrl.trimEnd('/')

    private fun parse(o: JSONObject): State {
        val cur = o.optJSONObject("current") ?: JSONObject()
        val arr = o.optJSONArray("accounts")
        val list = buildList {
            if (arr != null) for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                val avatar = a.optString("avatarUrl").ifBlank { a.optString("profilePictureUrl") }.takeIf { it.isNotBlank() }
                add(Account(a.optString("name"), a.optString("email"), a.optString("authMethod"), a.optLong("savedAt"), a.optLong("usedAt"), a.optBoolean("active"), avatar))
            }
        }
        return State(
            supported = o.optBoolean("supported", true),
            current = Current(cur.optBoolean("signedIn"), cur.optString("email"), cur.optBoolean("saved"), cur.optString("error").takeIf { it.isNotBlank() }),
            accounts = list,
            partial = o.optBoolean("partial"),
            saveBlocked = cur.optBoolean("saveBlocked"),
        )
    }

    private suspend fun call(action: String?, body: JSONObject? = null, endpoint: String = base(),
                             runtimeId: String? = null, expectedManaged: Boolean? = null): State {
        val local = runtimeId != null || LocalServerManager.ownsAgyHub()
        val managed = local || RemoteServerManager.usesManagedRustAgy()
        check(base() == endpoint && (expectedManaged == null || expectedManaged == managed)) { "AGY 连接已切换" }
        if (managed) {
            val value = if (local) {
                checkNotNull(runtimeId) { "AGY 运行环境尚未连接" }
                LocalServerManager.agyHubAccounts(action ?: "state", body ?: JSONObject(), runtimeId)
            } else AgyBridgeService.instance.remoteHubAccounts(action ?: "state", body ?: JSONObject())
            if (value.optString("error") == "current_not_saved") throw NotSavedException(value.optString("email"))
            if (!value.optBoolean("success")) error(when (val reason = value.optString("error")) {
                "native_account_unconfirmed" -> "当前原生账户身份尚未确认，未修改账户文件。"
                "account_not_found" -> "已保存账户不存在。"
                "account_changed" -> "账户状态已变化，请刷新后重试。"
                else -> reason.ifBlank { "账户操作未获确认。" }
            })
            return parse(value)
        }
        val url = if (action == null) "$endpoint/api/agy/accounts" else "$endpoint/api/agy/accounts/$action"
        val req = Request.Builder().url(url).apply {
            if (body != null) {
                val legacyBody = if (action == "save") JSONObject() else body
                post(legacyBody.toString().toRequestBody(jsonType))
            } else get()
        }.build()
        AgyBridgeService.instance.client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (r.code == 404 && action == null) error("桥接比应用旧（不支持账号切换）。请更新桥接。")
            val o = runCatching { JSONObject(text) }.getOrElse { error("桥接返回了 HTTP ${r.code}") }
            if (r.code == 409 && o.optString("error") == "current_not_saved") throw NotSavedException(o.optString("email"))
            if (!r.isSuccessful || !o.optBoolean("success")) error(o.optString("error").ifBlank { "桥接返回了 HTTP ${r.code}" })
            return parse(o)
        }
    }

    /** Fresh account observation for execution preflight. A pending account operation invalidates the result. */
    suspend fun currentForExecution(): Current? {
        if (_busy.value || AuthPreferences.currentRemoteMode) return null
        val endpoint = base()
        val generation = accountGeneration.get()
        val rust = LocalServerManager.ownsAgyHub()
        val runtimeId = if (rust) LocalServerManager.agyHubPreviewStatus.value.runtimeId else null
        val result = kotlinx.coroutines.withContext(Dispatchers.IO) { call(null, endpoint = endpoint, runtimeId = runtimeId).current }
        return result.takeIf { generation == accountGeneration.get() && !_busy.value &&
            !AuthPreferences.currentRemoteMode && base() == endpoint && rust == LocalServerManager.ownsAgyHub() &&
            (!rust || (it.error.isNullOrBlank() && LocalServerManager.agyHubPreviewStatus.value.runtimeId == runtimeId)) }
    }

    private val refreshRevision = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var lastContext: Context? = null
    private val autoSavedScopeEmails = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    internal fun onNativeAccountChanged() {
        accountGeneration.incrementAndGet()
        refreshRevision.incrementAndGet()
        if (!_busy.value) refresh()
    }

    internal fun onNativeRuntimeChanged() {
        refreshRevision.incrementAndGet()
        _state.value = null
        _error.value = null
        refresh()
    }

    fun refresh(context: Context? = null) {
        if (context != null) lastContext = context.applicationContext
        if (_busy.value) return
        val revision = refreshRevision.incrementAndGet()
        val rust = LocalServerManager.ownsAgyHub()
        val endpoint = base()
        val environment = AuthPreferences.currentRemoteMode
        val runtimeId = if (rust) LocalServerManager.agyHubPreviewStatus.value.runtimeId else null
        if (rust && LocalServerManager.currentAgyHubRpcBinding(runtimeId) == null) {
            val ctx = context?.applicationContext ?: lastContext
            if (ctx == null) {
                if (_state.value == null) {
                    _state.value = State(
                        supported = true,
                        current = Current(signedIn = false, email = "", saved = false, error = null),
                        accounts = emptyList(),
                    )
                }
                return
            }
            scope.launch {
                val result = runCatching { AgentAccountVault.listAgySavedAccountsCold(ctx) }
                if (revision != refreshRevision.get() || _busy.value ||
                    rust != LocalServerManager.ownsAgyHub() || base() != endpoint ||
                    environment != AuthPreferences.currentRemoteMode) return@launch
                result.onSuccess { cold ->
                    _state.value = State(
                        supported = true,
                        current = Current(
                            signedIn = cold.hasLiveToken,
                            email = cold.liveEmail,
                            saved = cold.currentSaved,
                            error = null,
                        ),
                        accounts = cold.accounts.map { a ->
                            Account(a.name, a.email, a.authMethod, a.savedAt, a.usedAt, a.active, a.avatarUrl)
                        },
                    )
                    _error.value = null
                }.onFailure { _error.value = it.message ?: it.javaClass.simpleName }
            }
            return
        }
        scope.launch {
            val result = runCatching { call(null, endpoint = endpoint, runtimeId = runtimeId) }
            if (revision != refreshRevision.get() || _busy.value ||
                rust != LocalServerManager.ownsAgyHub() || base() != endpoint ||
                environment != AuthPreferences.currentRemoteMode ||
                (rust && LocalServerManager.agyHubPreviewStatus.value.runtimeId != runtimeId)) return@launch
            result.onSuccess { _state.value = it; _error.value = null }
                .onFailure { _error.value = it.message ?: it.javaClass.simpleName }
        }
    }

    /**
     * Runs one action on the bridge, one at a time. [onDone] gets null on success, the failure otherwise
     * ([NotSavedException] when the signed-in login would be lost). [accountChanged]: agy's login was swapped.
     */
    private fun perform(action: String, body: JSONObject, accountChanged: Boolean,
                        onDone: (Throwable?) -> Unit, automatic: Boolean = false) {
        val target = saveTarget()
        val save = action == "save"
        val expectedEmail = if (save) body.optString("expectedSaveEmail") else ""
        val pending = pendingSave.get()?.takeIf { it.target == target }
        if (automatic && (expectedEmail.isBlank() || pending == null || !pending.signedOutObserved ||
                pending.attemptedEmail != null)) return
        if (!_busy.compareAndSet(false, true)) return
        val attempt = if (automatic) pending?.copy(attemptedEmail = expectedEmail) else
            pending?.takeIf { it.attemptedEmail?.equals(expectedEmail, ignoreCase = true) == true }
        if (automatic && !pendingSave.compareAndSet(pending, attempt)) {
            _busy.value = false
            return
        }
        val runtimeId = if (LocalServerManager.ownsAgyHub()) LocalServerManager.agyHubPreviewStatus.value.runtimeId else null
        val account = accountGeneration.get()
        val endpoint = target.endpoint
        fun stillSelected(): Boolean {
            val current = saveTarget()
            return if (save) current == target && accountGeneration.get() == account
            else current.copy(localGeneration = target.localGeneration, hostGeneration = target.hostGeneration) == target
        }
        busyRuntimeId = runtimeId
        refreshRevision.incrementAndGet()
        if (accountChanged) accountGeneration.incrementAndGet()
        scope.launch {
            val res = runCatching {
                // Do not replace a shared credential file while a managed
                // AGY request (including ACP) is still in progress.
                if (accountChanged && (LocalServerManager.ownsAgyHub() || RemoteServerManager.usesManagedRustAgy()) &&
                    (runtimeId?.let(replyRunningForRuntime) ?: replyRunning()))
                    error("AGY 仍有任务正在运行，请先停止任务再切换账户。")
                check(stillSelected()) { "AGY 连接已切换" }
                if (save && target.managed) {
                    if (runtimeId != null) {
                        body.put("expectedSaveGeneration", target.localGeneration ?: -1)
                        body.put("expectedSaveHostGeneration", target.hostGeneration.orEmpty())
                    } else {
                        body.put("expectedSaveEndpoint", target.endpoint)
                        body.put("expectedSaveHeaderDigest", target.headerDigest)
                    }
                }
                call(action, body, endpoint = endpoint, runtimeId = runtimeId, expectedManaged = target.managed.takeIf { save })
            }
            val err = res.exceptionOrNull()
            val confirmedSave = save && res.getOrNull()?.current?.let {
                it.signedIn && it.saved && it.email.equals(expectedEmail, ignoreCase = true)
            } == true
            if (confirmedSave && attempt != null) pendingSave.compareAndSet(attempt, null)
            if (stillSelected()) res.onSuccess { _state.value = it; _error.value = null }
            if (stillSelected() && res.isSuccess && accountChanged) AgyBridgeService.instance.notifyAgyAccountChanged()
            if (stillSelected() && err != null && err !is NotSavedException) _error.value = err.message ?: err.javaClass.simpleName
            busyRuntimeId = null
            _busy.value = false
            // The original operation may have succeeded. Do not report it as a result for a new account or environment.
            kotlinx.coroutines.withContext(Dispatchers.Main) {
                if (!stillSelected()) refresh()
                if ((!save && action != "clear") || stillSelected()) {
                    onDone(err ?: if (save && !confirmedSave)
                        IllegalStateException("保存结果与所选账号未核对，请刷新后检查已保存列表。") else null)
                }
            }
        }
    }

    fun saveCurrent(email: String, automatic: Boolean = false, onDone: (Throwable?) -> Unit = {}) {
        perform("save", JSONObject().put("expectedSaveEmail", email), accountChanged = false, onDone, automatic)
    }

    /**
     * Automatically saves a normally signed-in AGY account once per (scope, email) when the Hub
     * confirms it is not yet cached, preventing credential loss without requiring "Add account".
     */
    fun autoSaveIfUnsaved(email: String, onDone: (Throwable?) -> Unit = {}) {
        val trimmed = email.trim()
        if (trimmed.isBlank() || _busy.value) return
        val st = _state.value ?: return
        if (!st.supported || st.saveBlocked || st.current.saved) return
        val rust = LocalServerManager.ownsAgyHub()
        val runtimeId = if (rust) LocalServerManager.agyHubPreviewStatus.value.runtimeId else null
        if (rust && LocalServerManager.currentAgyHubRpcBinding(runtimeId) == null) return
        val key = "${selectedScope()}|${trimmed.lowercase()}"
        if (!autoSavedScopeEmails.add(key)) return
        perform("save", JSONObject().put("expectedSaveEmail", trimmed), accountChanged = false, onDone = { err ->
            if (err != null) autoSavedScopeEmails.remove(key)
            onDone(err)
        }, automatic = false)
    }

    fun switchTo(
        email: String,
        saveCurrent: Boolean = false,
        force: Boolean = false,
        context: Context? = null,
        onDone: (Throwable?) -> Unit = {},
    ) {
        if (context != null) lastContext = context.applicationContext
        val rust = LocalServerManager.ownsAgyHub()
        val runtimeId = if (rust) LocalServerManager.agyHubPreviewStatus.value.runtimeId else null
        if (rust && LocalServerManager.currentAgyHubRpcBinding(runtimeId) == null) {
            val ctx = context?.applicationContext ?: lastContext
            if (ctx != null) {
                if (!_busy.compareAndSet(false, true)) return
                refreshRevision.incrementAndGet()
                accountGeneration.incrementAndGet()
                scope.launch {
                    val res = AgentAccountVault.restoreAgySavedAccountCold(ctx, email)
                    res.onSuccess { cold ->
                        _state.value = State(
                            supported = true,
                            current = Current(cold.hasLiveToken, cold.liveEmail, cold.currentSaved, null),
                            accounts = cold.accounts.map { a ->
                                Account(a.name, a.email, a.authMethod, a.savedAt, a.usedAt, a.active)
                            },
                        )
                        _error.value = null
                        AgyBridgeService.instance.notifyAgyAccountChanged()
                    }.onFailure { err ->
                        _error.value = err.message ?: err.javaClass.simpleName
                    }
                    _busy.value = false
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        onDone(res.exceptionOrNull())
                    }
                }
                return
            }
        }
        perform("switch", JSONObject().put("email", email).put("saveCurrent", saveCurrent).put("force", force), accountChanged = true, onDone)
    }

    /** Add account: agy is signed out here (no logout call, so saved copies stay valid), ready for another sign-in. */
    fun clearForNewSignIn(saveCurrent: Boolean = false, force: Boolean = false, onDone: (Throwable?) -> Unit = {}) {
        val target = saveTarget()
        perform("clear", JSONObject().put("saveCurrent", saveCurrent).put("force", force), accountChanged = true, onDone = { err ->
            val current = saveTarget()
            if (err == null && current.copy(localGeneration = target.localGeneration, hostGeneration = target.hostGeneration) == target)
                pendingSave.set(PendingSave(current))
            onDone(err)
        })
    }

    fun delete(email: String, onDone: (Throwable?) -> Unit = {}) {
        val normalized = email.trim().lowercase()
        perform("delete", JSONObject().put("email", email), accountChanged = false, onDone = { err ->
            if (err == null && normalized.isNotEmpty()) {
                synchronized(autoSavedScopeEmails) {
                    autoSavedScopeEmails.removeAll { it.endsWith(":$normalized") }
                }
            }
            onDone(err)
        })
    }
}
