package ai.antigem.data.agent.acp

import ai.antigem.data.session.AcpProviderSource
import ai.antigem.data.session.AgclioSessionClient

import ai.antigem.data.local.hasSharedBridgeCapability

import ai.antigem.data.local.RustPublicServices

import ai.antigem.core.resources.R
import android.app.Application
import android.util.Base64
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.AgyNativeFeedbackLease
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.promptFacts
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeLaunchRequest
import ai.antigem.data.local.RustAcpSocket
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.validateNativeAgyConfig
import ai.antigem.data.agent.opencode.OpenCodePreferences
import ai.antigem.data.agent.AgentChatControlBackend
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.checkpoint.ProjectCheckpoints
import ai.antigem.data.remote.AgyAccounts
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.TokenUsage
import ai.antigem.domain.model.SessionUsageSummary
import ai.antigem.domain.model.MetricSource
import ai.antigem.domain.model.ContextCompactionRecord
import ai.antigem.domain.model.ContextWindowState
import ai.antigem.domain.model.MetricValue
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import ai.antigem.protocol.acp.AcpClient
import ai.antigem.protocol.acp.AcpConnection
import ai.antigem.protocol.acp.AcpRpcException
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import ai.antigem.data.agent.acp.AcpChatBackend.*
import ai.antigem.data.agent.acp.AcpChatBackend.Companion.str

internal fun AcpChatBackend.clearSessionQuota() {
    sessionQuotaRequest++
    sessionQuotaConversation = null
    sessionQuotaJob?.cancel()
    sessionQuotaJob = null
    sessionQuota.value = QuotaState()
}

internal suspend fun AcpChatBackend.readBoundQuota(runtime: RuntimeEnvironment, binding: QuotaState,
    stillBound: () -> Boolean): QuotaState {
    // Use the standalone usage command on current CLI versions.
    // The older headless slash command is only used on known compatible releases.
    val settings = AgyNativeConfigManager(app).inspectForRuntime(AgyNativeConfigKind.SETTINGS, runtime.id)
    check(settings.runtimeId == runtime.id && stillBound()) { "AGY 账号或运行环境已变化。" }
    val native = validateNativeAgyConfig(AgyNativeConfigKind.SETTINGS, settings.text)
    val executable = runtime.resolveExecutable("agy", runtime.homePath)
    val version = runtime.executeArgv(listOf(executable, "--version"), timeoutSeconds = 5,
        workingDir = runtime.homePath)
    val args = if (version.exitCode == 0) agyUsageArguments(version.output.trim(), native["disableSlashCommands"]) else null
    checkNotNull(args) { "当前 AGY 版本或设置不支持安全的独立额度查询，请使用原生终端 /usage。" }
    check(stillBound() && native["modelProvider"]?.let { it == JsonPrimitive("") } != false) {
        "原生账号或模型提供方无法确认，请使用原生终端 /usage。"
    }
    val profile = runtime.executeArgv(listOf(runtime.resolveExecutable("sh", runtime.homePath), "-c",
        "test -z \"\$GEMINI_HOME\$GEMINI_API_KEY\$AGY_ADC_AUTH\" && test \"\$HOME\" = \"\$1\"",
        "agy-usage-profile", runtime.homePath), timeoutSeconds = 5, workingDir = runtime.homePath)
    check(profile.exitCode == 0 && stillBound()) { "非默认账号或数据目录，请使用原生终端 /usage。" }
    val result = runtime.executeArgv(listOf(executable) + args,
        timeoutSeconds = 20, workingDir = runtime.homePath)
    val response = result.output.lineSequence().mapNotNull { line ->
        runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()
    }.firstOrNull { it.str("status") == "SUCCESS" && it.obj("command")?.str("name") == "usage" }
    val data = response?.obj("command")?.obj("data")
    require(result.exitCode == 0 && data != null) { "未收到 AGY 结构化额度数据，请使用原生 /usage 核对。" }
    currentCoroutineContext().ensureActive()
    check(stillBound()) { "AGY 账号或运行环境已变化。" }
    return binding.copy(loading = false, data = data, observedAtMs = System.currentTimeMillis(),
        creditsEnabled = (native["useG1Credits"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull)
}

internal suspend fun AcpChatBackend.fetchCatalogImpl(forceRefresh: Boolean = false): CatalogResult = withContext(Dispatchers.IO) {
    val fetched = runCatching { AcpRegistry.fetchCatalog(app, forceRefresh = forceRefresh) }.getOrNull()
    if (fetched != null) {
        CatalogResult(catalog = fetched, registryAvailable = true)
    } else {
        CatalogResult(
            catalog = AcpRegistry.loadCachedCatalog(app).orEmpty(),
            registryAvailable = false,
        )
    }
}

internal suspend fun AcpChatBackend.scanLocalProvidersImpl(catalog: List<AcpCatalogEntry> = emptyList()): List<AcpProvider> =
    withContext(Dispatchers.IO) {
        val runtime = RuntimeEnvironments.current(app)
        val catalogById = catalog.associateBy { it.id }
        if (!AuthPreferences.currentRemoteMode &&
            RustPublicServices.hasSharedBridgeCapability(AgclioSessionClient.CAPABILITY)
        ) {
            val rustDiscovered = v2Services.discoverAcpProviders(runtime.id).getOrNull()?.providers
            if (!rustDiscovered.isNullOrEmpty()) {
                val existingById = AcpPreferences.get(app).providers.value.associateBy { it.id }
                val mapped = rustDiscovered.mapNotNull { dto ->
                    if (dto.command.isEmpty()) return@mapNotNull null
                    val iconKey = when (dto.registryId) {
                        "codebuddy" -> "codebuddy-code"
                        "github-copilot" -> "github-copilot-cli"
                        "kilocode" -> "kilo"
                        "pi" -> "pi-acp"
                        else -> dto.registryId
                    }
                    val isScanned = dto.source == AcpProviderSource.PATH || dto.source == AcpProviderSource.NPM
                    AcpProvider(
                        id = if (isScanned) "" else dto.id,
                        name = dto.name,
                        command = dto.command,
                        directory = dto.directory,
                        environment = dto.environment,
                        mcpServers = existingById[dto.id]?.mcpServers ?: kotlinx.serialization.json.JsonArray(emptyList()),
                        enabled = dto.enabled,
                        registryId = dto.registryId,
                        usesAgyAccount = dto.usesAgyAccount,
                        iconUrl = dto.iconUrl ?: catalogById[iconKey]?.iconUrl,
                        version = dto.version,
                        managedInstallDir = dto.managedInstallDir,
                        detectedRuntimeId = dto.detectedRuntimeId ?: runtime.id,
                    )
                }.distinctBy { it.command }
                if (mapped.isNotEmpty() &&
                    RuntimeEnvironments.current(app).identity == runtime.identity &&
                    !AuthPreferences.currentRemoteMode
                ) {
                    discoveredCache[runtime.id] = mapped
                    AcpPreferences.get(app).publishLocalDiscovery(runtime.id, mapped)
                    return@withContext mapped
                }
            }
        }
        executionUnavailable(runtime)?.let { error(it) }
        val registryLocal = catalog.flatMap { entry ->
            entry.localCommands.map { cmd ->
                AcpProvider("", entry.name, cmd, registryId = entry.id, iconUrl = entry.iconUrl)
            }
        }
        val known = AgentKind.entries.mapNotNull { AcpPreferences.builtIn(it) }
        val presets = AcpRegistry.builtInCliPresets().map { preset ->
            val iconId = when (preset.registryId) {
                "codebuddy" -> "codebuddy-code"
                "github-copilot" -> "github-copilot-cli"
                "kilocode" -> "kilo"
                "pi" -> "pi-acp"
                else -> preset.registryId
            }
            preset.copy(iconUrl = catalogById[iconId]?.iconUrl)
        }
        val npmLocal = try {
            runtime.installedNpmAcpProviders(catalog)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        val candidates = (known + registryLocal + presets + npmLocal).distinctBy { it.command }

        val prepared = candidates.mapNotNull { provider ->
            currentCoroutineContext().ensureActive()
            val selected = cliRuntime(runtime, provider.directory)
            if (!selected.supportsStdio) return@mapNotNull null
            val directory = runCatching { resolveDirectory(provider.directory, selected) }
                .getOrNull() ?: return@mapNotNull null
            val managed = when (provider.id) {
                "agy", "opencode" -> RuntimeEnvironments.resolveManagedCli(selected, provider.id)
                else -> null
            }
            val configured = if (provider.id == "agy") {
                listOf(managed ?: "agy", "acp", "--disable-telemetry")
            } else {
                provider.command
            }
            val first = configured.firstOrNull().orEmpty()
            val commandForRuntime = if (first.startsWith("/opt/agclio/") &&
                provider.id == "codex" &&
                first.substringAfterLast('/') == "codex-acp"
            ) {
                listOf(first.substringAfterLast('/')) + configured.drop(1)
            } else {
                configured
            }
            val probeNames = buildList {
                if (provider.id == "opencode") {
                    if (managed != null) add(managed)
                    else {
                        add("opencode")
                        add("${selected.homePath}/.opencode/bin/opencode")
                    }
                } else {
                    commandForRuntime.firstOrNull()?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
            if (probeNames.isEmpty()) return@mapNotNull null
            PreparedCandidate(provider, selected, directory, commandForRuntime, probeNames)
        }

        fun batchKeyOf(item: PreparedCandidate) = BatchKey(
            runtimeId = item.selected.id,
            directory = item.directory,
            env = if (item.provider.id == "agy") emptyMap() else item.provider.environment,
        )

        val resolvedByGroup = mutableMapOf<BatchKey, Map<String, String>>()
        for ((key, items) in prepared.groupBy(::batchKeyOf)) {
            currentCoroutineContext().ensureActive()
            val batchRuntime = items.first().selected
            val names = items.flatMap { it.probeNames }.distinct()
            resolvedByGroup[key] = batchRuntime.resolveExecutables(names, key.directory, key.env)
        }

        val found = prepared.mapNotNull { item ->
            val resolved = resolvedByGroup[batchKeyOf(item)].orEmpty()
            val executable = item.probeNames.firstNotNullOfOrNull { resolved[it] } ?: return@mapNotNull null
            val args = if (item.provider.id == "opencode") listOf("acp") else item.configuredCommand.drop(1)
            item.provider.copy(
                command = if (item.provider.id in setOf("codex", "opencode", "agy") && executable.startsWith("/opt/agclio/"))
                    listOf(executable.substringAfterLast('/')) + args
                else listOf(executable) + args,
                environment = item.provider.environment,
                usesAgyAccount = item.provider.usesManagedAgyAccount,
            )
        }.distinctBy { it.command }
        currentCoroutineContext().ensureActive()
        if (RuntimeEnvironments.current(app).identity == runtime.identity && !AuthPreferences.currentRemoteMode) {
            discoveredCache[runtime.id] = found
            AcpPreferences.get(app).publishLocalDiscovery(runtime.id, found)
        }
        found
    }

internal suspend fun AcpChatBackend.discoverImpl(forceRefresh: Boolean = true): Discovery = coroutineScope {
    val catalogDeferred = async { fetchCatalog(forceRefresh = forceRefresh) }
    val catalogResult = catalogDeferred.await()
    val found = scanLocalProviders(catalogResult.catalog)
    Discovery(found, catalogResult.registryAvailable, catalogResult.catalog)
}

internal suspend fun <T> AcpChatBackend.withAgyHistoryClient(
    block: suspend (AcpClient, String) -> T,
): T = withContext(Dispatchers.IO) {
    val runtime = RuntimeEnvironments.current(app)
    executionUnavailable(runtime)?.let { error(it) }
    val provider = checkNotNull(AcpPreferences.builtIn(AgentKind.AGY))
    suspend fun useClient(client: AcpClient): T {
        val result = block(client, runtime.id)
        val current = RuntimeEnvironments.current(app)
        check(current.identity == runtime.identity && current.isInstalled &&
            !AuthPreferences.currentRemoteMode && !AuthPreferences.isRemoteEndpoint()) {
            "运行环境已切换，请重新同步 AGY 历史"
        }
        return result
    }
    activeAgyAccountClient(runtime)?.let { return@withContext useClient(it) }
    val process = launch(runtime, provider, "", applyPermissionMode = false)
    AcpConnection(
        process, onNotification = {}, onPermission = { permissionResult(null) },
        onDiagnostic = {},
    ).use { connection ->
        val client = AcpClient.initialize(connection)
        useClient(client)
    }
}

/** Explicit, read-only discovery. Keep app IDs and Hub IDs in separate namespaces. */
internal suspend fun AcpChatBackend.syncAgyNativeHistoryImpl(): HistorySync = withContext(acpWorker) {
    check(!selectedAgyAuthBusy()) { "AGY 账号操作正在进行" }
    val (runtimeId, account, entries) = withAgyHistoryClient { client, runtimeId ->
        check(client.canListSessions && client.canLoadSession) {
            "当前 AGY CLI 未声明历史列表及加载能力，请更新 CLI 或使用原生终端。"
        }
        suspend fun identity(): String {
            val auth = readAgyAuthStatus(client)
            check(auth?.str("state") == "authenticated") { "请先确认 AGY 登录状态。" }
            return checkNotNull(auth?.let { accountIdentity(it, legacyEmail = true) }) {
                "无法确认历史会话所属账号，请先验证登录。"
            }
        }
        val account = identity()
        val records = linkedMapOf<String, JsonObject>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = client.listSessions(cursor = cursor)
            val sessions = page["sessions"] as? JsonArray
                ?: error("AGY 未返回有效的会话列表")
            for (entry in sessions.filterIsInstance<JsonObject>()) {
                val sessionId = entry.str("sessionId")?.takeIf { it.isNotBlank() } ?: continue
                records.putIfAbsent(sessionId, entry)
            }
            cursor = page.str("nextCursor")
            check(cursor == null || cursors.add(cursor)) { "AGY 会话列表返回重复分页标识" }
            check(cursors.size <= 100) { "AGY 历史列表超过单次同步上限，未导入不完整列表。" }
        } while (cursor != null)
        check(identity() == account) { "AGY 账号已切换，请重新同步。" }
        Triple(runtimeId, account, records.values.toList())
    }
    check(!agyAuthBusy(runtimeId) &&
        RuntimeEnvironments.current(app).id == runtimeId && !AuthPreferences.currentRemoteMode) {
        "运行环境或账号已切换，请重新同步。"
    }
    val observed = mutableAgyAcpAccount.value
    check(observed == null || observed.runtimeId != runtimeId || observed.email == null || observed.email == account) {
        "AGY 账号已切换，请重新验证登录。"
    }
    val runtime = RuntimeEnvironments.current(app)
    val provider = checkNotNull(AcpPreferences.builtIn(AgentKind.AGY))
    val existingIds = sessions.value.values.filter {
        it.transcript.provider.id == "agy" &&
            ai.antigem.data.local.AgentPersistentStorage.canAdoptHistoricalSession(it.transcript.runtimeId, runtimeId)
    }.map { it.transcript.conversation.sessionId }.toSet()
    val imported = linkedMapOf<String, SessionState>()
    var existing = 0
    var skipped = 0
    for (entry in entries) {
        val nativeId = entry.str("sessionId") ?: continue
        if (nativeId in existingIds) { existing++; continue }
        val cwd = entry.str("cwd")?.takeIf { it.startsWith("/") }
        if (cwd == null || runCatching { resolveDirectory(cwd, runtime) }.getOrNull() != cwd) {
            skipped++
            continue
        }
        val updated = entry.str("updatedAt")?.let {
            runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull()
        } ?: 0L
        val conversation = Conversation(
            agent = AgentKind.AGY, acpProvider = provider.id, acpProviderName = provider.name,
            sessionId = nativeId, title = entry.str("title")?.takeIf { it.isNotBlank() } ?: "AGY 会话",
            workspaceUri = cwd, workingDirectory = cwd, updatedAt = updated, createdAt = updated
        )
        val directoryIdentity = if (runtime.identity.type == RuntimeEnvironmentType.INDEPENDENT_LINUX)
            hostWorkspace(cwd)?.absolutePath ?: cwd else cwd
        val transcript = Transcript(conversation, provider, accountIdentity = account,
            runtimeId = runtimeId, nativeSessionDirectory = directoryIdentity)
        imported[conversation.id] = SessionState(transcript)
    }
    imported.values.forEach { transcriptStore.save(it.transcript) }
    mutableSessions.value += imported
    HistorySync(imported.size, existing, skipped)
}

/** Settings may show observed calls only for the currently verified account/runtime.
 * Workspace scope is an exact match, not proof of which configuration supplied the tool. */
internal fun AcpChatBackend.mcpUseObservationsImpl(runtimeId: String, workspace: String?): List<AgyMcpUseObservation> {
    val account = agyAcpAccount.value?.takeIf { it.runtimeId == runtimeId &&
        it.state == "authenticated" && it.verifiedSession }?.email ?: return emptyList()
    if (AuthPreferences.currentRemoteMode || RuntimeEnvironments.current(app).id != runtimeId) return emptyList()
    return sessions.value.values.asSequence().filter { state ->
        val record = state.transcript
        record.provider.id == "agy" && record.runtimeId == runtimeId && record.accountIdentity == account &&
            (workspace == null || selectedDirectory(record.conversation) == workspace ||
                record.nativeSessionDirectory == workspace)
    }.flatMap { state ->
        val record = state.transcript
        mergeAgyMcpHookCalls(state.nativeMcpCalls, state.nativeHookEvents).asSequence().map {
            AgyMcpUseObservation(record.conversation.sessionId, record.conversation.title, it, state.connected)
        }
    }.sortedByDescending { it.call.observedAtMs }.take(128).toList()
}

internal fun AcpChatBackend.quotasImpl(conversationId: String): kotlinx.coroutines.flow.Flow<ai.antigem.data.agent.AgentQuotaStatus?> =
    combine(quota, sessionQuota, sessions, agyAcpAccount) { settings, observed, records, account ->
        val session = records[conversationId]
        val transcript = session?.transcript
        val owner = session?.let { sessionAgyAccount(it) }
        fun matches(snapshot: QuotaState) = owner?.verifiedSession == true &&
            snapshot.runtimeId == owner.runtimeId && snapshot.accountIdentity == owner.email
        when {
            transcript?.provider?.id != "agy" -> null
            session?.connected != true || owner?.verifiedSession != true -> null
            matches(observed) -> observed.toChatQuota()
            matches(settings) && account?.state == "authenticated" &&
                account.runtimeId == owner.runtimeId && account.email == owner.email -> settings.toChatQuota()
            else -> null
        }
    }.distinctUntilChanged()

internal fun AcpChatBackend.refreshQuotasImpl(conversationId: String) {
    val session = stateOrNull(conversationId) ?: return
    val owner = sessionAgyAccount(session)?.takeIf { it.verifiedSession } ?: return
    val account = owner.email ?: return
    val runtime = runtimeForSession(conversationId) ?: return
    if (runtime.id != owner.runtimeId || executionUnavailable(runtime, session.transcript) != null ||
        agyAuthBusy(runtime.id) || AuthPreferences.isRemoteEndpoint()) return
    fun stillBound(): Boolean {
        val actual = stateOrNull(conversationId)?.let { sessionAgyAccount(it) }
        return !agyAuthBusy(runtime.id) && !AuthPreferences.isRemoteEndpoint() &&
            actual?.verifiedSession == true && actual.runtimeId == runtime.id && actual.email == account
    }
    val binding = QuotaState(loading = true, runtimeId = runtime.id, accountIdentity = account)
    if (sessionQuotaJob?.isActive == true && sessionQuota.value == binding &&
        sessionQuotaConversation == conversationId) return
    val request = ++sessionQuotaRequest
    sessionQuotaConversation = conversationId
    sessionQuotaJob?.cancel()
    sessionQuota.value = binding
    sessionQuotaJob = scope.launch {
        try {
            suspend fun verifyAccount() {
                val client = checkNotNull(executors[conversationId]?.client?.takeIf { it.isOpen }) {
                    "原会话的 CLI 连接不可用。"
                }
                val actual = readAgyAuthStatus(client)
                checkAgyAccountRuntime(runtime)
                check(actual?.str("state") == "authenticated" &&
                    accountIdentity(checkNotNull(actual), legacyEmail = true) == account &&
                    executors[conversationId]?.client === client && client.isOpen && stillBound()) {
                    "原会话的 CLI 账号无法确认。"
                }
            }
            verifyAccount()
            val result = readBoundQuota(runtime, binding, ::stillBound)
            verifyAccount()
            if (request == sessionQuotaRequest && stillBound()) sessionQuota.value = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (request == sessionQuotaRequest) sessionQuota.value = binding.copy(
                loading = false, error = failure.message ?: "额度查询失败")
        } finally {
            if (request == sessionQuotaRequest && sessionQuota.value.loading) sessionQuota.value = QuotaState()
        }
    }
}

/** Explicit read-only inspection. Never opens/prompts a child session. */
internal suspend fun AcpChatBackend.inspectAgyNativeChildrenImpl(id: String, childId: String? = null): AgyNativeChildSnapshot =
    inspectAgyBoundRecord(id) { runtime, root -> AgyNativeChildHistory.inspect(app, runtime, root, childId) }

internal suspend fun AcpChatBackend.inspectAgyNativeTasksImpl(id: String): AgyNativeTaskSnapshot =
    inspectAgyBoundRecord(id) { runtime, root -> AgyNativeChildHistory.inspectTasks(app, runtime, root) }

internal suspend fun <T> AcpChatBackend.inspectAgyBoundRecord(id: String, reader: suspend (RuntimeEnvironment, String) -> T): T =
    withContext(acpWorker) {
        val before = state(id).transcript
        check(before.provider.id == "agy" && before.conversation.sessionId.isNotBlank()) {
            "请先连接当前 AGY 原生会话。"
        }
        val owner = runtimeForSession(id) ?: error("此 ACP 会话的原运行环境不可用。")
        val runtime = owner
        executionUnavailable(runtime, before)?.let { error(it) }
        val executor = executors[id] ?: error("请先连接当前 AGY 原生会话。")
        val client = executor.client?.takeIf { it.isOpen } ?: error("请先连接当前 AGY 原生会话。")
        val revision = executor.connectionRevision
        val account = before.accountIdentity ?: error("无法确认当前会话的账号归属。")
        val root = before.conversation.sessionId
        fun verify() {
            val current = stateOrNull(id)?.transcript ?: error("会话已关闭。")
            check(executors[id] === executor && executor.connectionRevision == revision &&
                executor.client === client && client.isOpen && !agyAuthBusy(runtime.id) &&
                !AuthPreferences.currentRemoteMode && executor.runtime?.id == runtime.id &&
                current.provider.id == "agy" && current.runtimeId == before.runtimeId &&
                current.conversation.sessionId == root && current.accountIdentity == account &&
                current.authentication?.let { it.str("state") == "authenticated" && accountIdentity(it, true) == account } == true) {
                "AGY 会话、账号或运行环境已变化，请重新连接后查看。"
            }
        }
        refreshAgentAccount(id, executor, client)
        verify()
        val snapshot = reader(runtime, root)
        refreshAgentAccount(id, executor, client)
        verify()
        snapshot
    }
