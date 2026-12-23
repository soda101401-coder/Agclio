package ai.antigem.data.agent.extensions

import android.content.Context
import ai.antigem.data.local.SharedMcpCatalogStore
import ai.antigem.data.agent.agy.AgyMcpManager
import ai.antigem.data.agent.agy.AgyNativeConfigManager
import ai.antigem.data.agent.agy.AgyNativeConfigKind
import ai.antigem.data.agent.agy.AgyNativeConfigTarget
import ai.antigem.data.agent.agy.AgyNativeConfigSnapshot
import ai.antigem.data.agent.agy.validateNativeAgyConfig
import ai.antigem.data.agent.agy.AgyConfigPatch
import kotlinx.coroutines.NonCancellable
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.claude.ClaudeConfigManager
import ai.antigem.data.agent.claude.ClaudeMcpAddRequest
import ai.antigem.data.agent.codex.CodexSessionFacade
import ai.antigem.data.agent.dsh.DshChatBackend
import ai.antigem.data.agent.opencode.OpenCodeSessionFacade
import ai.antigem.data.daemon.IdeApiClient
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AndroidAutomationMcpPreset
import ai.antigem.domain.model.AgentKind
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

@Serializable
data class SharedMcpDefinition(
    val name: String,
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
    val command: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val id: String = UUID.randomUUID().toString().replace("-", ""),
    val assignments: Set<String> = emptySet()
) {
    val remote: Boolean get() = url.isNotBlank()
    /** Native MCP name shared by every provider; DSH accepts at most 32 characters. */
    val nativeName: String get() = "agclio_" + name.take(12) + "_" + id.take(12)
    /** Older long native names stay readable so existing native assignments remain attached. */
    internal val legacyNativeName: String get() = "agclio_" + name.take(32) + "_" + id.take(12)

    internal fun validate() {
        require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")))
        require(id.matches(Regex("[a-f0-9]{32}")))
        require(if (remote) {
            val uri = URI(url)
            uri.scheme in listOf("http", "https") && !uri.host.isNullOrBlank() && uri.userInfo == null && command.isEmpty() && env.isEmpty()
        } else command.isNotEmpty() && command.first().isNotBlank() && headers.isEmpty())
    }
}

enum class SharedMcpState { OFF, ASSIGNED, PENDING_SESSION, MISSING, CONFLICT, UNAVAILABLE }

data class SharedMcpSnapshot(
    val definitions: List<SharedMcpDefinition>,
    val states: Map<String, Map<AgentKind, SharedMcpState>>,
    val nativeAgyEnabled: Map<String, Boolean?> = emptyMap(),
    val editable: Set<String> = emptySet(),
    val nativeAgyScope: Boolean = false,
    val acpAssigned: Set<String> = emptySet(),
    val acpAvailable: Boolean = false,
)

/** App-private catalog; native configuration is a projection, not the source of definitions.
 * Assignment records are scoped to the selected local runtime and never auto-replayed.
 */
class SharedMcpManager(
    context: Context,
    private val agy: AgyMcpManager,
    private val claude: ClaudeConfigManager?,
    private val codex: CodexSessionFacade?,
    private val openCode: OpenCodeSessionFacade?,
    private val enabledAgents: Set<AgentKind>,
    private val dsh: DshChatBackend? = null
) {
    private val app = context.applicationContext
    private val nativeAgy = AgyNativeConfigManager(app)
    private var catalogSnapshot: SharedMcpCatalogStore.Snapshot? = null
    private val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }

    private data class Native(val config: JsonObject?, val writable: Boolean = true)

    private suspend fun load(): List<SharedMcpDefinition> {
        val snapshot = SharedMcpCatalogStore.read(app)
        val definitions = decodeCatalog(snapshot.content)
        catalogSnapshot = snapshot
        return definitions
    }

    private suspend fun save(list: List<SharedMcpDefinition>) {
        catalogSnapshot = SharedMcpCatalogStore.write(
            app, checkNotNull(catalogSnapshot), json.encodeToString(list))
    }

    private fun scopeId(): String {
        check(!AuthPreferences.isRemoteEndpoint()) { "Shared MCP assignment is only available for the current local runtime" }
        return RuntimeEnvironments.current(app).id
    }

    private fun checkScope(id: String) {
        check(scopeId() == id) { "Agent runtime changed; reopen shared MCP settings" }
    }

    private fun targetKey(scope: String, agent: AgentKind): String = scope + "|" + agent.name

    // Native file assignments must not silently become ACP session assignments.
    private fun agyAcpSelected(): Boolean = AcpPreferences.get(app).provider(AgentKind.AGY)?.id == "agy"
    private fun agyOtherAcpSelected(): Boolean =
        AcpPreferences.get(app).provider(AgentKind.AGY)?.let { it.id != "agy" } == true

    private fun available(agent: AgentKind): Boolean = agent in enabledAgents && when (agent) {
        AgentKind.AGY -> true
        AgentKind.CLAUDE -> claude != null
        AgentKind.CODEX -> codex != null
        AgentKind.OPENCODE -> openCode != null
        AgentKind.DSH -> dsh != null && dsh.connected.value
    }

    internal fun assignedAgents(def: SharedMcpDefinition): Set<AgentKind> =
        AgentKind.entries.filter { agent ->
            def.assignments.any { it.split('|').getOrNull(1) == agent.name }
        }.toSet()

    /** Another user/native MCP already serves this phone endpoint; never duplicate it. */
    internal suspend fun hasOtherPhoneBinding(agent: AgentKind, def: SharedMcpDefinition): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                try {
                    read(agent, scopeId()).entries.any { (name, native) ->
                        name != def.nativeName && name != def.legacyNativeName &&
                            native.config?.let { hasPhoneMcpBinding(it, name) } == true
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            }
        }

    private suspend fun nativeAgySnapshot(workspace: String?): AgyNativeConfigSnapshot =
        nativeAgy.inspect(AgyNativeConfigTarget(AgyNativeConfigKind.MCP, workspace = workspace))

    private fun nativeAgyKey(scope: String, snapshot: AgyNativeConfigSnapshot) =
        "$scope|AGY|native|${snapshot.path}"

    private fun nativeAgyEntries(snapshot: AgyNativeConfigSnapshot): Map<String, Native> =
        (validateNativeAgyConfig(snapshot.kind, snapshot.text)["mcpServers"] as? JsonObject).orEmpty()
            .mapValues { Native(it.value as? JsonObject) }

    private fun nativeAgyExpected(def: SharedMcpDefinition) = nativeMcpConfig(def, AgentKind.AGY)

    private fun nativeEntryKey(def: SharedMcpDefinition, entries: Map<String, Native>): String? {
        if (entries[def.nativeName] != null) return def.nativeName
        if (def.legacyNativeName != def.nativeName && entries[def.legacyNativeName] != null) return def.legacyNativeName
        return null
    }

    private fun nativeAgyEntryKey(def: SharedMcpDefinition, entries: Map<String, Native>): String? =
        nativeEntryKey(def, entries)

    private fun nativeAgyMatches(def: SharedMcpDefinition, entry: JsonObject): Boolean {
        val expected = nativeAgyExpected(def)
        return matchesMcpConfig(expected, entry) &&
            (if (def.remote) entry["url"] == null else entry["serverUrl"] == null && entry["url"] == null)
    }

    private fun nativeOnlyInScope(def: SharedMcpDefinition, scope: String): Boolean =
        def.assignments.isNotEmpty() && def.assignments.all { it.startsWith("$scope|AGY|native|") }

    private suspend fun resolveNativeAssignment(scope: String, key: String): AgyNativeConfigSnapshot {
        val prefix = "$scope|AGY|native|"
        require(key.startsWith(prefix))
        val path = key.removePrefix(prefix)
        val global = nativeAgySnapshot(null)
        val snapshot = if (path == global.path) global else {
            require(path.endsWith("/.agents/mcp_config.json"))
            nativeAgySnapshot(path.removeSuffix("/.agents/mcp_config.json"))
        }
        check(nativeAgyKey(scope, snapshot) == key) { "Native assignment path changed" }
        return snapshot
    }

    suspend fun setNativeAgyEnabled(id: String, enabled: Boolean, workspace: String? = null) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val scope = scopeId()
            check(agyAcpSelected() && available(AgentKind.AGY))
            val def = load().single { it.id == id }
            val before = nativeAgySnapshot(workspace)
            checkScope(scope)
            check(agyAcpSelected() && nativeAgyKey(scope, before) in def.assignments)
            val entries = nativeAgyEntries(before)
            val entryKey = nativeAgyEntryKey(def, entries)
            val entry = entryKey?.let { entries[it]?.config }
            check(entry != null && nativeAgyMatches(def, entry)) { "Native MCP configuration conflict" }
            val key = checkNotNull(entryKey)
            val after = nativeAgy.patch(before, listOf("mcpServers", key, "disabled"), JsonPrimitive(!enabled))
            check(nativeAgyEntries(after)[key]?.config?.get("disabled") == JsonPrimitive(!enabled))
        }
    }

    private fun nativeAgyState(def: SharedMcpDefinition, scope: String, snapshot: AgyNativeConfigSnapshot?): SharedMcpState {
        if (snapshot == null) return SharedMcpState.UNAVAILABLE
        val tracked = nativeAgyKey(scope, snapshot) in def.assignments
        val legacy = snapshot.target.workspace == null && agyAcpAssignment(scope) in def.assignments
        val entries = nativeAgyEntries(snapshot)
        val entry = nativeEntryKey(def, entries)?.let { entries[it]?.config }
        return when {
            entry == null -> if (tracked || legacy) SharedMcpState.MISSING else SharedMcpState.OFF
            tracked && nativeAgyMatches(def, entry) -> SharedMcpState.ASSIGNED
            else -> SharedMcpState.CONFLICT
        }
    }

    private suspend fun agyConfig(): JsonObject {
        val raw = IdeApiClient.getMcpConfig() ?: error("AGY configuration unavailable")
        return Json.parseToJsonElement(raw.ifBlank { "{}" }).jsonObject
    }

    private suspend fun read(agent: AgentKind, scope: String): Map<String, Native> {
        check(available(agent)) { "Agent unavailable" }
        return when (agent) {
            AgentKind.AGY -> (agyConfig()["mcpServers"] as? JsonObject).orEmpty()
                .mapValues { Native(it.value as? JsonObject) }
            AgentKind.CLAUDE -> checkNotNull(claude).nativeMcpServers(scope).associate {
                it.name to Native(it.config, it.scope.equals("user", ignoreCase = true))
            }
            AgentKind.CODEX -> checkNotNull(codex).configuredMcpServers().getOrThrow()
                .mapValues { Native(it.value as? JsonObject) }
            AgentKind.OPENCODE -> checkNotNull(openCode).client.mcpList().getOrThrow().associate {
                it.name to Native(it.config, it.saved)
            }
            AgentKind.DSH -> checkNotNull(dsh).configuredMcpServers().getOrThrow()
                .mapValues { Native(it.value) }
        }
    }

    private fun expected(def: SharedMcpDefinition, agent: AgentKind): JsonObject = nativeMcpConfig(def, agent,
        if (agent == AgentKind.AGY && !def.remote) RuntimeEnvironments.current(app).processEnvironmentDefaults() else emptyMap())

    private fun matches(def: SharedMcpDefinition, agent: AgentKind, entry: Native): Boolean =
        entry.writable && entry.config != null && matchesMcpConfig(expected(def, agent), entry.config)

    private fun hasSavedOpenCodeEntry(def: SharedMcpDefinition, entries: Map<String, Native>): Boolean =
        entries[def.nativeName]?.writable == true || entries[def.legacyNativeName]?.writable == true

    private fun state(def: SharedMcpDefinition, agent: AgentKind, scope: String, entries: Map<String, Native>?): SharedMcpState {
        if (entries == null) return SharedMcpState.UNAVAILABLE
        val tracked = targetKey(scope, agent) in def.assignments
        if (agent == AgentKind.OPENCODE && tracked && !hasSavedOpenCodeEntry(def, entries)) return SharedMcpState.MISSING
        val entry = nativeEntryKey(def, entries)?.let { entries[it] }
        return when {
            entry == null -> if (tracked) SharedMcpState.MISSING else SharedMcpState.OFF
            tracked && matches(def, agent, entry) -> SharedMcpState.ASSIGNED
            else -> SharedMcpState.CONFLICT
        }
    }

    suspend fun snapshot(agyWorkspace: String? = null): SharedMcpSnapshot = withContext(Dispatchers.IO) {
        mutex.withLock {
            val defs = load()
            if (defs.isEmpty()) return@withLock SharedMcpSnapshot(defs, emptyMap())
            val scope = if (!AuthPreferences.isRemoteEndpoint()) scopeId() else null
            val configs = if (scope == null) emptyMap() else coroutineScope {
                AgentKind.entries.associateWith { agent ->
                    async {
                        if (!available(agent) || (agent == AgentKind.AGY &&
                            (agyAcpSelected() || agyOtherAcpSelected()))) null else try { read(agent, scope) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                    }
                }.mapValues { it.value.await() }
            }
            val native = if (scope != null && available(AgentKind.AGY) && agyAcpSelected()) try {
                nativeAgySnapshot(agyWorkspace)
            } catch (cancelled: CancellationException) { throw cancelled }
              catch (_: Exception) { null } else null
            if (scope != null) checkScope(scope)
            SharedMcpSnapshot(defs, defs.associate { def ->
                def.id to AgentKind.entries.associateWith { agent ->
                    when {
                        scope == null -> SharedMcpState.UNAVAILABLE
                        agent == AgentKind.AGY && agyAcpSelected() -> nativeAgyState(def, scope, native)
                        else -> state(def, agent, scope, configs[agent])
                    }
                }
            }, nativeAgyEnabled = defs.associate { def ->
                val entries = native?.let(::nativeAgyEntries)
                val entry = entries?.let { nativeEntryKey(def, it)?.let { key -> it[key]?.config } }
                val enabled = when (val disabled = entry?.get("disabled")) {
                    null -> if (entry == null) null else true
                    JsonPrimitive(true) -> false
                    JsonPrimitive(false) -> true
                    else -> null
                }
                def.id to enabled
            }, editable = defs.filter { it.assignments.isEmpty() ||
                (scope != null && agyAcpSelected() && nativeOnlyInScope(it, scope)) }.map { it.id }.toSet(),
                nativeAgyScope = native != null,
                acpAssigned = if (scope == null) emptySet() else defs.filter { genericAcpAssignment(scope) in it.assignments }.map { it.id }.toSet(),
                acpAvailable = scope != null)
        }
    }

    suspend fun add(definition: SharedMcpDefinition) = withContext(Dispatchers.IO) {
        mutex.withLock {
            definition.validate()
            require(definition.assignments.isEmpty())
            val list = load()
            check(list.none { it.name.equals(definition.name, true) || it.nativeName == definition.nativeName }) {
                "A shared MCP with this name already exists"
            }
            save(list + definition)
        }
    }

    suspend fun replace(definition: SharedMcpDefinition) = withContext(Dispatchers.IO) {
        mutex.withLock {
            definition.validate()
            val list = load()
            val old = list.single { it.id == definition.id }
            require(old.name == definition.name && definition.assignments.isEmpty()) { "Shared MCP identity cannot change" }
            if (old.assignments.isEmpty()) {
                save(list.map { if (it.id == definition.id) definition else it })
                return@withLock
            }
            val scope = scopeId()
            check(agyAcpSelected() && nativeOnlyInScope(old, scope)) {
                "Detach non-native or other-runtime assignments before editing"
            }
            check(old.remote == definition.remote) { "Detach before changing transport" }
            val oldConfig = nativeAgyExpected(old)
            val newConfig = nativeAgyExpected(definition)
            val plans = old.assignments.sorted().map { key ->
                val before = resolveNativeAssignment(scope, key)
                val entries = nativeAgyEntries(before)
                val entryKey = nativeEntryKey(old, entries)
                val entry = entryKey?.let { entries[it]?.config }
                check(entry != null && nativeAgyMatches(old, entry)) { "Native MCP configuration conflict or missing assignment" }
                var text = before.text
                for ((field, value) in newConfig) {
                    if (oldConfig[field] != value) text = AgyConfigPatch.change(before.kind, text,
                        listOf("mcpServers", checkNotNull(entryKey), field), value)
                }
                before to text
            }
            val written = mutableListOf<Pair<AgyNativeConfigSnapshot, AgyNativeConfigSnapshot>>()
            try {
                for ((before, text) in plans) {
                    checkScope(scope)
                    check(agyAcpSelected())
                    val after = nativeAgy.save(before, text)
                    written += before to after
                }
                save(list.map { if (it.id == definition.id) definition.copy(assignments = old.assignments) else it })
            } catch (failure: Throwable) {
                // No multi-file atomic commit exists; roll back only our verified writes.
                withContext(NonCancellable) {
                    for ((before, after) in written.asReversed()) {
                        runCatching { nativeAgy.save(after, before.text) }
                    }
                }
                throw failure
            }
        }
    }

    /** Toggle forwarding a shared MCP server to generic ACP sessions over session/new mcpServers. */
    suspend fun assignGenericAcp(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val scope = scopeId()
            val key = genericAcpAssignment(scope)
            val list = load()
            val def = list.single { it.id == id }
            val updated = if (enabled) def.assignments + key else def.assignments - key
            save(list.map { if (it.id == id) it.copy(assignments = updated) else it })
        }
    }

    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val list = load()
            check(list.single { it.id == id }.assignments.isEmpty()) { "Detach this MCP from all runtimes before removing it" }
            save(list.filterNot { it.id == id })
        }
    }

    suspend fun assign(id: String, agent: AgentKind, enable: Boolean, agyWorkspace: String? = null) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val scope = scopeId()
            val list = load()
            val def = list.single { it.id == id }
            if (agent == AgentKind.AGY && agyAcpSelected()) {
                check(available(agent))
                val before = nativeAgySnapshot(agyWorkspace)
                checkScope(scope)
                check(agyAcpSelected()) { "AGY protocol changed; reopen shared MCP settings" }
                val key = nativeAgyKey(scope, before)
                val legacy = agyAcpAssignment(scope).takeIf { agyWorkspace == null }
                val entries = nativeAgyEntries(before)
                val entryKey = nativeAgyEntryKey(def, entries)
                val entry = entryKey?.let { entries[it]?.config }
                val expected = nativeAgyExpected(def)
                suspend fun record(attached: Boolean) {
                    val retained = if (legacy == null) def.assignments else def.assignments - legacy
                    val next = if (attached) retained + key else retained - key
                    save(list.map { if (it.id == id) def.copy(assignments = next) else it })
                }
                if (enable) {
                    if (entry != null) {
                        check(key in def.assignments && nativeAgyMatches(def, entry)) {
                            "Native MCP name conflict; no configuration overwritten"
                        }
                    } else {
                        // Persist intent before creation; interrupted writes remain visible as MISSING.
                        record(true)
                        checkScope(scope)
                        val after = nativeAgy.patch(before, listOf("mcpServers", def.nativeName), expected)
                        check(nativeAgyEntries(after)[def.nativeName]?.config == expected)
                    }
                    record(true)
                } else {
                    if (entry != null) {
                        // Refuse to remove user-added or changed fields, including tool settings.
                        check(key in def.assignments && nativeAgyMatches(def, entry) &&
                            JsonObject(entry - "disabled") == expected &&
                            (entry["disabled"] == null || entry["disabled"] in listOf(JsonPrimitive(true), JsonPrimitive(false)))) {
                            "Native MCP has been customized; remove or reconcile it in native settings first"
                        }
                        val removeKey = checkNotNull(entryKey)
                        val after = nativeAgy.patch(before, listOf("mcpServers", removeKey), null)
                        check(removeKey !in nativeAgyEntries(after))
                    }
                    record(false)
                }
                return@withLock
            }
            check(agent != AgentKind.AGY || !agyOtherAcpSelected()) { "Custom ACP provider is not the native AGY target" }
            val key = targetKey(scope, agent)
            val entries = read(agent, scope)
            val entryKey = nativeEntryKey(def, entries)
            val entry = entryKey?.let { entries[it] }
            checkScope(scope)
            suspend fun record(attached: Boolean) {
                val next = if (attached) def.assignments + key else def.assignments - key
                save(list.map { if (it.id == id) def.copy(assignments = next) else it })
            }
            if (enable) {
                if (entry != null) {
                    check(key in def.assignments && matches(def, agent, entry)) { "Native MCP name conflict; no configuration overwritten" }
                    return@withLock
                }
                // Persist intent first; an interrupted write must not orphan an untracked config.
                record(true)
                checkScope(scope)
                write(def, agent, true, def.nativeName, scope)
                checkScope(scope)
                val actual = read(agent, scope)[def.nativeName]
                check(actual != null && matches(def, agent, actual)) { "Native configuration written but could not be verified" }
            } else {
                val missingOpenCodeOverlay = agent == AgentKind.OPENCODE && key in def.assignments && !hasSavedOpenCodeEntry(def, entries)
                if (entry != null && !missingOpenCodeOverlay) {
                    check(key in def.assignments && matches(def, agent, entry)) { "Native MCP changed outside the catalog; no configuration removed" }
                    checkScope(scope)
                    write(def, agent, false, checkNotNull(entryKey), scope)
                    checkScope(scope)
                    val after = read(agent, scope)
                    check(if (agent == AgentKind.OPENCODE) !hasSavedOpenCodeEntry(def, after) else entryKey !in after) {
                        "Native configuration removal could not be verified"
                    }
                }
                record(false)
            }
        }
    }

    private suspend fun write(def: SharedMcpDefinition, agent: AgentKind, enable: Boolean, name: String, scope: String) {
        when (agent) {
            AgentKind.CODEX -> {
                val backend = checkNotNull(codex)
                if (!enable) backend.removeMcp(name).getOrThrow()
                else if (def.remote) backend.addRemoteMcp(name, def.url, def.headers).getOrThrow()
                else backend.addLocalMcp(name, def.command, def.env).getOrThrow()
            }
            AgentKind.OPENCODE -> {
                val client = checkNotNull(openCode).client
                if (!enable) client.removeMcp(name).getOrThrow()
                else if (def.remote) client.addRemoteMcp(name, def.url, def.headers).getOrThrow()
                else client.addLocalMcp(name, def.command, def.env).getOrThrow()
            }
            AgentKind.CLAUDE -> {
                val manager = checkNotNull(claude)
                if (!enable) manager.removeNativeMcp(name, scope)
                else manager.addNativeMcp(ClaudeMcpAddRequest(name = name,
                    transport = if (def.remote) "http" else "stdio", url = def.url, headers = def.headers,
                    command = def.command.firstOrNull().orEmpty(), args = def.command.drop(1), env = def.env), scope)
            }
            AgentKind.AGY -> {
                val raw = agyConfig()
                val servers = (raw["mcpServers"] as? JsonObject).orEmpty().toMutableMap()
                if (enable) {
                    check(name !in servers) { "Native MCP name conflict" }
                    servers[name] = expected(def, agent)
                } else {
                    val current = servers[name] as? JsonObject
                    check(current != null && matchesMcpConfig(expected(def, agent), current)) { "Native MCP configuration changed" }
                    servers.remove(name)
                }
                val next = JsonObject(raw + ("mcpServers" to JsonObject(servers)))
                check(IdeApiClient.saveMcpConfig(next.toString())) { "AGY MCP configuration write failed" }
                agy.refreshMcpServers()
            }
            AgentKind.DSH -> {
                val backend = checkNotNull(dsh)
                if (enable) backend.upsertMcpServer(name, expected(def, agent)).getOrThrow()
                else backend.removeMcpServer(name).getOrThrow()
            }
        }
    }

    companion object {
        private val mutex = Mutex()

        /** SIWC uses the same catalog, never native Agent projections or a second credentials store. */
        internal suspend fun directCatalog(context: Context): List<SharedMcpDefinition> = withContext(Dispatchers.IO) {
            mutex.withLock { decodeCatalog(SharedMcpCatalogStore.read(context.applicationContext).content) }
        }

        /** Forward shared MCP servers assigned to generic ACP over standard ACP session/new mcpServers. */
        suspend fun loadGenericAcpServers(
            context: Context,
            runtimeId: String,
            supportsHttp: Boolean,
            supportsSse: Boolean = false,
            existingServers: JsonArray
        ): JsonArray = runCatching {
            val defs = directCatalog(context)
            mergeGenericAcpServers(defs, runtimeId, supportsHttp, existingServers, supportsSse)
        }.getOrDefault(existingServers)

        private fun decodeCatalog(content: String): List<SharedMcpDefinition> {
            val json = Json { ignoreUnknownKeys = false; encodeDefaults = true }
            return json.decodeFromString<List<SharedMcpDefinition>>(content).also { list ->
                list.forEach { it.validate() }
                require(list.map { it.id }.distinct().size == list.size)
                require(list.map { it.nativeName }.distinct().size == list.size)
            }
        }

    }
}

/** Produce the native configuration contract without inventing a new MCP transport. */
internal fun nativeMcpConfig(def: SharedMcpDefinition, agent: AgentKind, defaults: Map<String, String> = emptyMap()): JsonObject =
    buildJsonObject {
        fun strings(values: Map<String, String>) = JsonObject(values.mapValues { JsonPrimitive(it.value) })
        if (def.remote) {
            if (agent == AgentKind.OPENCODE) put("type", "remote")
            if (agent == AgentKind.CLAUDE) put("type", "http")
            if (agent == AgentKind.DSH) {
                put("transport", "streamable-http")
                put("enabled", true)
            }
            put(if (agent == AgentKind.AGY) "serverUrl" else "url", def.url)
            put(if (agent == AgentKind.CODEX) "http_headers" else "headers", strings(def.headers))
        } else {
            if (agent == AgentKind.OPENCODE) {
                put("type", "local")
                put("command", JsonArray(def.command.map { JsonPrimitive(it) }))
            } else {
                if (agent == AgentKind.CLAUDE) put("type", "stdio")
                if (agent == AgentKind.DSH) {
                    put("transport", "stdio")
                    put("enabled", true)
                }
                put("command", def.command.first())
                put("args", JsonArray(def.command.drop(1).map { JsonPrimitive(it) }))
            }
            put(if (agent == AgentKind.OPENCODE) "environment" else "env", strings(defaults + def.env))
        }
    }

internal fun matchesMcpConfig(expected: JsonObject, actual: JsonObject): Boolean {
    // Optional empty arrays/maps are commonly omitted by native clients.
    fun empty(value: JsonElement): Boolean = value == JsonObject(emptyMap()) || value == JsonArray(emptyList())
    if (!expected.all { (key, value) ->
        val found = actual[key]
        found == value || ((found == null || found == JsonNull) && empty(value)) ||
            (key == "type" && found == null && value == JsonPrimitive("stdio"))
    }) return false
    val remote = "url" in expected || "serverUrl" in expected
    return if (remote) actual["command"].let { it == null || it == JsonNull }
    else listOf("url", "serverUrl").all { actual[it] == null || actual[it] == JsonNull }
}

/** Separate from the legacy AGY file projection: no Hub or config-file write. */
internal fun agyAcpAssignment(runtimeId: String): String = "$runtimeId|AGY|acp"

internal fun genericAcpAssignment(runtimeId: String): String = "$runtimeId|ACP"

internal fun mergeGenericAcpServers(
    definitions: List<SharedMcpDefinition>,
    runtimeId: String,
    supportsHttp: Boolean,
    existingServers: JsonArray,
    supportsSse: Boolean = false,
): JsonArray {
    val key = genericAcpAssignment(runtimeId)
    val assigned = definitions.filter { key in it.assignments }
    if (assigned.isEmpty()) return existingServers
    val existingNames = existingServers.mapNotNull {
        ((it as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull
    }.toMutableSet()
    val additions = assigned.mapNotNull { def ->
        val remoteType = if (def.remote) {
            // The App phone endpoint accepts Streamable HTTP POST, not legacy SSE GET.
            if (!supportsHttp && AndroidAutomationMcpPreset.isAppPreset(def.url, def.headers)) return@mapNotNull null
            val prefersSse = def.url.substringBefore('?').trimEnd('/').endsWith("/sse", ignoreCase = true)
            when {
                prefersSse && supportsSse -> "sse"
                supportsHttp -> "http"
                supportsSse -> "sse"
                else -> return@mapNotNull null
            }
        } else null
        if (!existingNames.add(def.name)) return@mapNotNull null
        if (def.remote) {
            buildJsonObject {
                put("type", requireNotNull(remoteType))
                put("name", def.name)
                put("url", def.url)
                put("headers", JsonArray(def.headers.toSortedMap().map { (k, v) ->
                    buildJsonObject { put("name", k); put("value", v) }
                }))
            }
        } else {
            buildJsonObject {
                put("name", def.name)
                put("command", def.command.first())
                put("args", JsonArray(def.command.drop(1).map { JsonPrimitive(it) }))
                put("env", JsonArray(def.env.toSortedMap().map { (k, v) ->
                    buildJsonObject { put("name", k); put("value", v) }
                }))
            }
        }
    }
    return if (additions.isEmpty()) existingServers else JsonArray(existingServers + additions)
}
