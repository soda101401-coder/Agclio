package ai.antigem.data.agent.claude

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.data.agent.acp.AcpPreferences
import ai.antigem.data.agent.team.NativeTeamChild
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
internal class ClaudeTeamProvider(private val app: Application) : NativeTeamProvider {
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
        return Child(childId, spawn, binding)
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

        private fun buildClaudeBlocks(text: String, attachments: List<ChatAttachment>): List<ClaudeContentBlock> {
            val blocks = ArrayList<ClaudeContentBlock>(1 + attachments.size)
            attachments.forEach { att ->
                val b64 = att.base64?.takeIf { att.isImage && it.isNotBlank() } ?: return@forEach
                val mime = att.mimeType?.takeIf { it.isNotBlank() } ?: "image/jpeg"
                blocks.add(
                    ClaudeContentBlock(
                        type = "image",
                        source = ClaudeBlockSource(type = "base64", media_type = mime, data = b64),
                    )
                )
            }
            blocks.add(ClaudeContentBlock(type = "text", text = formatTeamPromptWithAttachments(text, attachments)))
            return blocks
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
            val prepared = client.prepareSend(id, spawn, existing = false)
            if (prepared.isFailure) {
                return NativeTeamOutcome(
                    TeamSessionStatus.FAILED,
                    prepared.exceptionOrNull()?.message ?: "Failed to prepare Claude child session.",
                )
            }
            startSocketStream()
            val ws = try {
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
            val frame = ClaudeJson.encodeToString(
                ClaudeUserMessage(
                    uuid = UUID.randomUUID().toString(),
                    message = ClaudeOutgoingMessage(buildClaudeBlocks(prompt, attachments)),
                )
            )
            if (!ws.send(frame)) {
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
                while (!canceled && binding.isLive()) {
                    var terminal = false
                    var terminalError: String? = null
                    client.connect(id, if (lastSeq >= 0) lastSeq + 1 else -1L, spawn).collect { ev ->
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
            val ws = socket?.takeIf { it.isCurrent() } ?: return false
            val frame = ClaudeJson.encodeToString(
                ClaudeUserMessage(
                    uuid = UUID.randomUUID().toString(),
                    message = ClaudeOutgoingMessage(buildClaudeBlocks(text, attachments)),
                )
            )
            val sent = ws.send(frame)
            if (sent && (mode == TeamDeliveryMode.STEER || mode == TeamDeliveryMode.INTERRUPT)) {
                ws.send(
                    ClaudeJson.encodeToString(
                        ClaudeControlRequest(
                            request_id = "app_${UUID.randomUUID()}",
                            request = ClaudeControlRequestBody(subtype = "interrupt"),
                        )
                    )
                )
            }
            return sent
        }

        override suspend fun close() {
            if (!canceled) {
                canceled = true
                runCatching { client.kill(id) }
            }
            cleanup()
        }

        override suspend fun cancel(): Boolean {
            if (canceled) return false
            canceled = true
            socket?.send(
                ClaudeJson.encodeToString(
                    ClaudeControlRequest(
                        request_id = "app_${UUID.randomUUID()}",
                        request = ClaudeControlRequestBody(subtype = "interrupt"),
                    )
                )
            )
            client.kill(id)
            cleanup()
            return true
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
