package ai.antigem.data.agent.codex

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.opencode.a
import ai.antigem.data.agent.opencode.long
import ai.antigem.data.agent.opencode.o
import ai.antigem.data.agent.opencode.obj
import ai.antigem.data.agent.opencode.str
import ai.antigem.data.agent.team.NativeTeamChild
import ai.antigem.data.agent.team.TeamNativeOwner
import ai.antigem.data.agent.team.NativeTeamOutcome
import ai.antigem.data.agent.team.NativeTeamProvider
import ai.antigem.data.agent.team.NativeTeamRuntime
import ai.antigem.data.agent.team.TeamChildSpawnRequest
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamMemberProfile
import ai.antigem.data.agent.team.TeamProviderCapabilities
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.agent.team.resolveValidatedTeamCwd
import ai.antigem.data.local.RustCodexRuntime
import ai.antigem.data.local.RustPublicServices
import ai.antigem.data.local.localTeamHosts
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.TeamDispatchClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import ai.antigem.data.local.RustPermissionManager
import ai.antigem.data.agent.team.formatTeamPromptWithAttachments
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Native Codex team member provider backed directly by CodexBridgeClient + RustCodexRuntime. */
internal class CodexTeamProvider(private val app: Application) : NativeTeamProvider {
    override val kinds: Set<AgentKind> = setOf(AgentKind.CODEX)
    override val capabilities = TeamProviderCapabilities(
        supportsReadOnly = true,
        supportsWorktree = true,
        supportsSteer = false,
        supportsQueue = true,
        supportsInterrupt = true,
        supportsMultiHop = true,
    )
    private val client by lazy { CodexBridgeClient(context = app) }

    override fun supports(profile: TeamMemberProfile): Boolean =
        profile.agentKind == AgentKind.CODEX &&
            profile.acpProviderId == null &&
            AcpPreferences.get(app).selection(AgentKind.CODEX) != "acp"

    private fun enabled(kind: AgentKind): Boolean =
        !AgentPreferences.hasChosenSync(app) || kind in AgentPreferences.enabledSync(app)

    override suspend fun profiles(binding: TeamRuntimeBinding, filter: AgentKind?): List<TeamMemberProfile> {
        if (!binding.isLive() || (filter != null && filter != AgentKind.CODEX)) return emptyList()
        if (!enabled(AgentKind.CODEX) || !RustCodexRuntime.managesLocal(app)) return emptyList()
        if (AcpPreferences.get(app).selection(AgentKind.CODEX) == "acp") return emptyList()

        val existingBinding = RustCodexRuntime.existingBinding(app, binding.runtime.id)
        // Read the same scoped, native control catalog as the chat. A sleeping
        // engine must not be started merely to read the persisted choices.
        val models = readProfiles(binding, existingBinding)
        if (!binding.isLive()) return emptyList()
        if (models.isNotEmpty()) return models

        // A genuinely missing catalog still needs native discovery, using the
        // existing APP-owned binding path (rather than a second model store).
        val activeBinding = existingBinding ?: RustCodexRuntime.bindForRuntime(app, binding.runtime.id)
        if (activeBinding == null || !binding.isLive() ||
            activeBinding.profile != binding.profile || !RustCodexRuntime.isActiveBinding(app, activeBinding))
            return emptyList()
        if (existingBinding == null) {
            val awakened = readProfiles(binding, activeBinding)
            if (!binding.isLive() || !RustCodexRuntime.isActiveBinding(app, activeBinding)) return emptyList()
            if (awakened.isNotEmpty()) return awakened
        }
        return listOf(
            TeamMemberProfile(
                id = "codex",
                displayName = "Codex",
                agentKind = AgentKind.CODEX,
                modelId = "",
                roleDescription = "Use the Codex CLI's native default.",
            ),
        )
    }

    private suspend fun readProfiles(
        binding: TeamRuntimeBinding,
        native: RustCodexRuntime.Binding?,
    ): List<TeamMemberProfile> {
        val host = native?.session ?: RustPublicServices.localTeamHosts.value ?: return emptyList()
        fun current() = binding.isLive() && host.isAlive &&
            RustPublicServices.localTeamHosts.value === host &&
            (native == null || native.profile == binding.profile &&
                native.runtime.id == binding.runtime.id && RustCodexRuntime.isActiveBinding(app, native))
        if (!current()) return emptyList()
        val session = AgclioSessionClient({ host.baseUrl }, { mapOf(host.authHeaderName to "1") })
        val catalog = session.providerControls(
            profile = binding.profile,
            provider = ProviderId.CODEX,
            runtimeId = binding.runtime.id,
            extraHeaders = native?.let { mapOf(AgclioSessionClient.CODEX_GENERATION_HEADER to it.generation.toString()) }.orEmpty(),
            // A pinned generation uses its existing native process; resolving a
            // lost generation fails rather than sending an APP prepare request.
            allowWake = native != null,
            cacheOnly = native == null,
        ).getOrNull() ?: return emptyList()
        if (!current() || !catalog.success) return emptyList()
        return catalog.catalog.nativeExt.obj().a("models").orEmpty().mapNotNull { entry ->
            val obj = entry.obj() ?: return@mapNotNull null
            val modelId = obj.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            TeamMemberProfile(
                id = "codex:$modelId",
                displayName = obj.str("displayName")?.takeIf { it.isNotBlank() }
                    ?: obj.str("name")?.takeIf { it.isNotBlank() } ?: modelId,
                agentKind = AgentKind.CODEX,
                modelId = modelId,
            )
        }.distinctBy { it.modelId }
    }

    override suspend fun prepare(binding: TeamRuntimeBinding, request: TeamChildSpawnRequest): NativeTeamChild =
        prepare(binding, request, team = null)

    internal suspend fun prepareDotRoot(
        binding: TeamRuntimeBinding,
        request: TeamChildSpawnRequest,
        team: NativeTeamRuntime,
        requireEnrollment: Boolean = true,
    ): NativeTeamChild = prepare(binding, request, team, requireEnrollment)

    private suspend fun prepare(
        binding: TeamRuntimeBinding,
        request: TeamChildSpawnRequest,
        team: NativeTeamRuntime?,
        requireEnrollment: Boolean = true,
    ): NativeTeamChild {
        check(binding.isLive() && enabled(AgentKind.CODEX) && RustCodexRuntime.managesLocal(app)) {
            "Codex native provider or runtime is unavailable."
        }
        val codexBinding = RustCodexRuntime.existingBinding(app, binding.runtime.id)
            ?: RustCodexRuntime.bindForRuntime(app, binding.runtime.id)
            ?: error("Codex runtime binding is unavailable.")
        val cwd = resolveValidatedTeamCwd(binding, request.worktreePath)
        val model = request.profile.modelId.takeIf { it.isNotBlank() }
        val normalizedEffort = request.reasoningEffort?.trim()?.takeIf(String::isNotBlank)
        val dotConfig = if (request.dotImMode) client.dotPureChatConfig(codexBinding, cwd).getOrThrow() else null
        val enrollment = if (team != null) {
            team.enroll(codexBinding.session).also {
                if (it == null && requireEnrollment) error("Codex native team is unavailable.")
            }
        } else null
        var attachedId: String? = null
        var registered = false
        try {
            val params = buildJsonObject {
                put("cwd", cwd)
                model?.let { put("model", it) }
                put("serviceName", "Agclio")
                if (request.readOnly) {
                    put("sandbox", "read-only")
                    put("approvalPolicy", "on-request")
                }
                if (dotConfig != null) {
                    put("sandbox", "read-only")
                    put("approvalPolicy", "never")
                    put("config", dotConfig)
                } else {
                    (enrollment?.endpoint ?: request.teamMcpEndpoint)?.let { endpoint ->
                        put("config", buildJsonObject {
                            put("mcp_servers.agclio_team", buildJsonObject {
                                put("url", endpoint.url)
                                put("http_headers", buildJsonObject {
                                    endpoint.headers.forEach { (name, value) -> put(name, value) }
                                })
                            })
                        })
                    }
                }
            }
            check(codexBinding.profile == binding.profile) { "Codex Team profile changed" }
            val session = AgclioSessionClient({ codexBinding.session.baseUrl }, { mapOf(codexBinding.session.authHeaderName to "1") })
            val route = mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to binding.runtime.id, AgclioSessionClient.CODEX_GENERATION_HEADER to codexBinding.generation.toString())
            val actualParams=if(normalizedEffort==null) params else JsonObject(params + ("config" to JsonObject(((params["config"] as? JsonObject).orEmpty()) + ("model_reasoning_effort" to JsonPrimitive(normalizedEffort)))))
            val created = session.createSession(binding.profile, ProviderId.CODEX, actualParams, route).getOrThrow()
            check(created.canonicalMeta.runtimeId == binding.runtime.id && created.key.profile == binding.profile) { "Codex Team owner changed" }
            val threadId = created.key.conversationId
            val response = created.nativeExt.obj().o("nativeStartSettings")
            attachedId = threadId
            if (request.isolatedDotBranch || request.dotImMode) {
                ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(app).register(threadId)
            }
            // An unavailable Team MCP binding must not prevent a group's direct native work.
            val child = Child(
                threadId, codexBinding, cwd, model, normalizedEffort, binding,
                team.takeIf { enrollment != null }, enrollment, request.isolatedDotBranch,
            )
            if (team != null && enrollment != null) {
                client.rpc("thread/queue/list", buildJsonObject { put("threadId", threadId) }, binding = codexBinding).getOrThrow()
                child.recordRootSettings(response, fromSettings = false)
                team.registerRoot(threadId, AgentKind.CODEX, model.orEmpty(), request.title, enrollment, binding,
                    canDispatch = child::canDispatchAsRoot, deliver = child::deliverToRoot,
                    isIdleForRetirement = child::isIdleForRetirement,nativeOwner=child.nativeOwner)
                registered = true
            }
            return child
        } finally {
            if (team != null && enrollment != null && !registered) withContext(NonCancellable) {
                if (attachedId?.let { team.stopRoot(it, enrollment) } != true) team.revoke(enrollment)
            }
        }
    }

    private fun textInput(text: String) = buildJsonObject {
        put("type", "text")
        put("text", text)
        put("text_elements", JsonArray(emptyList()))
    }

    private class TurnCompletedSignal(val outcome: NativeTeamOutcome) : CancellationException()

    private inner class Child(
        override val id: String,
        private val codexBinding: RustCodexRuntime.Binding,
        private val cwd: String,
        private val model: String?,
        private val reasoningEffort: String?,
        private val binding: TeamRuntimeBinding,
        private val rootTeam: NativeTeamRuntime?,
        private val rootEnrollment: NativeTeamRuntime.Enrollment?,
        private val isolatedDotBranch: Boolean,
    ) : NativeTeamChild {
        private val key = SessionKey(binding.profile, ProviderId.CODEX, id)
        override val nativeOwner:TeamNativeOwner? get() = if(binding.isLive() && RustCodexRuntime.isActiveBinding(app,codexBinding)) TeamNativeOwner(key.profile,key.provider.wire,key.conversationId,binding.runtime.id,codexBinding.generation.toString()) else null
        private val dispatch = TeamDispatchClient({ codexBinding.session.baseUrl }, { mapOf(codexBinding.session.authHeaderName to "1") }, readTimeoutSeconds = 150)
        private val route = mapOf(AgclioSessionClient.CODEX_GENERATION_HEADER to codexBinding.generation.toString())
        @Volatile private var activeTurnId: String? = null
        @Volatile private var running = false
        @Volatile private var canceled = false
        @Volatile private var lastEventSeq = -1L
        private val sendMutex = Mutex()
        @Volatile private var rootCanDispatch = false
        private var rootPlan: Boolean? = null
        private var rootSandbox: String? = null

        suspend fun recordRootSettings(raw: JsonObject?, fromSettings: Boolean) {
            if (rootTeam == null || raw == null) return
            rootPlan = raw.codexNativePlan() ?: rootPlan
            val sandboxKey = if (fromSettings) "sandboxPolicy" else "sandbox"
            if (raw.containsKey("activePermissionProfile") || raw.containsKey("approvalPolicy") || raw.containsKey(sandboxKey)) {
                rootCanDispatch = false
                rootSandbox = RustPermissionManager.codexEffectivePermission(app, id, raw.toString(), fromSettings)
                    ?.takeIf { it.threadId == id }?.sandboxType
            }
            rootCanDispatch = rootPlan != true && codexTeamHasWriteScope(rootSandbox)
        }

        fun canDispatchAsRoot(): Boolean =
            rootCanDispatch && !canceled && binding.isLive() && RustCodexRuntime.isActiveBinding(app, codexBinding)

        suspend fun deliverToRoot(text: String, mode: TeamDeliveryMode): Boolean = sendMutex.withLock {
            val team = rootTeam ?: return@withLock false
            if (canceled || !binding.isLive()) return@withLock false
            if (mode != TeamDeliveryMode.QUEUE || !RustCodexRuntime.isActiveBinding(app,codexBinding)) return@withLock false
            val receiptId="agclio-team-${UUID.nameUUIDFromBytes(("$id:$text").toByteArray())}"
            val reply=dispatch.dispatchSend(key,binding.runtime.id,JsonArray(listOf(textInput(text))),params=buildJsonObject {
                put("teamDeliveryMode","queue");put("receiptId",receiptId)
            },extraHeaders=route)
            reply.exceptionOrNull()?.let { if(it is CancellationException) throw it }
            val result=reply.getOrNull()?.obj()
            (result?.get("wakeConfirmed") as? JsonPrimitive)?.let { if(it == JsonPrimitive(true)||it==JsonPrimitive(false)) team.setWakeUnconfirmed(id,it!=JsonPrimitive(true),"codex") }
            result?.get("accepted")==JsonPrimitive(true)
        }

        suspend fun isIdleForRetirement(): Boolean = sendMutex.withLock {
            if (running || canceled || !binding.isLive() || !RustCodexRuntime.isActiveBinding(app, codexBinding)) {
                return@withLock false
            }
            suspend fun read(method: String) = client.rpcEnvelope(
                method, buildJsonObject { put("threadId", id) }, timeoutMs = 2_000L,
                binding = codexBinding, allowLocalStart = false,
            ).getOrThrow().result.obj()
            try {
                val queue = read("thread/queue/list") ?: return@withLock false
                val thread = read("thread/read").o("thread")
                queue.a("data")?.isEmpty() == true && queue.str("nextCursor").isNullOrBlank() &&
                    thread.str("id") == id && thread.o("status").str("type") == "idle" &&
                    !running && binding.isLive() && RustCodexRuntime.isActiveBinding(app, codexBinding)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }

        override suspend fun close() {
            val team = rootTeam ?: return
            val enrollment = rootEnrollment ?: return
            team.stopRoot(id, enrollment)
        }

        private fun buildCodexInput(text: String, attachments: List<ChatAttachment>): JsonArray {
            val formatted = formatTeamPromptWithAttachments(text, attachments)
            val items = ArrayList<kotlinx.serialization.json.JsonElement>(1 + attachments.size)
            var base64Budget = 4 * 1024 * 1024
            attachments.forEach { att ->
                if (!att.isImage) return@forEach
                val b64 = att.base64?.takeIf { it.isNotBlank() }
                if (b64 != null && b64.length <= base64Budget) {
                    base64Budget -= b64.length
                    val mime = att.mimeType?.takeIf { it.isNotBlank() } ?: "image/jpeg"
                    items.add(buildJsonObject {
                        put("type", "image")
                        put("url", "data:$mime;base64,$b64")
                    })
                } else if (att.path.startsWith("/")) {
                    items.add(buildJsonObject {
                        put("type", "localImage")
                        put("path", att.path)
                    })
                }
            }
            items.add(textInput(formatted))
            return JsonArray(items)
        }

        override suspend fun run(
            prompt: String,
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome = runWithAttachments(prompt, emptyList(), update, onText)

        override suspend fun runWithAttachments(
            prompt: String,
            attachments: List<ChatAttachment>,
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome {
            if (canceled) return NativeTeamOutcome(TeamSessionStatus.CANCELLED)
            if (!binding.isLive() || !RustCodexRuntime.isActiveBinding(app, codexBinding)) {
                return NativeTeamOutcome(TeamSessionStatus.FAILED, "Codex runtime binding is unavailable.")
            }
            return observeTurn(update, onText) {
                val startResult = dispatch.dispatchSend(key, binding.runtime.id, buildCodexInput(prompt, attachments),
                    params = buildJsonObject {
                        put("cwd", cwd)
                        model?.let { put("model", it) }
                        reasoningEffort?.let { put("effort", it) }
                        put("summary", "detailed")
                    }, extraHeaders = route)
                startResult.onFailure { err ->
                    if (err is CancellationException) throw err
                    throw TurnCompletedSignal(
                        NativeTeamOutcome(
                            TeamSessionStatus.FAILED,
                            err.message ?: "Codex turn/start failed.",
                        )
                    )
                }
                startResult.getOrNull()?.obj()?.o("result").o("turn").str("id")?.let { activeTurnId = it }
                running = true
                update(TeamSessionStatus.RUNNING)
            }
        }

        override suspend fun awaitNextTurn(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? {
            if (canceled || !binding.isLive() || !RustCodexRuntime.isActiveBinding(app, codexBinding)) {
                return null
            }
            return observeTurn(update, onText, onOpened = null)
        }

        private suspend fun observeTurn(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
            onOpened: (suspend () -> Unit)?,
        ): NativeTeamOutcome {
            var lastSummary = ""
            val streamBuf = StringBuilder()
            var dotAnswer = ""
            var hasExplicitFinal = false

            fun recordDotAnswer(item: JsonObject?) {
                if (item.str("type") != "agentMessage") return
                val text = item.str("text")?.takeIf { it.isNotBlank() } ?: return
                when (item.str("phase")) {
                    "commentary" -> return
                    "final_answer" -> hasExplicitFinal = true
                    else -> if (hasExplicitFinal) return
                }
                dotAnswer = text
            }
            var triggered = onOpened == null
            var backoffMs = 1_000L
            var consecutiveCloseFailures = 0

            while (!canceled && binding.isLive() && RustCodexRuntime.isActiveBinding(app, codexBinding)) {
                val since = if (lastEventSeq >= 0) lastEventSeq + 1 else -1L
                var fatalError: String? = null
                try {
                    client.eventsOnBinding(since = since, binding = codexBinding).collect { event ->
                        when (event) {
                            is CodexSocketEvent.Opened -> {
                                backoffMs = 1_000L
                                consecutiveCloseFailures = 0
                                if (!triggered) {
                                    triggered = true
                                    onOpened?.invoke()
                                }
                            }
                            is CodexSocketEvent.Frame -> {
                                consecutiveCloseFailures = 0
                                val frame = event.frame
                                frame.long("seq")?.let { seq ->
                                    if (seq > lastEventSeq) lastEventSeq = seq
                                }
                                if (frame.str("type") != "bridge_line") return@collect
                                val data = frame.o("data") ?: return@collect
                                val method = data.str("method") ?: return@collect
                                val p = data.o("params") ?: JsonObject(emptyMap())
                                val tid = p.str("threadId") ?: p.o("thread").str("id")
                                if (tid != id) return@collect

                                val eventTurnId = p.str("turnId") ?: p.o("turn").str("id")
                                if (isolatedDotBranch && eventTurnId != null && activeTurnId != null &&
                                    activeTurnId != eventTurnId
                                ) return@collect

                                when (method) {
                                    "thread/settings/updated" -> recordRootSettings(p.o("threadSettings"), fromSettings = true)
                                    "turn/started" -> {
                                        p.o("turn").str("id")?.let { activeTurnId = it }
                                        running = true
                                        update(TeamSessionStatus.RUNNING)
                                    }
                                    "item/agentMessage/delta" -> {
                                        if (isolatedDotBranch) return@collect
                                        val delta = p.str("delta").orEmpty()
                                        if (delta.isNotEmpty()) {
                                            streamBuf.append(delta)
                                            val partial = streamBuf.toString()
                                            if (partial.isNotBlank()) {
                                                lastSummary = partial
                                                onText(partial)
                                            }
                                        }
                                    }
                                    "item/completed" -> {
                                        val item = p.o("item")
                                        if (isolatedDotBranch) {
                                            recordDotAnswer(item)
                                        } else if (item.str("type") == "agentMessage") {
                                            item.str("text")?.takeIf { it.isNotBlank() }?.let {
                                                lastSummary = it
                                                onText(it)
                                            }
                                        }
                                    }
                                    "thread/status/changed" -> {
                                        val statusObj = p.o("status")
                                        val flags = statusObj.a("activeFlags").orEmpty()
                                            .mapNotNull { (it as? JsonPrimitive)?.content }
                                        when {
                                            "waitingOnApproval" in flags -> update(TeamSessionStatus.WAITING_APPROVAL)
                                            "waitingOnUserInput" in flags -> update(TeamSessionStatus.WAITING_INPUT)
                                            statusObj.str("type") == "active" -> {
                                                running = true
                                                update(TeamSessionStatus.RUNNING)
                                            }
                                        }
                                    }
                                    "turn/completed" -> {
                                        val turn = p.o("turn")
                                        if (isolatedDotBranch) {
                                            turn.a("items").orEmpty().forEach { recordDotAnswer(it as? JsonObject) }
                                        }
                                        val turnStatus = turn.str("status") ?: if (isolatedDotBranch) "" else "completed"
                                        activeTurnId = null
                                        running = false
                                        val outcome = when (turnStatus) {
                                            "interrupted", "cancelled" -> NativeTeamOutcome(TeamSessionStatus.CANCELLED, lastSummary)
                                            "failed" -> NativeTeamOutcome(
                                                TeamSessionStatus.FAILED,
                                                turn.o("error").str("message")?.takeIf { it.isNotBlank() } ?: lastSummary,
                                            )
                                            else -> NativeTeamOutcome(
                                                when {
                                                    canceled -> TeamSessionStatus.CANCELLED
                                                    isolatedDotBranch && turnStatus != "completed" -> TeamSessionStatus.UNCONFIRMED
                                                    else -> TeamSessionStatus.COMPLETED
                                                },
                                                when {
                                                    !isolatedDotBranch -> lastSummary
                                                    turnStatus == "completed" -> dotAnswer
                                                    else -> ""
                                                },
                                            )
                                        }
                                        throw TurnCompletedSignal(outcome)
                                    }
                                }
                            }
                            is CodexSocketEvent.Closed -> {
                                consecutiveCloseFailures += 1
                                if (event.disabled || event.outdated) {
                                    fatalError = event.error ?: "Codex event stream unavailable."
                                } else if (consecutiveCloseFailures >= 5) {
                                    fatalError = event.error ?: "Codex event stream closed repeatedly."
                                }
                            }
                        }
                    }
                } catch (done: TurnCompletedSignal) {
                    return done.outcome
                }

                if (fatalError != null) {
                    return NativeTeamOutcome(TeamSessionStatus.FAILED, fatalError)
                }
                if (canceled) return NativeTeamOutcome(TeamSessionStatus.CANCELLED, lastSummary)
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(8_000L)
            }
            return if (canceled) {
                NativeTeamOutcome(TeamSessionStatus.CANCELLED, lastSummary)
            } else {
                NativeTeamOutcome(TeamSessionStatus.FAILED, lastSummary)
            }
        }

        override suspend fun message(text: String, mode: TeamDeliveryMode): Boolean =
            messageWithAttachments(text, emptyList(), mode)

        override suspend fun messageWithAttachments(
            text: String,
            attachments: List<ChatAttachment>,
            mode: TeamDeliveryMode,
        ): Boolean = sendMutex.withLock {
            if (canceled || !binding.isLive() || !RustCodexRuntime.isActiveBinding(app, codexBinding)) {
                return@withLock false
            }
            val receiptId = "agclio-team-${UUID.randomUUID()}"
            val accepted = dispatch.dispatchSend(key, binding.runtime.id, buildCodexInput(text, attachments), params = buildJsonObject {
                put("teamDeliveryMode", if (mode == TeamDeliveryMode.INTERRUPT) "interrupt" else "queue")
                put("receiptId", receiptId)
            }, extraHeaders = route)
            accepted.getOrNull()?.obj()?.get("accepted") == JsonPrimitive(true)
        }

        override suspend fun cancel(): Boolean {
            if (canceled) return false
            canceled = true
            if (!RustCodexRuntime.isActiveBinding(app, codexBinding)) return false
            return dispatch.dispatchCancel(key, binding.runtime.id, route).isSuccess
        }
    }
}
