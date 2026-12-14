package ai.antigem.data.agent.claude

import android.content.Context
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AgentRunPhase
import ai.antigem.domain.model.AgentRunSnapshot
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Saved Claude Cloud target: either a self-hosted environment (`ccpool_...`) or an existing session ID/URL. */
data class ClaudeCloudTarget(
    val id: String,
    val label: String,
)

/**
 * Pure-Kotlin Claude Code Cloud runner backed directly by the locally installed `claude` CLI:
 * - New cloud session: `claude --cloud [--environment <ccpool_...>] [--model <model>] <prompt>`
 * - Follow-up on existing cloud session: `claude --cloud <session_id|url> -p <prompt> [--model <model>]`
 */
object ClaudeCloudWorkspace {
    private const val PREFS_NAME = "claude_cloud_workspace"
    private const val KEY_TARGETS = "saved_targets_json"
    const val DEFAULT_TARGET_ID = ""

    private val SESSION_URL_REGEX = Regex("""https://claude\.ai/code/session_[A-Za-z0-9_-]+""")
    private val SESSION_ID_REGEX = Regex("""\bsession_[A-Za-z0-9_-]+\b""")

    private val _savedTargets = MutableStateFlow<List<ClaudeCloudTarget>>(emptyList())
    val savedTargets: StateFlow<List<ClaudeCloudTarget>> = _savedTargets.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val remoteSessionIds = ConcurrentHashMap<String, String>()
    private val cloudMessages = ConcurrentHashMap<String, List<ChatMessage>>()

    fun load(context: Context): List<ClaudeCloudTarget> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TARGETS, null)
            .orEmpty()
        val parsed = runCatching {
            if (raw.isBlank()) emptyList() else {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.optString("id").trim()
                    if (id.isBlank()) return@mapNotNull null
                    val label = o.optString("label").trim().ifBlank { id }
                    ClaudeCloudTarget(id, label)
                }
            }
        }.getOrDefault(emptyList())
        _savedTargets.value = parsed
        return parsed
    }

    fun addTarget(context: Context, id: String, label: String): Boolean {
        val cleanId = id.trim()
        if (cleanId.isBlank() || cleanId.startsWith("-") || cleanId.any { it.isWhitespace() }) return false
        val cleanLabel = label.trim().ifBlank { cleanId.substringAfterLast('/') }
        val current = load(context).filterNot { it.id == cleanId } + ClaudeCloudTarget(cleanId, cleanLabel)
        persist(context, current)
        return true
    }

    fun removeTarget(context: Context, id: String) {
        val current = load(context).filterNot { it.id == id }
        persist(context, current)
    }

    private fun persist(context: Context, list: List<ClaudeCloudTarget>) {
        val arr = JSONArray()
        list.forEach { target ->
            arr.put(JSONObject().put("id", target.id).put("label", target.label))
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TARGETS, arr.toString())
            .apply()
        _savedTargets.value = list
    }

    fun labelFor(context: Context, targetId: String?): String {
        val id = targetId?.trim().orEmpty()
        if (id.isBlank()) return "Claude 云端"
        val found = (_savedTargets.value.ifEmpty { load(context) }).firstOrNull { it.id == id }
        return found?.label ?: "Claude 云端 · ${id.substringAfterLast('/').take(16)}"
    }

    fun messagesFor(conversationId: String): List<ChatMessage>? = cloudMessages[conversationId]

    fun cancel(conversationId: String): Boolean = activeJobs.remove(conversationId)?.let {
        it.cancel()
        true
    } ?: false

    private fun isExistingSessionTarget(value: String): Boolean =
        value.startsWith("session_") || value.startsWith("https://claude.ai/code/")

    internal fun buildCloudArgv(
        prompt: String,
        targetId: String?,
        modelId: String?,
        existingSessionId: String?,
    ): List<String> = buildList {
        add("claude")
        val cleanTarget = targetId?.trim().orEmpty()
        val attachSession = existingSessionId?.takeIf { it.isNotBlank() }
            ?: cleanTarget.takeIf { isExistingSessionTarget(it) }
        val envId = cleanTarget.takeIf { it.isNotBlank() && !isExistingSessionTarget(it) && !it.startsWith("-") }

        if (attachSession != null) {
            // Official Claude Code CLI: `claude --cloud <session_id|url> -p <message>`
            add("--cloud")
            add(attachSession)
            modelId?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("-") }?.let {
                add("--model")
                add(it)
            }
            add("-p")
            add(prompt)
        } else {
            // Official Claude Code CLI: `claude --cloud [--environment <ccpool_...>] [--model <model>] <description>`
            if (envId != null) {
                add("--environment")
                add(envId)
            }
            modelId?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("-") }?.let {
                add("--model")
                add(it)
            }
            add("--cloud")
            add(prompt)
        }
    }

    internal fun submitCloudTurn(
        backend: ClaudeChatBackend,
        conv: Conversation,
        prompt: String,
        modelId: String,
        onAccepted: (String) -> Unit,
    ): Boolean {
        val convId = conv.id
        val targetId = conv.cloudProjectId.orEmpty()
        val now = System.currentTimeMillis()
        val title = if (conv.title == "New Chat" || conv.title.isBlank()) {
            prompt.lines().firstOrNull { it.isNotBlank() }?.trim()?.take(40) ?: "Claude Cloud"
        } else conv.title
        val updatedConv = conv.copy(title = title, updatedAt = now, modelId = modelId, isCloud = true)
        backend.store.currentConversation.value = updatedConv
        backend._conversations.update { list ->
            listOf(updatedConv) + list.filterNot { it.id == convId }
        }

        val existing = cloudMessages[convId] ?: backend._messages.value.filter { it.conversationId == convId }
        val userMsg = ChatMessage(
            id = "claude_cloud_u_${UUID.randomUUID()}",
            conversationId = convId,
            role = MessageRole.USER,
            content = prompt,
            createdAt = now,
            sequence = existing.size,
        )
        val assistantMsgId = "claude_cloud_a_${UUID.randomUUID()}"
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
        backend._messages.value = baseHistory + initialAssistant
        backend._conversationError.value = null
        backend._isStreaming.value = true
        backend._runState.value = AgentRunSnapshot(
            conversationId = convId,
            agent = AgentKind.CLAUDE,
            phase = AgentRunPhase.WAITING_MODEL,
            label = if (remoteSessionIds[convId] != null || isExistingSessionTarget(targetId)) {
                "向 Claude 云端发送消息…"
            } else {
                "创建 Claude 云端会话…"
            },
            startedAtMs = now,
            updatedAtMs = now,
        )
        onAccepted(convId)

        activeJobs.remove(convId)?.cancel()
        val job = backend.backendScope.launch {
            val runtime = RuntimeEnvironments.current(backend.application)
            if (!runtime.isInstalled || !runtime.supportsStdio) {
                finish(backend, convId, baseHistory, assistantMsgId, modelId, "本地 Linux 环境未就绪，无法运行 claude --cloud。", AgentRunPhase.FAILED)
                return@launch
            }
            val argv = buildCloudArgv(prompt, targetId, modelId, remoteSessionIds[convId])
            val outputLines = mutableListOf<String>()

            fun publish(streaming: Boolean, phase: AgentRunPhase, label: String = "") {
                val body = outputLines.joinToString("\n").trim()
                val msg = ChatMessage(
                    id = assistantMsgId,
                    conversationId = convId,
                    role = MessageRole.ASSISTANT,
                    content = body,
                    isStreaming = streaming,
                    modelId = modelId.ifBlank { null },
                    createdAt = now + 1,
                    sequence = baseHistory.size,
                )
                val full = baseHistory + msg
                cloudMessages[convId] = full
                if (backend.store.currentConversation.value?.id == convId) {
                    backend._messages.value = full
                    backend._runState.value = AgentRunSnapshot(
                        conversationId = convId,
                        agent = AgentKind.CLAUDE,
                        phase = phase,
                        label = label,
                        startedAtMs = if (phase.isActive) now else null,
                        updatedAtMs = System.currentTimeMillis(),
                    )
                }
            }

            try {
                val result = runtime.executeArgvLive(argv = argv, workingDir = runtime.homePath) { line ->
                    val cleaned = stripAnsi(line).trimEnd()
                    if (cleaned.isBlank()) return@executeArgvLive
                    SESSION_URL_REGEX.find(cleaned)?.value?.let { url ->
                        remoteSessionIds[convId] = url
                    } ?: SESSION_ID_REGEX.find(cleaned)?.value?.let { sid ->
                        remoteSessionIds.putIfAbsent(convId, sid)
                    }
                    outputLines.add(cleaned)
                    publish(true, AgentRunPhase.GENERATING)
                }
                val finalText = outputLines.joinToString("\n").trim()
                if (result.exitCode != 0 && finalText.isBlank()) {
                    finish(backend, convId, baseHistory, assistantMsgId, modelId, "claude --cloud 执行失败（退出码 ${result.exitCode}）。", AgentRunPhase.FAILED)
                } else if (finalText.isBlank()) {
                    val sessionRef = remoteSessionIds[convId]
                    val fallback = if (sessionRef != null) {
                        "消息已发送至 Claude 云端会话：$sessionRef"
                    } else {
                        "已提交至 Claude 云端（可在 claude.ai/code 查看实时进度）。"
                    }
                    finish(backend, convId, baseHistory, assistantMsgId, modelId, fallback, AgentRunPhase.COMPLETED)
                } else {
                    publish(false, if (result.exitCode == 0) AgentRunPhase.COMPLETED else AgentRunPhase.FAILED)
                }
            } catch (_: CancellationException) {
                publish(false, AgentRunPhase.CANCELED)
            } catch (e: Exception) {
                finish(backend, convId, baseHistory, assistantMsgId, modelId, "Claude 云端执行出错：${e.message}", AgentRunPhase.FAILED)
            } finally {
                activeJobs.remove(convId)
                if (backend.store.currentConversation.value?.id == convId) {
                    backend._isStreaming.value = false
                }
            }
        }
        activeJobs[convId] = job
        return true
    }

    private fun finish(
        backend: ClaudeChatBackend,
        convId: String,
        baseHistory: List<ChatMessage>,
        assistantMsgId: String,
        modelId: String,
        text: String,
        phase: AgentRunPhase,
    ) {
        val msg = ChatMessage(
            id = assistantMsgId,
            conversationId = convId,
            role = MessageRole.ASSISTANT,
            content = text,
            isStreaming = false,
            modelId = modelId.ifBlank { null },
            sequence = baseHistory.size,
        )
        val full = baseHistory + msg
        cloudMessages[convId] = full
        if (backend.store.currentConversation.value?.id == convId) {
            backend._messages.value = full
            backend._isStreaming.value = false
            backend._runState.value = AgentRunSnapshot(
                conversationId = convId,
                agent = AgentKind.CLAUDE,
                phase = phase,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    private val ANSI_REGEX = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")
    private fun stripAnsi(text: String): String = ANSI_REGEX.replace(text, "")
}
