package ai.antigem.data.agent.claude

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.team.NativeTeamChild
import ai.antigem.data.agent.team.TeamNativeOwner
import ai.antigem.data.agent.team.NativeTeamOutcome
import ai.antigem.data.agent.team.NativeTeamProvider
import ai.antigem.data.agent.team.TeamChildSpawnRequest
import ai.antigem.data.agent.team.TeamDeliveryMode
import ai.antigem.data.agent.team.TeamMemberProfile
import ai.antigem.data.agent.team.TeamProviderCapabilities
import ai.antigem.data.agent.team.TeamRuntimeBinding
import ai.antigem.data.agent.team.TeamSessionStatus
import ai.antigem.data.agent.team.resolveValidatedTeamCwd
import ai.antigem.data.local.RustClaudeRuntime
import ai.antigem.data.local.RustLocalBridge
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.session.AgclioSessionClient
import ai.antigem.data.session.TeamControlClient
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.SessionKey
import ai.antigem.data.session.toSessionAttachment
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject
import ai.antigem.data.agent.team.formatTeamPromptWithAttachments
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import android.app.Application
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Native Claude Code team member provider backed by ClaudeBridgeClient + RustClaudeRuntime. */
internal class ClaudeTeamProvider(private val app: Application, private val currentHost: () -> RustLocalBridge.Session?) : NativeTeamProvider {
    override val kinds: Set<AgentKind> = setOf(AgentKind.CLAUDE)
    override val capabilities = TeamProviderCapabilities(
        supportsReadOnly = true,
        supportsWorktree = true,
        supportsSteer = true,
        supportsQueue = true,
        supportsInterrupt = true,
        supportsMultiHop = true,
    )
    private val client by lazy { ClaudeBridgeClient(context = app) }

    override fun supports(profile: TeamMemberProfile): Boolean =
        profile.agentKind == AgentKind.CLAUDE &&
            profile.acpProviderId == null &&
            AcpPreferences.get(app).selection(AgentKind.CLAUDE) != "acp"

    private fun enabled(kind: AgentKind): Boolean =
        !AgentPreferences.hasChosenSync(app) || kind in AgentPreferences.enabledSync(app)

    override suspend fun profiles(binding: TeamRuntimeBinding, filter: AgentKind?): List<TeamMemberProfile> {
        if (!binding.isLive() || (filter != null && filter != AgentKind.CLAUDE)) return emptyList()
        if (!enabled(AgentKind.CLAUDE) || !RustClaudeRuntime.managesLocal()) return emptyList()
        if (AcpPreferences.get(app).selection(AgentKind.CLAUDE) == "acp") return emptyList()

        val models = runCatching {
            client.info(cwd = binding.cwd, targetRuntimeId = binding.runtime.id)
                .getOrNull()?.info?.models.orEmpty()
                .filter { !it.disabled && it.value.isNotBlank() }
                .distinctBy { it.value }
                .map { info ->
                    TeamMemberProfile(
                        id = "claude:${info.value}",
                        displayName = info.presentationName(),
                        agentKind = AgentKind.CLAUDE,
                        modelId = info.value,
                    )
                }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            emptyList()
        }

        val customModels = runCatching {
            client.providers()
                .getOrNull()
                ?.takeIf { it.success }
                ?.providers.orEmpty()
                .flatMap { provider ->
                    val providerLabel = provider.name.ifBlank { provider.id }
                    provider.models
                        .filter { it.id.isNotBlank() }
                        .map { model ->
                            val ref = "@${provider.id}/${model.id}"
                            val modelName = model.name?.takeIf { it.isNotBlank() } ?: model.id
                            TeamMemberProfile(
                                id = "claude:$ref",
                                displayName = "$modelName · $providerLabel",
                                agentKind = AgentKind.CLAUDE,
                                modelId = ref,
                                roleDescription = "Custom Anthropic-compatible provider ($providerLabel).",
                            )
                        }
                }
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            emptyList()
        }

        val combined = (models + customModels).distinctBy { it.modelId }
        if (combined.isNotEmpty()) return combined
        return if (binding.isLive() && RustClaudeRuntime.managesLocal()) {
            listOf(
                TeamMemberProfile(
                    id = "claude",
                    displayName = "Claude Code",
                    agentKind = AgentKind.CLAUDE,
                    modelId = "",
                    roleDescription = "Use the Claude Code CLI's native default.",
                )
            )
        } else {
            emptyList()
        }
    }

    override suspend fun prepare(binding: TeamRuntimeBinding, request: TeamChildSpawnRequest): NativeTeamChild {
        check(binding.isLive() && enabled(AgentKind.CLAUDE) && RustClaudeRuntime.managesLocal()) {
            "Claude native provider or runtime is unavailable."
        }
        val cwd = resolveValidatedTeamCwd(binding, request.worktreePath)
        val childId = UUID.randomUUID().toString()
        if (request.isolatedDotBranch || request.dotImMode) {
            ai.antigem.data.agent.team.DotIsolatedSessionRegistry.get(app).register(childId)
        }
        val spawn = BridgeConfigFrame(
            cwd = cwd,
            model = request.profile.modelId.ifBlank { "default" },
            permission_mode = if (request.readOnly) "plan" else "acceptEdits",
            effort = request.reasoningEffort?.lowercase()?.takeIf { it in setOf("low", "medium", "high") } ?: "default",
            thinking = "on",
            mcp_config = if (request.dotImMode) null else request.teamMcpEndpoint?.let { buildTeamMcpConfig(it) },
            disallowed_tools = if (request.dotImMode) listOf("*") else null,
            disable_slash_commands = if (request.dotImMode) true else null,
            setting_sources = if (request.dotImMode) "user" else null,
        )
        val child=Child(childId,spawn,binding)
        child.prepareNative()
        return child
    }

    private sealed interface StreamEvent {
        data class Frame(val frame: BridgeFrame) : StreamEvent
        data class Terminal(val error: String?) : StreamEvent
    }

    private inner class Child(
        override val id: String,
        private val spawn: BridgeConfigFrame,
        private val binding: TeamRuntimeBinding,
    ) : NativeTeamChild {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val events = Channel<StreamEvent>(Channel.UNLIMITED)
        private val opened = CompletableDeferred<ClaudeSocket>()
        @Volatile private var socket: ClaudeSocket? = null
        @Volatile private var socketJob: Job? = null
        @Volatile private var canceled = false
        private val cleanedUp = AtomicBoolean(false)
        private val key=SessionKey(binding.profile,ProviderId.CLAUDE,id)
        private var owner: ai.antigem.data.local.RustClaudeSessionBinding? = null
        override val nativeOwner:TeamNativeOwner? get()=owner?.takeIf{it.isCurrent() && binding.isLive()}?.let{TeamNativeOwner(key.profile,key.provider.wire,key.conversationId,binding.runtime.id,it.generation.toString())}
        private var dispatch: TeamControlClient?=null
        private fun route():Map<String,String> = mapOf("x-agclio-team-generation" to checkNotNull(owner).generation.toString())
        private fun liveOwner() = owner?.isCurrent()==true && binding.isLive()
        private suspend fun sendNative(text:String, attachments:List<ChatAttachment>, mode:TeamDeliveryMode?=null):Result<kotlinx.serialization.json.JsonElement> {
            if (!liveOwner()) return Result.failure(IllegalStateException("Claude Team owner changed"))
            val imageItems=attachments.filter { it.isImage && !it.base64.isNullOrBlank() }.map { it.toSessionAttachment().copy(path="",url=null,reference=false) }
            return checkNotNull(dispatch).dispatchSend(key,binding.runtime.id,JsonPrimitive(formatTeamPromptWithAttachments(text,attachments)),imageItems,
                params=buildJsonObject { mode?.let { put("teamDeliveryMode",it.name.lowercase()) } },extraHeaders=route())
        }

        suspend fun prepareNative() {
            try {
                RustClaudeRuntime.prepareSend(id,JSONObject(ClaudeJson.encodeToString(spawn)),existing=false,expectedProfile=binding.profile,expectedRuntimeId=binding.runtime.id, trustedTeamMcpConfig=spawn.mcp_config?.let { JSONObject(it.toString()) })
                val exact=checkNotNull(RustClaudeRuntime.chatBinding(id)) { "Claude host did not establish a live owner" }
                val host=checkNotNull(currentHost()) { "Team host unavailable" }
                check(exact.isCurrent() && host.isAlive && LocalServerManager.rustHostConnection().generation==host.generation)
                owner=exact
                val session=AgclioSessionClient({host.baseUrl},{mapOf(host.authHeaderName to "1")})
                val opened=session.resumeSession(key,extraHeaders=mapOf(AgclioSessionClient.INSTANCE_ID_HEADER to binding.runtime.id)).getOrThrow()
                check(opened.key==key && opened.canonicalMeta.runtimeId==binding.runtime.id && exact.isCurrent()) { "Claude Team owner changed" }
                dispatch=TeamControlClient({host.baseUrl},{mapOf(host.authHeaderName to "1")},readTimeoutSeconds=150)
                if(spawn.mcp_config!=null){
                    val observed=session.nativeAction(key,"mcp_status",buildJsonObject{put("live",true)},runtimeId=binding.runtime.id).getOrThrow() as? JsonObject
                    val payload=(observed?.get("response") as? JsonObject)
                    val native=(observed?.get("subtype") as? JsonPrimitive)?.contentOrNull=="success" && (payload?.get("mcpServers") as? kotlinx.serialization.json.JsonArray)?.any { row ->
                        val item=row as? JsonObject
                        (item?.get("name") as? JsonPrimitive)?.contentOrNull=="agclio_team" && (item?.get("status") as? JsonPrimitive)?.contentOrNull=="connected"
                    }==true
                    check(native && exact.isCurrent()){ "Claude native Team MCP is not connected" }
                }
            } catch (failure:Throwable) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { runCatching { owner?.takeIf{it.isCurrent()}?.control("stop") } }
                cleanup()
                throw failure
            }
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
            if (!binding.isLive() || !RustClaudeRuntime.managesLocal()) {
                return NativeTeamOutcome(TeamSessionStatus.FAILED, "Claude runtime is unavailable.")
            }
            if(!liveOwner()) return NativeTeamOutcome(TeamSessionStatus.FAILED,"Claude Team owner changed")
            startSocketStream()
            try {
                opened.await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                cleanup()
                return NativeTeamOutcome(
                    if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED,
                    e.message ?: "Claude child socket failed to open.",
                )
            }
            if (canceled) {
                cleanup()
                return NativeTeamOutcome(TeamSessionStatus.CANCELLED)
            }
            val receipt=sendNative(prompt,attachments)
            receipt.exceptionOrNull()?.let { if(it is CancellationException) throw it }
            if ((receipt.getOrNull() as? JsonObject)?.get("written") != JsonPrimitive(true)) {
                cleanup()
                return NativeTeamOutcome(TeamSessionStatus.FAILED, "Failed to send prompt to Claude child.")
            }
            update(TeamSessionStatus.RUNNING)
            val outcome = awaitTurnOutcome(update, onText)
            if (outcome.status != TeamSessionStatus.COMPLETED || canceled) {
                cleanup()
            }
            return outcome
        }

        override suspend fun awaitNextTurn(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome? {
            if (canceled || !binding.isLive() || socketJob?.isActive != true) {
                cleanup()
                return null
            }
            val outcome = awaitTurnOutcome(update, onText)
            if (outcome.status != TeamSessionStatus.COMPLETED || canceled) {
                cleanup()
            }
            return outcome
        }

        private fun startSocketStream() {
            socketJob = scope.launch {
                var lastSeq = -1L
                var backoffMs = 1_000L
                while (!canceled && liveOwner()) {
                    var terminal = false
                    var terminalError: String? = null
                    client.connect(id, if (lastSeq >= 0) lastSeq + 1 else -1L, spawn).collect { ev ->
                        if (!liveOwner()) return@collect
                        when (ev) {
                            is ClaudeSocketEvent.Opened -> {
                                backoffMs = 1_000L
                                socket = ev.socket
                                if (!opened.isCompleted) opened.complete(ev.socket)
                            }
                            is ClaudeSocketEvent.Frame -> {
                                ev.frame.seq?.let { seq -> if (seq > lastSeq) lastSeq = seq }
                                events.trySend(StreamEvent.Frame(ev.frame))
                            }
                            is ClaudeSocketEvent.Closed -> {
                                socket = null
                                terminal = ev.terminal
                                terminalError = ev.error
                                if (terminal && !opened.isCompleted) {
                                    opened.completeExceptionally(
                                        IllegalStateException(ev.error ?: "Claude child socket closed.")
                                    )
                                }
                            }
                        }
                    }
                    socket = null
                    if (terminal || canceled || !binding.isLive()) {
                        events.trySend(StreamEvent.Terminal(terminalError))
                        events.close()
                        break
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(8_000L)
                }
            }
        }

        private suspend fun awaitTurnOutcome(
            update: suspend (TeamSessionStatus) -> Unit,
            onText: suspend (String) -> Unit,
        ): NativeTeamOutcome {
            var lastAssistantText = ""
            val streamBuf = StringBuilder()
            while (true) {
                val next = events.receiveCatching().getOrNull()
                    ?: return NativeTeamOutcome(
                        if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED,
                        lastAssistantText,
                    )
                when (next) {
                    is StreamEvent.Terminal -> {
                        return NativeTeamOutcome(
                            if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED,
                            next.error?.takeIf { it.isNotBlank() } ?: lastAssistantText,
                        )
                    }
                    is StreamEvent.Frame -> {
                        val frame = next.frame
                        when (frame.type) {
                            "bridge_line" -> {
                                val data = frame.data ?: continue
                                when (data["type"]?.jsonPrimitive?.contentOrNull) {
                                    "stream_event" -> {
                                        val ev = data["event"] as? kotlinx.serialization.json.JsonObject
                                        if (ev?.get("type")?.jsonPrimitive?.contentOrNull == "content_block_delta") {
                                            val delta = ev["delta"] as? kotlinx.serialization.json.JsonObject
                                            if (delta?.get("type")?.jsonPrimitive?.contentOrNull == "text_delta") {
                                                val piece = delta["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                                if (piece.isNotEmpty()) {
                                                    streamBuf.append(piece)
                                                    val partial = streamBuf.toString()
                                                    if (partial.isNotBlank()) {
                                                        lastAssistantText = partial
                                                        onText(partial)
                                                    }
                                                }
                                            }
                                        }
                                        update(TeamSessionStatus.RUNNING)
                                    }
                                    "assistant" -> {
                                        val decoded = runCatching {
                                            ClaudeJson.decodeFromJsonElement<ClaudeAssistantEvent>(data)
                                        }.getOrNull()
                                        val text = decoded?.message?.content.orEmpty()
                                            .filter { it.type == "text" }
                                            .mapNotNull { it.text }
                                            .joinToString("")
                                            .trim()
                                        if (text.isNotBlank()) {
                                            lastAssistantText = text
                                            onText(text)
                                        }
                                        update(TeamSessionStatus.RUNNING)
                                    }
                                    "control_request" -> {
                                        val decoded = runCatching {
                                            ClaudeJson.decodeFromJsonElement<ClaudeControlRequestEvent>(data)
                                        }.getOrNull()
                                        if (decoded?.request?.subtype == "can_use_tool") {
                                            val status = if (decoded.request.tool_name == "AskUserQuestion") {
                                                TeamSessionStatus.WAITING_INPUT
                                            } else {
                                                TeamSessionStatus.WAITING_APPROVAL
                                            }
                                            update(status)
                                        }
                                    }
                                    "result" -> {
                                        val decoded = runCatching {
                                            ClaudeJson.decodeFromJsonElement<ClaudeResultEvent>(data)
                                        }.getOrNull()
                                        val isError = decoded?.is_error == true ||
                                            decoded?.subtype == "error_during_execution"
                                        val summary = decoded?.result?.takeIf { it.isNotBlank() }
                                            ?: lastAssistantText.ifBlank {
                                                decoded?.errors?.joinToString("; ").orEmpty()
                                            }
                                        val status = when {
                                            canceled -> TeamSessionStatus.CANCELLED
                                            isError -> TeamSessionStatus.FAILED
                                            else -> TeamSessionStatus.COMPLETED
                                        }
                                        return NativeTeamOutcome(status, summary)
                                    }
                                }
                            }
                            "bridge_state" -> {
                                if (frame.event == "exited") {
                                    return NativeTeamOutcome(
                                        if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED,
                                        frame.error?.takeIf { it.isNotBlank() } ?: lastAssistantText,
                                    )
                                }
                            }
                            "bridge_error" -> {
                                return NativeTeamOutcome(
                                    if (canceled) TeamSessionStatus.CANCELLED else TeamSessionStatus.FAILED,
                                    frame.error?.takeIf { it.isNotBlank() } ?: lastAssistantText,
                                )
                            }
                        }
                    }
                }
            }
        }

        private fun cleanup() {
            if (!cleanedUp.compareAndSet(false, true)) return
            socket?.close()
            socket = null
            socketJob?.cancel()
            socketJob = null
            events.close()
            scope.cancel()
        }

        override suspend fun message(text: String, mode: TeamDeliveryMode): Boolean =
            messageWithAttachments(text, emptyList(), mode)

        override suspend fun messageWithAttachments(
            text: String,
            attachments: List<ChatAttachment>,
            mode: TeamDeliveryMode,
        ): Boolean {
            if (canceled || !binding.isLive()) return false
            val receipt=sendNative(text,attachments,mode)
            receipt.exceptionOrNull()?.let { if(it is CancellationException) throw it }
            return (receipt.getOrNull() as? JsonObject)?.get("written")==JsonPrimitive(true)
        }

        override suspend fun close() {
            if (!canceled) {
                canceled = true
                runCatching { owner?.takeIf{it.isCurrent()}?.control("stop") }
            }
            cleanup()
        }

        override suspend fun cancel(): Boolean {
            if (canceled) return false
            canceled = true
            val cancelled=if(liveOwner()) dispatch?.dispatchCancel(key,binding.runtime.id,route()) else null
            val stopped=runCatching { owner?.takeIf{it.isCurrent()}?.control("stop")?.let { JSONObject(it).optBoolean("success") }==true }
            cleanup()
            return cancelled?.isSuccess==true || stopped.getOrDefault(false)
        }
    }
}

private fun buildTeamMcpConfig(endpoint: ai.antigem.data.local.RustPublicServices.TeamMcpEndpoint): JsonObject = buildJsonObject {
    put("mcpServers", buildJsonObject {
        put("agclio_team", buildJsonObject {
            put("type", "http")
            put("url", endpoint.url)
            put("headers", buildJsonObject {
                endpoint.headers.forEach { (name, value) -> put(name, value) }
            })
        })
    })
}
