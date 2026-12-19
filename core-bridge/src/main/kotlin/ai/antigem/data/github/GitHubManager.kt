package ai.antigem.data.github

import android.content.Context
import android.util.Log
import ai.antigem.data.local.AgentPersistentStorage
import ai.antigem.data.local.LocalCommandResult
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.SharedTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.RemoteServerManager
import com.jcraft.jsch.ChannelExec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/**
 * GitHub through the GitHub CLI (`gh`) of the selected environment or server: installs it with native packages,
 * signs in with the browser (device code) or a token, makes git use those credentials (`gh auth setup-git`),
 * and lists the account's repositories.
 */
object GitHubManager {
    private const val TAG = "GitHubManager"
    private const val HOST = "github.com"
    /** Extra scopes on top of gh's defaults (repo, read:org, gist): workflow lets git push .github/workflows files. */
    private const val EXTRA_SCOPES = "workflow"
    private const val LOGIN_PID_FILE = "\"\${TMPDIR:-/tmp}/antigem-gh-login.pid\""
    const val TOKEN_URL = "https://github.com/settings/tokens/new?scopes=repo,read:org,gist,workflow&description=Agclio"
    const val INSTALL_DOCS_URL = "https://github.com/cli/cli#installation"

    data class Account(
        val login: String,
        val id: Long,
        val name: String?,
        val email: String?,
        val avatarUrl: String?,
        val htmlUrl: String,
        val bio: String?,
        val company: String?,
        val location: String?,
        val blog: String?,
        val publicRepos: Int,
        val privateRepos: Int?,
        val followers: Int,
        val following: Int,
        val plan: String?,
        val createdAt: String?
    ) {
        /** The address GitHub gives every account for commits when the real one is private. */
        val noreplyEmail: String get() = "$id+$login@users.noreply.github.com"
    }

    data class Repo(
        val fullName: String,
        val name: String,
        val owner: String,
        val description: String?,
        val isPrivate: Boolean,
        val isFork: Boolean,
        val isArchived: Boolean,
        val htmlUrl: String,
        val cloneUrl: String,
        val pushedAt: String?,
        val stars: Int,
        val language: String?
    )

    sealed interface Login {
        data object Idle : Login
        data object Starting : Login
        /** gh is waiting for [code] to be entered at [url]. */
        data class WaitingForBrowser(val code: String, val url: String) : Login
        data object Finishing : Login
        data class Failed(val message: String) : Login
    }

    enum class PrerequisiteIssue {
        LOCAL_RUNTIME_NOT_INSTALLED,
        REMOTE_SSH_DISCONNECTED
    }

    data class State(
        val runtimeLabel: String = "",
        val prerequisiteIssue: PrerequisiteIssue? = null,
        val statusError: String? = null,
        val ghInstalled: Boolean? = null,
        val ghVersion: String? = null,
        val gitInstalled: Boolean = true,
        val refreshing: Boolean = false,
        val installing: Boolean = false,
        val installLog: List<String> = emptyList(),
        val installDownloadedBytes: Long? = null,
        val installTotalBytes: Long? = null,
        val installProcessing: Boolean = false,
        val installError: String? = null,
        /** gh has a token for github.com (works offline; [account] needs the network). */
        val signedIn: Boolean = false,
        /** Why the stored token doesn't work (expired, revoked…), from `gh auth status`. */
        val authProblem: String? = null,
        val account: Account? = null,
        val accountError: String? = null,
        val scopes: String? = null,
        val tokenSource: String? = null,
        val gitProtocol: String? = null,
        /** git asks gh for github.com credentials (`gh auth setup-git`). */
        val gitCredentialHelper: Boolean = false,
        val gitUserName: String? = null,
        val gitUserEmail: String? = null,
        val login: Login = Login.Idle,
        val repos: List<Repo> = emptyList(),
        val reposLoading: Boolean = false,
        val reposLoaded: Boolean = false,
        val reposError: String? = null,
        val busy: String? = null,
        val message: String? = null,
        val isError: Boolean = false
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private lateinit var appContext: Context
    private var installJob: Job? = null
    private var loginJob: Job? = null
    private var reposJob: Job? = null
    /** Account state and all operations belong to one immutable runtime selection. */
    private class Target(val id: String, val label: String, val runtime: RuntimeEnvironment?,
        val remote: Boolean, val jobs: Job) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Target>
    }
    private val targetLock = Any()
    @Volatile private var selectedTarget: Target? = null

    private fun selection(): Triple<String, String, RuntimeEnvironment?> {
        if (remote) return Triple("server:" + AuthPreferences.currentBridgeHttpUrl, "远程服务器", null)
        val current = RuntimeEnvironments.current(appContext)
        val distro = RuntimeEnvironments.independentDistro(current)
        return if (distro != null) Triple(current.id, distro.container, current)
        else {
            val label = when (current.identity.type) {
                ai.antigem.data.local.RuntimeEnvironmentType.TERMUX -> "Termux"
                else -> current.id
            }
            Triple(current.id, label, current)
        }
    }

    private fun selectTarget(): Target = synchronized(targetLock) {
        val (id, label, runtime) = selection()
        selectedTarget?.takeIf { it.id == id }?.let { return@synchronized it }
        selectedTarget?.jobs?.cancel()
        val target = Target(id, label, runtime, runtime == null, SupervisorJob(scope.coroutineContext[Job]))
        selectedTarget = target
        installJob = null
        loginJob = null
        reposJob = null
        _state.value = State(runtimeLabel = label)
        target
    }

    private fun launchBound(block: suspend CoroutineScope.() -> Unit): Job {
        val target = selectTarget()
        return scope.launch(target.jobs + target) {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (selectedTarget === target) {
                    val message = failure.message ?: "GitHub 操作失败"
                    _state.update { it.copy(refreshing = false, installing = false, reposLoading = false,
                        busy = null, message = message, isError = true,
                        login = if (it.login is Login.Idle) it.login else Login.Failed(message)) }
                }
            }
        }
    }

    private suspend fun boundTarget(): Target {
        coroutineContext.ensureActive()
        val target = checkNotNull(coroutineContext[Target]) { "Missing GitHub runtime binding" }
        if (selectedTarget !== target || selection().first != target.id)
            throw CancellationException("GitHub runtime changed")
        return target
    }

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        selectTarget()
        scope.launch {
            RuntimeEnvironments.observeCurrent(appContext).collect {
                if (selectedTarget?.id != selection().first) refresh()
            }
        }
    }

    /** In server mode GitHub means the SERVER's gh and git: everything runs there, over the app's SSH connection. */
    val remote: Boolean get() = AuthPreferences.currentRemoteMode

    fun clearMessage() = _state.update { it.copy(message = null, isError = false) }

    private fun report(message: String, isError: Boolean = false) =
        _state.update { it.copy(message = message, isError = isError) }

    // ---------------- shell ----------------

    private val ghEnv = mapOf(
        "GH_NO_UPDATE_NOTIFIER" to "1",
        "GH_SPINNER_DISABLED" to "1",
        "NO_COLOR" to "1",
        "BROWSER" to "true", // the app opens the login page itself
        "DEBIAN_FRONTEND" to "noninteractive"
    )

    private suspend fun shell(
        command: String,
        timeoutSeconds: Long = 30,
        stdin: String? = null,
        onLine: ((String) -> Unit)? = null
    ): LocalCommandResult {
        val target = boundTarget()
        val guardedLine: (String) -> Unit = { line ->
            if (selectedTarget === target && target.jobs.isActive) onLine?.invoke(line)
        }
        val result = if (target.remote) {
            serverShell(command, timeoutSeconds, stdin, guardedLine)
        } else {
            val runtime = checkNotNull(target.runtime)
            check(runtime.isInstalled) { "所选运行环境尚未安装" }
            AgentPersistentStorage.ensureMigrated(appContext, runtime)
            if (RuntimeEnvironments.independentDistro(runtime) != null) {
                if (stdin != null) {
                    val input = stdin.toByteArray(Charsets.UTF_8)
                    try {
                        runtime.executeArgvWithInput(listOf("/bin/sh", "-c", command), input,
                            timeoutSeconds, environment = ghEnv)
                    } finally { input.fill(0) }
                } else runtime.executeCommand(command, timeoutSeconds = timeoutSeconds,
                    customEnv = ghEnv, onOutputLine = guardedLine)
            } else {
                // Preserve the existing Termux launcher; the temporary input is
                // created privately before writing, and never appears in argv.
                var stdinFile: File? = null
                try {
                    val redirect = if (stdin != null) {
                        val file = File.createTempFile("antigem-gh-", ".in", File(runtime.temporaryPath))
                        stdinFile = file
                        check(file.setReadable(false, false) && file.setReadable(true, true))
                        check(file.setWritable(false, false) && file.setWritable(true, true))
                        file.writeText(stdin)
                        q(file.absolutePath)
                    } else "/dev/null"
                    runtime.executeCommand("( $command ) < $redirect", timeoutSeconds = timeoutSeconds,
                        customEnv = ghEnv, onOutputLine = guardedLine)
                } finally { stdinFile?.delete() }
            }
        }
        boundTarget()
        return result
    }

    /** Like RemoteServerManager.exec, but streams lines as they come (the login code is printed long before gh exits). */
    private suspend fun serverShell(
        command: String,
        timeoutSeconds: Long,
        stdin: String?,
        onLine: ((String) -> Unit)?
    ): LocalCommandResult = withContext(Dispatchers.IO) {
        val session = RemoteServerManager.controlSession()
            ?: return@withContext LocalCommandResult(255, "远程服务器 SSH 未连接，请前往「设置 > 服务器」检查连接。", 0)
        val started = System.currentTimeMillis()
        val env = ghEnv.entries.joinToString(" ") { "${it.key}=${RemoteServerManager.q(it.value)}" }
        // a non-login shell may not have gh's usual install folders on PATH
        val script = "export $env PATH=\"\$HOME/.local/bin:\$HOME/bin:/usr/local/bin:/home/linuxbrew/.linuxbrew/bin:\$PATH\"; $command"
        val output = StringBuilder()
        val pending = StringBuilder()
        fun emit(text: String) {
            output.append(text)
            pending.append(text)
            while (true) {
                val nl = pending.indexOf("\n")
                if (nl < 0) break
                onLine?.invoke(pending.substring(0, nl).trimEnd('\r'))
                pending.delete(0, nl + 1)
            }
        }
        val channel = runCatching { session.openChannel("exec") as ChannelExec }
            .getOrElse { return@withContext LocalCommandResult(255, it.message ?: "SSH error", 0) }
        try {
            channel.setCommand("sh -c ${RemoteServerManager.q(script)} 2>&1")
            val input = channel.inputStream
            val stdinStream = channel.outputStream
            channel.connect(10_000)
            runCatching {
                if (stdin != null) stdinStream.write(stdin.toByteArray())
                stdinStream.close()
            }
            val buf = ByteArray(4096)
            val deadline = started + timeoutSeconds * 1000
            while (isActive) {
                while (input.available() > 0) {
                    val n = input.read(buf)
                    if (n < 0) break
                    emit(String(buf, 0, n, Charsets.UTF_8))
                }
                if (channel.isClosed) {
                    while (input.available() > 0) {
                        val n = input.read(buf)
                        if (n < 0) break
                        emit(String(buf, 0, n, Charsets.UTF_8))
                    }
                    break
                }
                if (System.currentTimeMillis() > deadline) {
                    if (pending.isNotEmpty()) onLine?.invoke(pending.toString())
                    return@withContext LocalCommandResult(124, (output.toString() + "\n[timed out]").trim(), System.currentTimeMillis() - started)
                }
                kotlinx.coroutines.delay(40)
            }
            if (pending.isNotEmpty()) onLine?.invoke(pending.toString())
            LocalCommandResult(channel.exitStatus, output.toString().trim(), System.currentTimeMillis() - started)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LocalCommandResult(255, e.message ?: "SSH error", System.currentTimeMillis() - started)
        } finally {
            channel.disconnect()
        }
    }

    private fun q(value: String) = "'" + value.replace("'", "'\\''") + "'"

    // ---------------- status ----------------

    /** [quiet] skips the spinner, for background re-checks. */
    fun refresh(quiet: Boolean = false) = launchBound {
        if (!quiet) _state.update { it.copy(refreshing = true) }
        val target = boundTarget()
        try { refreshNow() } finally {
            if (selectedTarget === target) _state.update { it.copy(refreshing = false) }
        }
    }

    /** Refreshes once, or again after switching between this phone and server mode. */
    fun refreshIfStale() {
        selectTarget()
        if (_state.value.ghInstalled == null) refresh(quiet = true)
    }

    /** Returns what was set up by itself on the way (see [ensureGitReady]), for messages. */
    private suspend fun refreshNow(): List<String> {
        val target = boundTarget()
        if (!target.remote && target.runtime?.isInstalled != true) {
            _state.update {
                it.copy(
                    prerequisiteIssue = PrerequisiteIssue.LOCAL_RUNTIME_NOT_INSTALLED,
                    ghInstalled = null,
                    ghVersion = null,
                    signedIn = false,
                    account = null,
                    repos = emptyList(),
                    reposLoaded = false,
                    statusError = null
                )
            }
            return emptyList()
        }
        if (target.remote && RemoteServerManager.controlSession() == null) {
            _state.update {
                it.copy(
                    prerequisiteIssue = PrerequisiteIssue.REMOTE_SSH_DISCONNECTED,
                    ghInstalled = null,
                    ghVersion = null,
                    signedIn = false,
                    account = null,
                    repos = emptyList(),
                    reposLoaded = false,
                    statusError = null
                )
            }
            return emptyList()
        }
        val script = """
            if command -v git >/dev/null 2>&1; then echo "@@GIT 1"; else echo "@@GIT 0"; fi
            echo "@@GITNAME ${'$'}(git config --global user.name 2>/dev/null)"
            echo "@@GITEMAIL ${'$'}(git config --global user.email 2>/dev/null)"
            echo "@@HELPER ${'$'}(git config --global --get-all credential.https://github.com.helper 2>/dev/null | tr '\n' ' ')"
            command -v gh >/dev/null 2>&1 || { echo "@@NOGH"; exit 0; }
            if version=${'$'}(gh --version 2>&1); then
                printf '@@VER %s\n' "${'$'}(printf '%s\n' "${'$'}version" | head -1)"
            else
                printf '%s\n' "${'$'}version" >&2
                exit 1
            fi
            if gh auth token -h $HOST >/dev/null 2>&1; then echo "@@AUTH 1"; else echo "@@AUTH 0"; fi
            echo "@@STATUS ${'$'}(gh auth status -h $HOST --json hosts 2>/dev/null | tr -d '\n')"
        """.trimIndent()
        val result = try {
            shell(script, 30)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            LocalCommandResult(1, error.message ?: "无法运行 GitHub CLI", 0)
        }
        boundTarget()
        val out = result.output
        fun value(tag: String): String? = out.lineSequence().firstOrNull { it == "@@$tag" || it.startsWith("@@$tag ") }
            ?.removePrefix("@@$tag")?.trim()
        val missing = value("NOGH") != null
        val version = value("VER")?.takeIf { it.isNotBlank() }
        if (result.exitCode != 0 || value("GIT") == null || (!missing && version == null)) {
            val detail = out.lineSequence().filterNot { it.startsWith("@@") }
                .joinToString("\n").takeLast(1000).ifBlank { "无法在当前运行环境中验证 GitHub CLI" }
            _state.update { it.copy(prerequisiteIssue = null, ghInstalled = null, ghVersion = null, signedIn = false, account = null,
                repos = emptyList(), reposLoaded = false, statusError = detail) }
            return emptyList()
        }
        val ghInstalled = !missing && version != null
        val signedIn = ghInstalled && value("AUTH") == "1"
        var scopes: String? = null
        var tokenSource: String? = null
        var gitProtocol: String? = null
        var authProblem: String? = null
        // `gh auth status --json` needs gh 2.57+; older versions just leave these empty
        runCatching {
            val entry = JSONObject(value("STATUS").orEmpty()).optJSONObject("hosts")?.optJSONArray(HOST)
                ?.let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) } }
                ?.let { list -> list.firstOrNull { it.optBoolean("active") } ?: list.firstOrNull() }
            if (entry != null) {
                scopes = entry.optString("scopes").takeIf { it.isNotBlank() }
                tokenSource = entry.optString("tokenSource").takeIf { it.isNotBlank() }
                gitProtocol = entry.optString("gitProtocol").takeIf { it.isNotBlank() }
                val st = entry.optString("state")
                if (st.isNotBlank() && st != "success") authProblem = entry.optString("error").ifBlank { "已保存的 GitHub 登录已失效（$st）。" }
            }
        }
        _state.update {
            it.copy(
                prerequisiteIssue = null,
                gitInstalled = value("GIT") == "1",
                gitUserName = value("GITNAME")?.takeIf { v -> v.isNotBlank() },
                gitUserEmail = value("GITEMAIL")?.takeIf { v -> v.isNotBlank() },
                gitCredentialHelper = value("HELPER")?.contains("auth git-credential") == true,
                ghInstalled = ghInstalled,
                ghVersion = version,
                statusError = null,
                signedIn = signedIn,
                scopes = scopes,
                tokenSource = tokenSource,
                gitProtocol = gitProtocol,
                authProblem = authProblem,
                account = if (signedIn) it.account else null,
                repos = if (signedIn) it.repos else emptyList(),
                reposLoaded = signedIn && it.reposLoaded
            )
        }
        if (!signedIn) return emptyList()
        loadAccount()
        return ensureGitReady()
    }

    /**
     * Signed in (also with `gh auth login` typed in the terminal): makes git use gh's login for github.com, and gives git a
     * commit identity from the GitHub profile when it has none, so clone, commit and push all just work. Returns what it did.
     */
    private suspend fun ensureGitReady(): List<String> {
        val s = _state.value
        if (!s.signedIn || !s.gitInstalled) return emptyList()
        val done = mutableListOf<String>()
        if (!s.gitCredentialHelper && shell("gh auth setup-git -h $HOST", 30).exitCode == 0) {
            _state.update { it.copy(gitCredentialHelper = true) }
            done += "git 已使用你的 GitHub 登录凭据"
        }
        val account = s.account
        if (account != null && (s.gitUserName == null || s.gitUserEmail == null)) {
            val name = s.gitUserName ?: account.name ?: account.login
            val email = s.gitUserEmail ?: account.email ?: account.noreplyEmail
            if (setGitIdentityNow(name, email)) {
                _state.update { it.copy(gitUserName = name, gitUserEmail = email) }
                done += "提交身份已设为 $name <$email>"
            }
        }
        return done
    }

    private suspend fun loadAccount() {
        val r = shell("gh api user", 30)
        val account = runCatching { parseAccount(JSONObject(r.output.substring(r.output.indexOf('{')))) }.getOrNull()
        if (r.exitCode != 0 || account == null) {
            _state.update { it.copy(accountError = r.output.lineSequence().lastOrNull { l -> l.isNotBlank() } ?: "无法加载账号信息（退出码 ${r.exitCode}）") }
            return
        }
        _state.update { it.copy(account = account, accountError = null) }
    }

    private fun JSONObject.str(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private fun parseAccount(o: JSONObject) = Account(
        login = o.getString("login"),
        id = o.optLong("id"),
        name = o.str("name"),
        email = o.str("email"),
        avatarUrl = o.str("avatar_url"),
        htmlUrl = o.str("html_url") ?: "https://github.com/${o.getString("login")}",
        bio = o.str("bio"),
        company = o.str("company"),
        location = o.str("location"),
        blog = o.str("blog"),
        publicRepos = o.optInt("public_repos"),
        privateRepos = if (o.has("total_private_repos") && !o.isNull("total_private_repos")) o.optInt("total_private_repos") else null,
        followers = o.optInt("followers"),
        following = o.optInt("following"),
        plan = o.optJSONObject("plan")?.str("name"),
        createdAt = o.str("created_at")
    )

    // ---------------- install ----------------

    /** Use the selected environment's native package manager on explicit request. */
    fun installGh() {
        val target = selectTarget()
        if (installJob?.isActive == true || target.remote) return
        installJob = launchBound {
            _state.update {
                it.copy(
                    installing = true, installLog = emptyList(), installError = null,
                    installDownloadedBytes = null, installTotalBytes = null, installProcessing = false
                )
            }
            val runtime = checkNotNull(boundTarget().runtime)
            val failure = try {
                val result = SharedTools.installNativeGitHubCli(
                    context = appContext,
                    runtime = runtime,
                    onTransfer = { downloaded, total, processing ->
                        if (selectedTarget === target && target.jobs.isActive) {
                            _state.update {
                                it.copy(
                                    installDownloadedBytes = downloaded,
                                    installTotalBytes = total,
                                    installProcessing = processing
                                )
                            }
                        }
                    }
                ) { line ->
                    if (selectedTarget === target && target.jobs.isActive && line.isNotBlank()) appendInstallLog(line)
                }
                boundTarget()
                appendInstallLog(result)
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                boundTarget()
                (error.message ?: "GitHub CLI 安装失败").also { appendInstallLog(it) }
            }
            boundTarget()
            refreshNow()
            val ok = _state.value.ghInstalled == true
            _state.update {
                it.copy(installing = false, installError = if (ok && failure == null) null else
                    failure ?: it.statusError ?: "安装后无法验证 GitHub CLI。")
            }
            if (ok && failure == null) appendInstallLog("✓ ${_state.value.ghVersion}")
            else if (ok && failure != null) report(failure, true)
        }
    }

    private fun appendInstallLog(line: String) =
        _state.update { it.copy(installLog = (it.installLog + line).takeLast(400)) }

    // ---------------- sign in ----------------

    // "First copy your one-time code: XXXX-XXXX", or "One-time code (XXXX-XXXX) copied to clipboard" when gh copied it itself
    private val codeRegex = Regex("""one-time code\W+([A-Z0-9]{4}-[A-Z0-9]{4})""", RegexOption.IGNORE_CASE)
    private val urlRegex = Regex("""https://\S*/login/device\S*""")

    /**
     * Signs in with the device flow: gh prints a one-time code and waits (up to 15 minutes) until it is entered on
     * github.com/login/device, then saves the token. Without a terminal gh skips its "Press Enter" prompt.
     */
    fun startBrowserLogin() {
        selectTarget()
        if (loginJob?.isActive == true) return
        _state.update { it.copy(login = Login.Starting, message = null) }
        loginJob = launchBound {
            var code: String? = null
            var url = "https://github.com/login/device"
            val lines = mutableListOf<String>()
            // the pid file lets Cancel stop gh, which would otherwise keep polling GitHub until the code expires
            val command = "sh -c 'echo \$\$ > \"\$0\"; exec timeout 960 gh auth login -h $HOST -p https --web -s $EXTRA_SCOPES' $LOGIN_PID_FILE"
            val supervised = boundTarget().runtime?.let { RuntimeEnvironments.independentDistro(it) != null } == true
            val loginCommand = if (supervised) "gh auth login -h $HOST -p https --web -s $EXTRA_SCOPES" else command
            val r = shell(loginCommand, 1000) { line ->
                lines += line
                codeRegex.find(line)?.let { code = it.groupValues[1] }
                urlRegex.find(line)?.let { url = it.value }
                val c = code
                if (c != null && _state.value.login !is Login.WaitingForBrowser) _state.update { it.copy(login = Login.WaitingForBrowser(c, url)) }
                if (line.contains("Authentication complete") || line.contains("Logged in as")) _state.update { it.copy(login = Login.Finishing) }
            }
            if (!supervised) shell("rm -f $LOGIN_PID_FILE", 10)
            if (_state.value.login is Login.Idle) return@launchBound // cancelled
            if (r.exitCode != 0) {
                val reason = lines.lastOrNull { it.isNotBlank() && !it.contains("clipboard") && !it.contains("one-time code") }
                    ?: "gh 退出（退出码 ${r.exitCode}）"
                _state.update { it.copy(login = Login.Failed(if (r.exitCode == 124) "验证码已过期，请重试。" else reason)) }
                return@launchBound
            }
            finishLogin()
        }
    }

    fun cancelLogin() {
        val target = selectTarget()
        _state.update { it.copy(login = Login.Idle) }
        loginJob?.cancel()
        val supervised = target.runtime?.let { RuntimeEnvironments.independentDistro(it) != null } == true
        if (!supervised) launchBound {
            if (boundTarget() === target) shell("kill \$(cat $LOGIN_PID_FILE 2>/dev/null) 2>/dev/null; rm -f $LOGIN_PID_FILE", 10)
        }
    }

    /** Signs in with a personal access token (classic tokens need the repo and read:org scopes). */
    fun loginWithToken(token: String) {
        selectTarget()
        val value = token.trim()
        if (value.isEmpty() || loginJob?.isActive == true) return
        _state.update { it.copy(login = Login.Finishing, message = null) }
        loginJob = launchBound {
            // the token goes in on stdin, never on a command line
            val r = shell("gh auth login -h $HOST -p https --with-token", 60, stdin = value + "\n")
            if (r.exitCode != 0) {
                // gh puts the reason first ("error validating token: HTTP 401: Bad credentials") and a hint after it
                val lines = r.output.lineSequence().filter { it.isNotBlank() }.toList()
                val reason = lines.firstOrNull { it.contains("error", true) } ?: lines.firstOrNull() ?: "gh 退出（退出码 ${r.exitCode}）"
                _state.update { it.copy(login = Login.Failed(reason)) }
                return@launchBound
            }
            finishLogin()
        }
    }

    /** After a sign-in: git gets gh's credentials, and a commit identity from the profile when it has none yet. */
    private suspend fun finishLogin() {
        _state.update { it.copy(login = Login.Finishing) }
        val setup = shell("gh auth setup-git -h $HOST", 30)
        val notes = refreshNow().filter { !it.startsWith("git 已使用") }
        val account = _state.value.account
        _state.update { it.copy(login = Login.Idle) }
        if (setup.exitCode != 0) report("已登录，但 git 凭据配置失败：${setup.output.take(300)}", true)
        else report("已登录为 ${account?.login ?: "GitHub 用户"}，git 已使用此账号" + notes.joinToString("") { "；$it" } + "。")
        loadRepos()
    }

    fun logout() {
        selectTarget()
        val login = _state.value.account?.login
        launchBound {
            _state.update { it.copy(busy = "正在退出登录…") }
            val r = shell("gh auth logout -h $HOST" + (login?.let { " -u ${q(it)}" } ?: ""), 30)
            _state.update { it.copy(busy = null, account = null, repos = emptyList(), reposLoaded = false) }
            refreshNow()
            if (_state.value.signedIn) report(r.output.take(300).ifBlank { "退出登录失败" }, true)
            else report("已退出 GitHub 登录。")
        }
    }

    // ---------------- git ----------------

    /** Makes git use gh's GitHub login for https remotes (clone, pull, push). */
    fun setupGit() = launchBound {
        _state.update { it.copy(busy = "正在配置 git…") }
        val r = shell("gh auth setup-git -h $HOST", 30)
        _state.update { it.copy(busy = null) }
        refreshNow()
        if (r.exitCode == 0) report("git 已使用你的 GitHub 登录凭据。") else report(r.output.take(300).ifBlank { "gh auth setup-git 执行失败" }, true)
    }

    fun setGitIdentity(name: String, email: String) = launchBound {
        _state.update { it.copy(busy = "正在保存 git 身份…") }
        val ok = setGitIdentityNow(name.trim(), email.trim())
        _state.update { it.copy(busy = null) }
        refreshNow()
        if (ok) report("已保存。新提交将使用 ${name.trim()} <${email.trim()}>。") else report("无法保存 git 身份。", true)
    }

    private suspend fun setGitIdentityNow(name: String, email: String): Boolean {
        if (name.isBlank() || email.isBlank()) return false
        return shell("git config --global user.name ${q(name)} && git config --global user.email ${q(email)}", 15).exitCode == 0
    }

    // ---------------- repositories ----------------

    /** Every repository the account owns, collaborates on or can see through its organizations, newest push first. */
    fun loadRepos() {
        selectTarget()
        if (reposJob?.isActive == true) return
        reposJob = launchBound {
            _state.update { it.copy(reposLoading = true, reposError = null) }
            val jq = ".[] | {full_name, name, owner: .owner.login, description, private, fork, archived, html_url, clone_url, pushed_at, stargazers_count, language}"
            val r = shell("gh api --paginate ${q("user/repos?per_page=100&sort=pushed&affiliation=owner,collaborator,organization_member")} --jq ${q(jq)}", 120)
            if (r.exitCode != 0) {
                _state.update { it.copy(reposLoading = false, reposError = r.output.lineSequence().lastOrNull { l -> l.isNotBlank() } ?: "无法加载仓库列表（退出码 ${r.exitCode}）") }
                return@launchBound
            }
            val repos = runCatching { parseRepos(r.output) }.getOrElse {
                Log.w(TAG, "Bad repo list: ${it.message}")
                _state.update { s -> s.copy(reposLoading = false, reposError = "无法解析仓库列表") }
                return@launchBound
            }
            _state.update { it.copy(repos = repos, reposLoading = false, reposLoaded = true) }
        }
    }

    /** `--jq` prints one JSON object per repository; tolerate pretty-printed ones too. */
    private fun parseRepos(text: String): List<Repo> {
        val start = text.indexOf('{').takeIf { it >= 0 } ?: return emptyList()
        val tokener = JSONTokener(text.substring(start))
        val list = mutableListOf<Repo>()
        while (tokener.more()) {
            when (val v = tokener.nextValue()) {
                is JSONObject -> list += parseRepo(v)
                is JSONArray -> for (i in 0 until v.length()) v.optJSONObject(i)?.let { list += parseRepo(it) }
            }
        }
        return list.distinctBy { it.fullName }
    }

    private fun parseRepo(o: JSONObject): Repo {
        val fullName = o.getString("full_name")
        return Repo(
            fullName = fullName,
            name = o.str("name") ?: fullName.substringAfter('/'),
            owner = o.str("owner") ?: fullName.substringBefore('/'),
            description = o.str("description"),
            isPrivate = o.optBoolean("private"),
            isFork = o.optBoolean("fork"),
            isArchived = o.optBoolean("archived"),
            htmlUrl = o.str("html_url") ?: "https://github.com/$fullName",
            cloneUrl = o.str("clone_url") ?: "https://github.com/$fullName.git",
            pushedAt = o.str("pushed_at"),
            stars = o.optInt("stargazers_count"),
            language = o.str("language")
        )
    }
}
