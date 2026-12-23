package ai.antigem.data.agent.codex

import android.content.Context
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ExecutionState
import ai.antigem.domain.model.FileDiffEntry
import ai.antigem.domain.model.MessageRole
import ai.antigem.domain.model.StructuredBlock
import ai.antigem.domain.model.ToolCall
import ai.antigem.domain.model.ToolType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Saved Codex Cloud environment entry (`codex exec --cloud --env <id>`). */
data class CodexCloudEnv(
    val id: String,
    val label: String,
)

/**
 * Pure-Kotlin Codex Cloud runner backed directly by the locally installed `codex` CLI
 * (`codex exec --cloud [--env <id>] --json` and `codex exec resume <thread_id> --cloud --json`).
 */
object CodexCloudWorkspace {
    private const val PREFS_NAME = "codex_cloud_workspace"
    private const val KEY_ENVS = "saved_envs_json"
    const val DEFAULT_ENV_ID = ""

    private val _savedEnvs = MutableStateFlow<List<CodexCloudEnv>>(emptyList())
    val savedEnvs: StateFlow<List<CodexCloudEnv>> = _savedEnvs.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val remoteThreadIds = ConcurrentHashMap<String, String>()
    private val cloudMessages = ConcurrentHashMap<String, List<ChatMessage>>()
    private val json = Json { ignoreUnknownKeys = true }
    private val syncScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )
    private val v2Client by lazy { ai.antigem.data.session.AgclioV2ServicesClient.forSharedBridge() }

    private fun canSyncWithRust(): Boolean =
        ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() ||
            ai.antigem.data.local.LocalServerManager.rustHostStatus.value is ai.antigem.data.local.LocalServerStatus.Running

    /** Syncs saved Codex Cloud workspaces with Rust `/api/v2/codex/cloud/workspaces`. */
    suspend fun syncFromRust(context: Context) {
        if (!canSyncWithRust()) return
        val remote = v2Client.codexCloudWorkspaces().getOrNull() ?: return
        if (remote.isNotEmpty()) {
            val mapped = remote.map { CodexCloudEnv(id = it.id, label = it.label.ifBlank { it.id }) }
            persist(context, mapped)
        } else {
            val local = _savedEnvs.value.ifEmpty { load(context) }
            if (local.isNotEmpty()) {
                v2Client.mutateCodexCloudWorkspaces(
                    ai.antigem.data.session.CodexCloudWorkspaceMutationV2Request(
                        action = "replace",
                        workspaces = local.map { ai.antigem.data.session.CodexCloudWorkspaceV2(id = it.id, label = it.label) },
                    )
                )
            }
        }
    }

    fun load(context: Context): List<CodexCloudEnv> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ENVS, null)
            .orEmpty()
        val parsed = runCatching {
            if (raw.isBlank()) emptyList() else {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.optString("id").trim()
                    if (id.isBlank()) return@mapNotNull null
                    val label = o.optString("label").trim().ifBlank { id }
                    CodexCloudEnv(id, label)
                }
            }
        }.getOrDefault(emptyList())
        _savedEnvs.value = parsed
        return parsed
    }

    fun addEnv(context: Context, id: String, label: String): Boolean {
        val cleanId = id.trim()
        if (cleanId.isBlank() || cleanId.startsWith("-") || cleanId.any { it.isWhitespace() }) return false
        val cleanLabel = label.trim().ifBlank { cleanId }
        val current = load(context).filterNot { it.id == cleanId } + CodexCloudEnv(cleanId, cleanLabel)
        persist(context, current)
        if (canSyncWithRust()) {
            syncScope.launch {
                v2Client.mutateCodexCloudWorkspaces(
                    ai.antigem.data.session.CodexCloudWorkspaceMutationV2Request(
                        action = "upsert",
                        id = cleanId,
                        label = cleanLabel,
                    )
                )
            }
        }
        return true
    }

    fun removeEnv(context: Context, id: String) {
        val current = load(context).filterNot { it.id == id }
        persist(context, current)
        if (canSyncWithRust()) {
            syncScope.launch {
                v2Client.mutateCodexCloudWorkspaces(
                    ai.antigem.data.session.CodexCloudWorkspaceMutationV2Request(
                        action = "delete",
                        id = id,
                    )
                )
            }
        }
    }

    private fun persist(context: Context, list: List<CodexCloudEnv>) {
        val arr = JSONArray()
        list.forEach { env ->
            arr.put(JSONObject().put("id", env.id).put("label", env.label))
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENVS, arr.toString())
            .apply()
        _savedEnvs.value = list
    }

    fun labelFor(context: Context, envId: String?): String {
        val id = envId?.trim().orEmpty()
        if (id.isBlank()) return "Codex 云端"
        val found = (_savedEnvs.value.ifEmpty { load(context) }).firstOrNull { it.id == id }
        return found?.label ?: "Codex 云端 · ${id.take(16)}"
    }

    fun messagesFor(conversationId: String): List<ChatMessage>? = cloudMessages[conversationId]

    fun cancel(conversationId: String): Boolean = activeJobs[conversationId]?.let {
        it.cancel()
        true
    } ?: false

    /** Explicit deletion ends local history retention, not the owning cloud execution. */
    internal fun forgetDeletedConversation(conversationId: String) {
        val deletedTurn = cloudMessages[conversationId]?.lastOrNull()?.id ?: return
        fun releaseHistory() {
            cloudMessages.computeIfPresent(conversationId) { _, messages ->
                if (messages.lastOrNull()?.id != deletedTurn) messages else {
                    remoteThreadIds.remove(conversationId)
                    null
                }
            }
        }
        val job = activeJobs[conversationId]
        if (job == null) releaseHistory() else job.invokeOnCompletion {
            activeJobs.remove(conversationId, job)
            releaseHistory()
        }
    }

    internal fun setThreadId(conversationId: String, threadId: String) {
        if (threadId.isNotBlank()) remoteThreadIds[conversationId] = threadId
    }

    internal fun buildCloudExecArgv(
        prompt: String,
        envId: String?,
        modelId: String?,
        resumeThreadId: String?,
    ): List<String> = buildList {
        add("codex")
        add("exec")
        if (!resumeThreadId.isNullOrBlank()) {
            add("resume")
            add(resumeThreadId)
        }
        add("--cloud")
        envId?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("-") }?.let {
            add("--env")
            add(it)
        }
        modelId?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("-") }?.let {
            add("--model")
            add(it)
        }
        add("--json")
        add("--")
        add(prompt)
    }

    internal fun submitCloudTurn(
        backend: CodexSessionFacade,
        conv: Conversation,
        prompt: String,
        modelId: String,
        onAccepted: (String) -> Unit,
    ): Boolean {
        val convId = conv.id
        val envId = conv.cloudProjectId.orEmpty()
        val now = System.currentTimeMillis()
        val title = if (conv.title == "New Chat" || conv.title.isBlank()) {
            prompt.lines().firstOrNull { it.isNotBlank() }?.trim()?.take(40) ?: "Codex Cloud"
        } else conv.title
        val updatedConv = conv.copy(title = title, updatedAt = now, modelId = modelId)
        backend.store.currentConversation.value = updatedConv
        backend._cloudConversations.update { list ->
            listOf(updatedConv) + list.filterNot { it.id == convId }
        }

        val existing = cloudMessages[convId] ?: backend.store.messages.value.filter { it.conversationId == convId }
        val userMsg = ChatMessage(
            id = "codex_cloud_u_${UUID.randomUUID()}",
            conversationId = convId,
            role = MessageRole.USER,
            content = prompt,
            createdAt = now,
            sequence = existing.size,
        )
        val assistantMsgId = "codex_cloud_a_${UUID.randomUUID()}"
        val initialAssistant = ChatMessage(
            id = assistantMsgId,
            conversationId = convId,
            role = MessageRole.ASSISTANT,
            content = "",
            isStreaming = true,
            modelId = modelId.ifBlank { null },
            createdAt = now + 1,
            sequence = existing.size + 1,
        )
        val baseHistory = existing + userMsg
        cloudMessages[convId] = baseHistory + initialAssistant
        backend.store.messages.value = baseHistory + initialAssistant
        backend.store.conversationError.value = null
        backend._cloudStreaming.value = true
        backend._cloudRunState.value = AgentRunSnapshot(
            conversationId = convId,
            agent = AgentKind.CODEX,
            phase = AgentRunPhase.WAITING_MODEL,
            label = "连接 Codex 云端…",
            turnId = assistantMsgId,
            startedAtMs = now,
            updatedAtMs = now,
        )
        onAccepted(convId)

        activeJobs.remove(convId)?.cancel()
        val job = backend.backendScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            val runtime = RuntimeEnvironments.current(backend.application)
            if (!runtime.isInstalled || !runtime.supportsStdio) {
                finishWithError(backend, convId, baseHistory, assistantMsgId, "本地 Linux 环境未就绪，无法运行 codex --cloud。")
                activeJobs.remove(convId, coroutineContext.job)
                return@launch
            }
            val argv = buildCloudExecArgv(prompt, envId, modelId, remoteThreadIds[convId])
            val textParts = mutableListOf<String>()
            val errors = linkedSetOf<String>()
            val thoughtParts = mutableListOf<String>()
            val toolCalls = LinkedHashMap<String, ToolCall>()
            val diffEntries = LinkedHashMap<String, FileDiffEntry>()
            val rawNonJson = StringBuilder()
            val outcome = CodexCloudTurnOutcome()

            fun publish(streaming: Boolean, phase: AgentRunPhase, label: String = "") {
                if (cloudMessages[convId]?.lastOrNull()?.id != assistantMsgId) return
                val structured = if (diffEntries.isNotEmpty()) {
                    listOf(
                        StructuredBlock.FileDiff(
                            id = "codex_cloud_diff_$assistantMsgId",
                            sequence = 0,
                            status = if (streaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                            entries = diffEntries.values.toList(),
                            summary = "代码改动 · ${diffEntries.size} 个文件",
                        )
                    )
                } else emptyList()
                val msg = ChatMessage(
                    id = assistantMsgId,
                    conversationId = convId,
                    role = MessageRole.ASSISTANT,
                    content = textParts.joinToString("\n\n").ifBlank {
                        if (!streaming && errors.isEmpty()) rawNonJson.toString().trim() else ""
                    },
                    thoughtText = thoughtParts.joinToString("\n\n").takeIf { it.isNotBlank() },
                    toolCalls = toolCalls.values.toList(),
                    structuredBlocks = structured,
                    isStreaming = streaming,
                    modelId = modelId.ifBlank { null },
                    createdAt = now + 1,
                    sequence = baseHistory.size,
                ).withCloudReceipts(phase, errors)
                val full = baseHistory + msg
                cloudMessages[convId] = full
                if (backend.store.currentConversation.value?.id == convId) {
                    backend.store.messages.value = full
                    backend._cloudRunState.value = AgentRunSnapshot(
                        conversationId = convId,
                        agent = AgentKind.CODEX,
                        phase = phase,
                        label = label,
                        startedAtMs = now,
                        updatedAtMs = System.currentTimeMillis(),
                        turnId = assistantMsgId,
                        terminalConfirmed = phase.isTerminal && outcome.nativePhase == phase,
                    )
                }
            }

            try {
                val result = runtime.executeArgvLive(argv = argv, workingDir = runtime.homePath, captureOutput = false) { line ->
                    if (cloudMessages[convId]?.lastOrNull()?.id != assistantMsgId) return@executeArgvLive
                    val trimmed = line.trim()
                    if (trimmed.isEmpty()) return@executeArgvLive
                    val obj = runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
                    if (obj == null) {
                        if (rawNonJson.length < 16_000) rawNonJson.appendLine(trimmed)
                        return@executeArgvLive
                    }
                    val eventType = obj.strField("type") ?: return@executeArgvLive
                    when (eventType) {
                        "thread.started" -> {
                            obj.strField("thread_id")?.let { setThreadId(convId, it) }
                            publish(true, AgentRunPhase.WAITING_MODEL, "Codex 云端已连接")
                        }
                        "turn.started" -> publish(true, AgentRunPhase.WAITING_MODEL)
                        "turn.completed" -> outcome.observe("turn.completed")
                        "item.started", "item.updated", "item.completed" -> {
                            val item = obj["item"] as? JsonObject ?: return@executeArgvLive
                            val itemId = item.strField("id") ?: UUID.randomUUID().toString()
                            val itemType = item.strField("type").orEmpty()
                            val done = eventType == "item.completed"
                            when (itemType) {
                                "agent_message" -> {
                                    val t = item.strField("text").orEmpty()
                                    if (t.isNotBlank()) {
                                        if (done || textParts.isEmpty()) {
                                            if (textParts.lastOrNull() != t) textParts.add(t)
                                        } else {
                                            textParts[textParts.lastIndex] = t
                                        }
                                        publish(true, AgentRunPhase.GENERATING)
                                    }
                                }
                                "reasoning" -> {
                                    val t = item.strField("text").orEmpty()
                                    if (t.isNotBlank()) {
                                        if (thoughtParts.lastOrNull() != t) thoughtParts.add(t)
                                        publish(true, AgentRunPhase.THINKING)
                                    }
                                }
                                "command_execution" -> {
                                    val cmd = item.strField("command").orEmpty()
                                    val out = item.strField("aggregated_output").orEmpty()
                                    val status = codexCloudCommandStatus(done, item.strField("status")).name
                                    toolCalls[itemId] = ToolCall(
                                        id = itemId,
                                        name = "bash",
                                        toolType = ToolType.BASH,
                                        command = cmd.ifBlank { "cloud command" },
                                        output = out,
                                        status = status,
                                    )
                                    publish(true, AgentRunPhase.RUNNING_COMMAND)
                                }
                                "file_change" -> {
                                    // A failed native patch may still list files it attempted to change.
                                    if (!done || item.strField("status") != "completed") return@executeArgvLive
                                    val changes = item["changes"] as? JsonArray
                                    changes?.forEach { el ->
                                        val c = el as? JsonObject ?: return@forEach
                                        val p = c.strField("path").orEmpty()
                                        if (p.isNotBlank()) {
                                            val kind = c.strField("kind") ?: "modify"
                                            diffEntries[p] = FileDiffEntry(path = p, changeType = kind)
                                        }
                                    }
                                    publish(true, AgentRunPhase.EDITING)
                                }
                            }
                        }
                        "error", "turn.failed" -> {
                            outcome.observe(eventType)
                            val errMsg = obj.strField("message")
                                ?: (obj["error"] as? JsonObject)?.strField("message")
                                ?: "Codex 云端执行失败"
                            errors.add(errMsg)
                            publish(false, AgentRunPhase.FAILED)
                        }
                    }
                }
                val terminal = outcome.onExit(result.exitCode)
                if (terminal == AgentRunPhase.FAILED && errors.isEmpty() && result.exitCode != 0) {
                    val err = rawNonJson.toString().trim().ifBlank { "codex exec --cloud 退出码 ${result.exitCode}" }
                    errors.add(err)
                }
                publish(false, terminal)
            } catch (_: CancellationException) {
                publish(false, outcome.nativePhase ?: AgentRunPhase.CANCELED)
            } catch (e: Exception) {
                val native = outcome.nativePhase
                if (native != null) publish(false, native)
                else finishWithError(backend, convId, baseHistory, assistantMsgId, e.message ?: "Codex 云端执行出错")
            } finally {
                activeJobs.remove(convId, coroutineContext.job)
                if (cloudMessages[convId]?.lastOrNull()?.id == assistantMsgId && backend.store.currentConversation.value?.id == convId) {
                    backend._cloudStreaming.value = false
                }
            }
        }
        activeJobs[convId] = job
        job.start()
        return true
    }

    private fun finishWithError(
        backend: CodexSessionFacade,
        convId: String,
        baseHistory: List<ChatMessage>,
        assistantMsgId: String,
        message: String,
    ) {
        val previous = cloudMessages[convId] ?: return
        val msg = previous.lastOrNull()?.withCloudFailure(assistantMsgId, message) ?: return
        val full = baseHistory + msg
        if (!cloudMessages.replace(convId, previous, full)) return
        if (backend.store.currentConversation.value?.id == convId) {
            backend.store.messages.value = full
            backend._cloudStreaming.value = false
            backend._cloudRunState.value = AgentRunSnapshot(
                conversationId = convId,
                agent = AgentKind.CODEX,
                phase = AgentRunPhase.FAILED,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    private fun JsonObject.strField(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
}

internal fun ChatMessage.withCloudFailure(expectedId: String, message: String): ChatMessage? {
    if (id != expectedId) return null
    val previousErrors = structuredBlocks.filterIsInstance<StructuredBlock.ErrorDetail>().map { it.userMessage }
    return copy(isStreaming = false).withCloudReceipts(AgentRunPhase.FAILED, (previousErrors + message).distinct())
}

// The chat feed renders a structured reply instead of its legacy fields. Carry
// those fields across once, with errors outside the reply's Markdown parser.
internal fun ChatMessage.withCloudReceipts(phase: AgentRunPhase, errors: Collection<String> = emptyList()): ChatMessage {
    if (errors.isEmpty() && (phase != AgentRunPhase.COMPLETED || structuredBlocks.none { it is StructuredBlock.FileDiff })) {
        return this
    }
    val blocks = buildList {
        thoughtText?.takeIf { it.isNotBlank() }?.let {
            add(StructuredBlock.Thinking("codex_cloud_thought_$id", sequence = size, text = it))
        }
        for (tool in toolCalls) {
            add(StructuredBlock.ToolExecution(
                id = "codex_cloud_tool_${tool.id}",
                sequence = size,
                status = ExecutionState.fromLegacyStatus(tool.status),
                toolCallId = tool.id,
                toolCall = tool,
            ))
        }
        for (diff in structuredBlocks.filterIsInstance<StructuredBlock.FileDiff>()) {
            // Codex Cloud only adds files from completed native file_change items.
            add(diff.copy(sequence = size, status = ExecutionState.SUCCESS))
        }
        if (content.isNotBlank()) {
            add(StructuredBlock.Text("codex_cloud_text_$id", sequence = size, markdown = content))
        }
        errors.forEachIndexed { index, message ->
            add(StructuredBlock.ErrorDetail(
                id = "codex_cloud_error_${id}_$index",
                sequence = size,
                title = "Codex 云端错误",
                userMessage = message,
            ))
        }
    }
    return copy(structuredBlocks = blocks)
}
