package com.agclio.data.agent

import com.agclio.domain.model.AiModel
import com.agclio.domain.model.ChatAttachment

enum class AgentConnection { DISCONNECTED, CONNECTING, READY }

data class AgentControlChoice(
    val id: String, val label: String,
    val description: String = "", val argumentHint: String = "",
    /** Standardized Rust permission kind, independent of the provider's native ID. */
    val permissionKind: String? = null,
    /** Native select group is presentation metadata, not part of the operation ID. */
    val groupLabel: String? = null,
    /** Native permission-request option kind; distinct from configuration presets. */
    val approvalKind: String? = null,
    val modelVariant: AiModel? = null,
    val speedBase: String? = null,
) {
    val displayLabel: String get() = groupLabel?.takeIf { it.isNotBlank() }?.let { "$it · $label" } ?: label
}

/** Stable application semantics. Protocol-specific aliases are resolved by their adapters. */
enum class AgentControlCategory {
    MODEL, MODE, PRESET, REASONING, REVIEW, SPEED, PERMISSION, OTHER, MODEL_CONFIG;

    companion object {
        fun fromWire(category: String?, id: String = ""): AgentControlCategory {
            val kind = category?.trim()?.lowercase()
            // Older catalogs exposed independent agent presets as mode or unclassified controls.
            if (kind == null || kind == "other" || kind == "mode" || kind == "model_config") {
                when (id.trim().lowercase().replace("_", "").replace("-", "")) {
                    "agentpreset", "preset" -> return PRESET
                    "thinkingenabled", "enablethinking", "thinking", "reasoningeffort", "thinkinglevel" -> return REASONING
                }
            }
            return when (kind) {
                "agent_preset", "agentpreset", "preset" -> PRESET
                "model" -> MODEL
                "model_config" -> MODEL_CONFIG
                "mode", "collaboration_mode" -> MODE
                "thought_level", "reasoning", "thinking" -> REASONING
                "review" -> REVIEW
                "speed", "service_tier" -> SPEED
                "permission", "approval", "sandbox" -> PERMISSION
                else -> OTHER
            }
        }
    }
}

enum class AgentControlScope { SESSION, WORKSPACE, GLOBAL }
enum class AgentControlType { SELECT, TOGGLE, READ_ONLY }

/** Both settings and composer use a switch only when the native boolean state is known. */
fun AgentControlType.canRenderSwitch(selectedId: String?, choiceIds: List<String>): Boolean =
    this == AgentControlType.TOGGLE && selectedId in listOf("true", "false") &&
        choiceIds.size == 2 && choiceIds.toSet() == setOf("true", "false")
enum class AgentControlPlacement { QUICK, MORE, SETTINGS }

data class AgentControl(
    val id: String,
    val label: String,
    /** Known native value, even if not among the offered choices; null means unobserved. */
    val selectedId: String?,
    val choices: List<AgentControlChoice>,
    val category: String? = null,
    val scope: AgentControlScope = AgentControlScope.SESSION,
    val confirmedWrite: Boolean = false,
    val type: AgentControlType = AgentControlType.SELECT,
    val description: String = "",
    // Scope determines what is changed; placement determines where it is edited.
    val placement: AgentControlPlacement = when {
        scope != AgentControlScope.SESSION -> AgentControlPlacement.SETTINGS
        AgentControlCategory.fromWire(category, id) in setOf(
            AgentControlCategory.MODE, AgentControlCategory.PRESET, AgentControlCategory.REASONING, AgentControlCategory.PERMISSION,
        ) -> AgentControlPlacement.QUICK
        else -> AgentControlPlacement.MORE
    },
    /** Presentation preference only: retain the full native catalog and current/pending choices. */
    val quickChoiceIds: Set<String>? = null,
    /** A request/native pending state; never a substitute for [selectedId]. */
    val transition: AgentControlTransition? = null,
) {
    val semantic: AgentControlCategory get() = AgentControlCategory.fromWire(category, id)
    val isChatControl: Boolean get() = placement != AgentControlPlacement.SETTINGS &&
        (choices.isNotEmpty() || type == AgentControlType.READ_ONLY)

    fun composerChoices(vararg pendingIds: String?): List<AgentControlChoice> {
        val preferred = quickChoiceIds ?: return choices
        if (placement != AgentControlPlacement.QUICK) return choices
        return choices.filter { it.id in preferred || it.id == selectedId || it.id == transition?.targetId || it.id in pendingIds }
            .ifEmpty { choices }
    }
}

data class AgentContextUsage(val used: Long, val limit: Long)

data class AgentApproval(
    val id: String,
    val title: String,
    val preview: String?,
    val choices: List<AgentControlChoice>,
    val denyId: String?,
)

data class AgentQuotaWindow(
    val label: String,
    val remaining: Float,
    val resetIso: String?,
    val accountDeltaUsedPercent: Double? = null,
    val observedAtMs: Long? = null,
)
data class AgentQuotaGroup(val label: String, val windows: List<AgentQuotaWindow>)
/** Provider-native buckets include amounts and disabled/unknown windows, not just percentage meters. */
data class AgentNativeQuotaBucket(
    val group: String, val id: String, val label: String,
    val remainingFraction: Float?, val remainingAmount: String?,
    val resetIso: String?, val resetInSeconds: Long?, val disabled: Boolean?,
    val nativeGroupId: String? = null, val nativeWindow: String? = null,
) {
    fun isExpired(observedAtMs: Long?, now: Long = System.currentTimeMillis()): Boolean {
        val reset = resetIso?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
        return if (reset != null) reset <= now
        else if (observedAtMs != null && resetInSeconds != null) now - observedAtMs >= resetInSeconds.coerceAtMost(Long.MAX_VALUE / 1000) * 1000
        else false
    }
    fun detail(observedAtMs: Long?, now: Long = System.currentTimeMillis()): String = buildList {
        add(when {
            disabled == true -> "已停用"
            isExpired(observedAtMs, now) -> "已到重置时间 · 待刷新"
            remainingFraction != null -> String.format(java.util.Locale.ROOT, "%.2f%%", remainingFraction * 100)
            remainingAmount != null -> "剩余 " + remainingAmount
            else -> "剩余未知"
        })
        resetIso?.let { add("重置 " + it) }
        resetInSeconds?.let { add("采集时剩余 " + it + " 秒") }
        if (disabled == null) add("启停未知")
    }.joinToString(" · ")
}
data class AgentQuotaStatus(val loading: Boolean = false, val error: String? = null,
    val groups: List<AgentQuotaGroup> = emptyList(),
    val nativeBuckets: List<AgentNativeQuotaBucket> = emptyList(),
    val observedAtMs: Long? = null, val nativeGroupNames: List<String> = emptyList(),
    val creditsEnabled: Boolean? = null, val nativeSource: String? = null
) {
    companion object {
        const val NATIVE_FRESHNESS_MS = 300_000L
    }

    /** Detailed native buckets are authoritative when present; never resurrect stale percentages from a summary. */
    fun displayGroups(now: Long = System.currentTimeMillis()): List<AgentQuotaGroup> {
        val observed = observedAtMs
        if (observed != null || nativeBuckets.isNotEmpty()) {
            if (observed == null || now - observed !in 0L..NATIVE_FRESHNESS_MS) return emptyList()
            return nativeBuckets.filter { it.disabled != true && !it.isExpired(observed, now) }
                .groupBy { it.group }.mapNotNull { (label, buckets) ->
                    val windows = buckets.mapNotNull { bucket ->
                        bucket.remainingFraction?.takeIf { it.isFinite() && it in 0f..1f }?.let {
                            AgentQuotaWindow(bucket.label, it, bucket.resetIso)
                        }
                    }
                    windows.takeIf { it.isNotEmpty() }?.let { AgentQuotaGroup(label, it) }
                }
        }
        return groups.mapNotNull { group ->
            group.windows.filter { it.remaining.isFinite() && it.remaining in 0f..1f }
                .takeIf { it.isNotEmpty() }?.let { group.copy(windows = it) }
        }
    }
}

data class AgentChatControls(
    val conversationId: String,
    val connection: AgentConnection = AgentConnection.DISCONNECTED,
    val models: List<AiModel> = emptyList(),
    val modelId: String = "",
    val options: List<AgentControl> = emptyList(),
    val context: AgentContextUsage? = null,
    val commands: List<AgentControlChoice> = emptyList(),
    val approval: AgentApproval? = null,
    val canSteer: Boolean = false,
    val canQueue: Boolean = false,
    val queuedCount: Int = 0,
    val canSend: Boolean = false,
)

/** On-demand native option projection and its paired action interface.
 * Reuses the same AgentControl records as negotiated ACP controls. */
interface AgentChatOptionsBackend {
    fun observeChatOptions(modelId: String): kotlinx.coroutines.flow.Flow<List<AgentControl>>

    /** Capture the current owner without connecting, refreshing, or starting the native CLI. */
    fun controlBinding(conversationId: String?, modelId: String, option: AgentControl): AgentControlBinding? = null

    fun selectChatOption(request: AgentControlRequest) {
        val binding = request.binding
        if (binding.owner !== this && binding.owner != confirmedChatOptionsScope()) return
        selectChatOption(binding.conversationId, binding.modelId, request.optionId, request.choiceId)
    }

    fun selectChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String)
    /** Stable native owner of a confirmed write; null when there is no valid binding. */
    fun confirmedChatOptionsScope(): Any? = null
    fun selectConfirmedChatOption(request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit) {
        val binding = request.binding
        if (binding.owner != confirmedChatOptionsScope()) {
            onComplete(AgentControlWriteState.Rejected())
            return
        }
        // Older implementations don't distinguish read-back from staging. Observe their
        // control projection rather than pretending that a Boolean is a next-turn receipt.
        selectConfirmedChatOption(binding.conversationId, binding.modelId, request.optionId, request.choiceId) { accepted ->
            onComplete(if (accepted) AgentControlWriteState.Accepted else AgentControlWriteState.Rejected())
        }
    }

    /** Confirmed controls report success after native read-back or validation and commitment of a next-turn override. */
    fun selectConfirmedChatOption(conversationId: String?, modelId: String, optionId: String, choiceId: String,
                                  onComplete: (Boolean) -> Unit) { onComplete(false) }
}

/** Chat controls negotiated by a backend for a specific conversation. */
interface AgentChatControlBackend {
    fun controls(conversationId: String): AgentChatControls?

    /** Capture the current owner without connecting, refreshing, or starting the native CLI. */
    fun controlBinding(conversationId: String, option: AgentControl): AgentControlBinding? = null

    fun connect(conversationId: String)
    fun sendPrompt(conversationId: String, content: String, attachments: List<ChatAttachment>): Boolean
    fun quotas(conversationId: String): kotlinx.coroutines.flow.Flow<AgentQuotaStatus?> = kotlinx.coroutines.flow.flowOf(null)
    fun refreshQuotas(conversationId: String) = Unit
    fun selectModel(conversationId: String, modelId: String)
    /** Typed request already resolved to this routed backend by the caller. */
    fun selectOption(request: AgentControlRequest) = selectOption(request) {}

    fun selectOption(request: AgentControlRequest, onComplete: (AgentControlWriteState) -> Unit) {
        val binding = request.binding
        val conversationId = binding.conversationId
        val current = conversationId?.let(::controls)
        val option = current?.options?.firstOrNull { it.id == request.optionId }
        if (conversationId == null || current == null || current.conversationId != conversationId ||
            current.connection != AgentConnection.READY || option == null || option.scope != binding.scope || option.type == AgentControlType.READ_ONLY ||
            option.choices.none { it.id == request.choiceId } ||
            (binding.modelId.isNotBlank() && current.modelId.isNotBlank() && current.modelId != binding.modelId)
        ) {
            onComplete(AgentControlWriteState.Rejected())
            return
        }
        val native = controlBinding(conversationId, option)
        if (if (native == null) binding.owner !== this else native != binding) {
            onComplete(AgentControlWriteState.Rejected())
            return
        }
        selectOption(conversationId, request.optionId, request.choiceId)
        onComplete(AgentControlWriteState.AwaitingNative)
    }

    fun selectOption(conversationId: String, optionId: String, choiceId: String)
    fun answerApproval(conversationId: String, requestId: String, choiceId: String?)
}
