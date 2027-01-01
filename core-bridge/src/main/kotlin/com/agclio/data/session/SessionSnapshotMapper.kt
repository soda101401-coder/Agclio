package com.agclio.data.session

import com.agclio.data.local.RustPublicServices
import com.agclio.data.json.bool
import com.agclio.data.json.int
import com.agclio.data.json.long
import com.agclio.data.json.nonBlankStr
import com.agclio.data.json.stringList
import com.agclio.data.agent.AgentApproval
import com.agclio.data.agent.AgentControl
import com.agclio.data.agent.AgentControlChoice
import com.agclio.data.agent.AgentControlType
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.AiModel
import com.agclio.domain.model.AgentRunPhase
import com.agclio.domain.model.AgentRunSnapshot
import com.agclio.domain.model.ChatAttachment
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ChoiceOption
import com.agclio.domain.model.ChoiceQuestion
import com.agclio.domain.model.ChoiceQuestionnaire
import com.agclio.domain.model.ContextWindowState
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.MessageRole
import com.agclio.domain.model.SessionUsageSummary
import com.agclio.domain.model.StructuredBlock
import com.agclio.domain.model.ToolCall
import com.agclio.domain.model.ToolType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Resolves the native [AgentKind] slot for a [ProviderId].
 * ACP and retired history remain distinct from plain AGY conversations.
 */
fun ProviderId.toAgentKind(): AgentKind = when (this) {
    ProviderId.CODEX -> AgentKind.CODEX
    ProviderId.CLAUDE -> AgentKind.CLAUDE
    ProviderId.OPENCODE -> AgentKind.OPENCODE
    ProviderId.DSH -> AgentKind.DSH
    ProviderId.AGY, ProviderId.ACP, ProviderId.PASEO -> AgentKind.AGY
}

fun Conversation.toProviderId(): ProviderId = when {
    acpProvider != null -> ProviderId.ACP
    else -> when (agent) {
        AgentKind.CODEX -> ProviderId.CODEX
        AgentKind.CLAUDE -> ProviderId.CLAUDE
        AgentKind.OPENCODE -> ProviderId.OPENCODE
        AgentKind.DSH -> ProviderId.DSH
        AgentKind.AGY -> ProviderId.AGY
    }
}

fun ChatAttachment.toSessionAttachment(): SessionAttachment = SessionAttachment(
    id = id,
    name = name,
    path = path,
    mimeType = mimeType,
    base64 = base64,
    url = url,
    isImage = isImage,
    isAudio = isAudio,
    reference = reference,
)

fun RunPhase.toAgentRunPhase(): AgentRunPhase = when (this) {
    RunPhase.IDLE -> AgentRunPhase.IDLE
    RunPhase.STARTING -> AgentRunPhase.WAITING_MODEL
    RunPhase.RUNNING -> AgentRunPhase.GENERATING
    RunPhase.WAITING_APPROVAL -> AgentRunPhase.WAITING_APPROVAL
    RunPhase.CANCELLING -> AgentRunPhase.GENERATING
    RunPhase.ERROR -> AgentRunPhase.FAILED
}

private fun JsonElement.objOrNull(): JsonObject? = this as? JsonObject

private fun JsonObject.str(key: String): String? = nonBlankStr(key)

private val AGY_PERMISSION_SCOPE_NAMES = mapOf(
    0 to "PERMISSION_SCOPE_UNSPECIFIED",
    1 to "PERMISSION_SCOPE_ONCE",
    2 to "PERMISSION_SCOPE_CONVERSATION",
    3 to "PERMISSION_SCOPE_WORKSPACE",
    4 to "PERMISSION_SCOPE_GLOBAL",
    5 to "PERMISSION_SCOPE_PROJECT",
)
private const val AGY_PERMISSION_SCOPE_ONCE = "PERMISSION_SCOPE_ONCE"
private const val AGY_PERSIST_SUGGESTION_BLOCKED_NAME = "PERSIST_SUGGESTION_TYPE_BLOCKED"
private const val AGY_PERSIST_SUGGESTION_BLOCKED_VALUE = 2

fun ToolRecord.toToolCall(): ToolCall = toToolCall(isAgy = false, agyApproval = null)

private fun ToolRecord.toToolCall(isAgy: Boolean, agyApproval: ApprovalItem?): ToolCall {
    val mappedType = UnifiedToolTimelineMapper.resolveToolType(kind = kind, name = name)
    val metaObj = meta.objOrNull()
    val inputRaw = metaObj?.let { obj ->
        obj.str("inputRaw")
            ?: obj["input"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.toString()
            ?: obj["arguments"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.toString()
    }
    val filePaths = UnifiedToolTimelineMapper.extractFilePaths(metaObj)
    val agyPayload = agyApproval?.payload?.objOrNull()
    val agyInteraction = agyPayload?.get("requestedInteraction")?.objOrNull()
    val agyPermission = agyInteraction?.get("permission")?.objOrNull()
    val approvalScopes = agyPermission?.let { permission ->
        (permission["approvalScopeFilter"] as? JsonArray)?.takeIf { it.isNotEmpty() }?.mapNotNull { entry ->
            (entry as? JsonPrimitive)?.let { value ->
                value.intOrNull?.let { AGY_PERMISSION_SCOPE_NAMES[it] } ?: value.contentOrNull
            }
        } ?: if (
            permission.str("persistSuggestionType") == AGY_PERSIST_SUGGESTION_BLOCKED_NAME ||
            permission.int("persistSuggestionType") == AGY_PERSIST_SUGGESTION_BLOCKED_VALUE
        ) listOf(AGY_PERMISSION_SCOPE_ONCE) else null
    }
    val actionTitle = metaObj?.str("actionTitle") ?: metaObj?.str("title") ?: agyApproval?.title
    val interactionType = metaObj?.str("interactionType") ?: agyPayload?.str("interactionType")
    val durationMs = metaObj?.long("durationMs")
    val stepIndex = metaObj?.int("stepIndex") ?: agyPayload?.int("stepIndex")
    val endStepIndex = metaObj?.int("endStepIndex")
    val trajectoryId = metaObj?.str("trajectoryId") ?: agyPayload?.str("trajectoryId")
    val questionnaire = if (mappedType == ToolType.ASK_CHOICE) {
        val questions = (metaObj?.get("questions") as? JsonArray)?.takeIf { it.isNotEmpty() }
            ?: agyInteraction?.get("askQuestion")?.objOrNull()?.get("questions") as? JsonArray
        questions?.mapIndexedNotNull { index, entry ->
            val question = entry.objOrNull() ?: return@mapIndexedNotNull null
            val prompt = question.str("question") ?: return@mapIndexedNotNull null
            ChoiceQuestion(
                id = (index + 1).toString(),
                prompt = prompt,
                isMultiSelect = question.bool("isMultiSelect") == true,
                options = (question["options"] as? JsonArray)?.mapIndexedNotNull optionMap@{ optionIndex, item ->
                    val option = item.objOrNull() ?: return@optionMap null
                    ChoiceOption(
                        id = option.str("id") ?: (optionIndex + 1).toString(),
                        label = option.str("text") ?: return@optionMap null,
                    )
                }.orEmpty(),
            )
        }?.takeIf { it.isNotEmpty() }?.let {
            ChoiceQuestionnaire(title = actionTitle ?: "Questionnaire", questions = it)
        }
    } else null
    return ToolCall(
        id = id,
        name = name,
        toolType = mappedType,
        command = command.orEmpty(),
        status = if (agyApproval == null) status
        else if (mappedType == ToolType.ASK_CHOICE) "AWAITING_CHOICE" else "PENDING_APPROVAL",
        output = output,
        exitCode = exitCode,
        durationMs = durationMs,
        stepIndex = stepIndex,
        endStepIndex = endStepIndex,
        trajectoryId = trajectoryId,
        interactionType = interactionType,
        questionnaire = questionnaire,
        inputRaw = inputRaw,
        filePaths = filePaths,
        nativeApprovalScopes = approvalScopes,
        actionTitle = actionTitle,
        connectionRequest = metaObj?.get("externalConnectionRequest")?.objOrNull()?.let { request ->
            if (kind == "bash" && name == "commandExecution" && status == "RUNNING" && exitCode == null &&
                request.str("kind") == "githubDevice" && request.str("url") == "https://github.com/login/device") {
                com.agclio.domain.model.ToolConnectionRequest("GitHub", "https://github.com/login/device")
            } else null
        },
    )
}

/** Preserve native descriptors, never reinterpret their file or URL as Android storage.
 * Only an explicit opaque Rust resource ID enables a scoped preview request. */
private fun SessionMessage.projectAttachmentDescriptors(): List<ChatAttachment> =
    (meta.objOrNull()?.get("attachments") as? JsonArray)?.mapIndexedNotNull { index, raw ->
        val item = raw.objOrNull() ?: return@mapIndexedNotNull null
        val kind = item.str("type")
        val mime = item.str("mimeType") ?: item.str("mediaType") ?: item.str("mime")
        val name = item.str("name") ?: item.str("fileName") ?: item.str("title")
            ?: item.str("path")?.substringAfterLast('/')?.takeIf(String::isNotBlank)
        val resource = item.str("resourceId")?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
        if (kind == null && mime == null && name == null && resource == null) return@mapIndexedNotNull null
        ChatAttachment(
            id = item.str("id") ?: "$id:attachment:$index",
            name = name.orEmpty(),
            path = "",
            isImage = kind == "image" || mime?.startsWith("image/") == true,
            isAudio = kind == "audio" || mime?.startsWith("audio/") == true,
            size = item.long("size")?.coerceAtLeast(0L) ?: 0L,
            mimeType = mime,
            rustResourceId = resource,
        )
    }.orEmpty()

fun SessionMessage.toChatMessage(
    conversationId: String,
    agyApprovals: Map<String, ApprovalItem>? = null,
    provider: ProviderId? = null,
    agyCloudPresentation: Boolean = false,
): ChatMessage {
    val mappedRole = when (role.lowercase()) {
        "user" -> MessageRole.USER
        "tool" -> MessageRole.TOOL
        "system" -> MessageRole.SYSTEM
        "summary" -> MessageRole.SUMMARY
        else -> MessageRole.ASSISTANT
    }
    val metaObj = meta.objOrNull()
    val mappedToolCalls = toolCalls.map { it.toToolCall(agyApprovals != null, agyApprovals?.get(it.id)) }
    val mappedBlocks = projectStructuredBlocks(mappedToolCalls) + projectPresentedDeliverables(provider, agyCloudPresentation)
    val userTags = if (mappedRole == MessageRole.USER) metaObj?.stringList("tags").orEmpty() else emptyList()
    val clientId = if (mappedRole == MessageRole.USER) {
        metaObj?.str("clientMessageId")
            ?: metaObj?.get("data")?.objOrNull()?.get("source")?.objOrNull()?.str("rpcId")
            ?: turnId?.takeIf { it.startsWith("acp-prompt-client-") }?.removePrefix("acp-prompt-client-")
            ?: userTags.mapNotNull { tag ->
            tag.takeIf { it.startsWith("client_msg:") }?.removePrefix("client_msg:")?.takeIf(String::isNotBlank)
        }.distinct().singleOrNull()
    } else null
    val displayedAnswer = codexAsyncAnswerDisplay(provider)
    val realtimeDisplay = if (provider == ProviderId.CODEX && mappedRole == MessageRole.USER) {
        metaObj?.get("codexRealtimePresentation")?.objOrNull()?.let { proof ->
            if (proof.str("source") !in setOf("legacyHandoffReceipt", "rolloutReceipt")) null
            else {
                val rawDigest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
                proof.str("displayText")?.takeIf { proof.str("rawDigest") == rawDigest }
            }
        }
    } else null
    val mappedTokenUsage = if (mappedRole == MessageRole.ASSISTANT) extractTurnUsage() else null
    val mappedTurnUsage = extractTurnUsageStats(mappedTokenUsage)
    return ChatMessage(
        id = id,
        conversationId = conversationId,
        role = mappedRole,
        content = displayedAnswer ?: realtimeDisplay ?: text,
        thoughtText = thought,
        toolCalls = mappedToolCalls,
        structuredBlocks = mappedBlocks,
        isStreaming = streaming,
        isReplyFragment = isReplyFragment,
        tokenUsage = mappedTokenUsage,
        turnUsage = mappedTurnUsage,
        modelId = mappedTokenUsage?.model ?: metaObj?.str("model"),
        responseDurationMs = if (mappedRole == MessageRole.ASSISTANT && !streaming && !isReplyFragment) {
            metaObj?.long("responseDurationMs")?.takeIf { it > 0L }
                ?: mappedTokenUsage?.durationMs?.takeIf { it > 0L }
                ?: observedDurationMs
        } else null,
        createdAt = updatedAtMs,
        voiceLine = metaObj?.str("voiceLine"),
        checkpointKey = metaObj?.str("checkpointKey"),
        sentContent = metaObj?.str("sentContent") ?: text.takeIf { displayedAnswer != null || realtimeDisplay != null },
        nativeTurnId = turnId,
        nativeEventId = metaObj?.str("nativeEventId"),
        stepIndex = metaObj?.int("stepIndex"),
        endStepIndex = metaObj?.int("endStepIndex"),
        attachments = if (mappedRole == MessageRole.USER || mappedRole == MessageRole.ASSISTANT) projectAttachmentDescriptors() else emptyList(),
        renderClientId = clientId,
        isSupplement = mappedRole == MessageRole.USER && (metaObj?.bool("isSupplement") == true || "agclio:steer" in userTags),
    )
}

private fun SessionMessage.projectPresentedDeliverables(
    provider: ProviderId?, agyCloudPresentation: Boolean,
): List<StructuredBlock.ArtifactDelivery> {
    if (role != "assistant" || streaming) return emptyList()
    val nativeMeta = meta.objOrNull()
    val files = nativeMeta?.get("presentedFiles") as? JsonArray
        // Existing DSH snapshots carry this legacy wire field, not a second owner.
        ?: if (provider == ProviderId.DSH && id.startsWith("dsh-delivery-") &&
            id.removePrefix("dsh-delivery-").toULongOrNull() != null) {
            nativeMeta?.get("dshPresentedFiles") as? JsonArray
        } else null
    return files?.mapIndexedNotNull { index, entry ->
        val file = entry.objOrNull() ?: return@mapIndexedNotNull null
        val path = file.str("path")?.takeIf { it.startsWith("/") } ?: return@mapIndexedNotNull null
        val name = file.str("name")?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
        StructuredBlock.ArtifactDelivery(
            id = "$id:$index", sequence = index, timestampMs = updatedAtMs,
            name = name, uri = path, summary = file.str("summary").orEmpty(),
            requiresWorkspaceVerification = true,
            agyCloudPresentation = provider == ProviderId.AGY && agyCloudPresentation,
        )
    }.orEmpty()
}

private fun SessionMessage.projectStructuredBlocks(mappedToolCalls: List<ToolCall>): List<StructuredBlock> {
    val phase = meta.objOrNull()?.str("phase")
    val commentary = phase == "commentary"
    val partialAnswer = phase == "partial_answer"
    // Partial answers are stable prose (not optional narration), but may be
    // followed by more tools. Preserve their text and do not declare them final.
    val source = if (blocks.isEmpty() && (commentary || partialAnswer) && text.isNotBlank()) listOf(MessageBlock.Text(text)) else blocks
    if (source.isEmpty()) return emptyList()
    val toolsById = mappedToolCalls.associateBy(ToolCall::id)
    val recordsById = toolCalls.associateBy(ToolRecord::id)
    val seenToolIds = LinkedHashSet<String>()
    val lastIndex = source.lastIndex
    val result = ArrayList<StructuredBlock>(source.size)
    var seq = 0
    fun appendToolBlocks(tool: ToolCall) {
        result.add(
            StructuredBlock.ToolExecution(
                id = "$id:tool:${tool.id}:$seq",
                sequence = seq++,
                timestampMs = updatedAtMs,
                status = ExecutionState.fromLegacyStatus(tool.status),
                toolCallId = tool.id,
                toolCall = tool,
                argumentsRaw = tool.inputRaw,
                targetObject = tool.filePaths.firstOrNull(),
            )
        )
        recordsById[tool.id]?.let { record ->
            result.addAll(
                UnifiedToolTimelineMapper.extractCompanionBlocks(
                    messageId = id,
                    updatedAtMs = updatedAtMs,
                    record = record,
                    tool = tool,
                    nextSeq = { seq++ },
                )
            )
        }
    }
    source.forEachIndexed { index, block ->
        val isTailStreaming = streaming && index == lastIndex
        when (block) {
            is MessageBlock.Reasoning -> {
                result.add(
                    StructuredBlock.Thinking(
                        id = "$id:reasoning:$seq",
                        sequence = seq++,
                        timestampMs = updatedAtMs,
                        status = if (isTailStreaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                        text = block.text,
                        isStreaming = isTailStreaming,
                    )
                )
            }
            is MessageBlock.Text -> {
                val hasLaterTool = source.subList(index + 1, source.size).any { it is MessageBlock.ToolCall }
                result.add(
                    StructuredBlock.Text(
                        id = "$id:text:$seq",
                        sequence = seq++,
                        timestampMs = updatedAtMs,
                        status = if (isTailStreaming) ExecutionState.RUNNING else ExecutionState.SUCCESS,
                        markdown = block.text,
                        isIntermediate = commentary || (hasLaterTool && !partialAnswer),
                        isFinal = !streaming && !isReplyFragment && !commentary && !partialAnswer && !hasLaterTool && index == lastIndex,
                        isStreaming = isTailStreaming,
                    )
                )
            }
            is MessageBlock.ToolCall -> {
                val tool = toolsById[block.toolId] ?: return@forEachIndexed
                seenToolIds.add(tool.id)
                appendToolBlocks(tool)
            }
        }
    }
    for (tool in mappedToolCalls) {
        if (tool.id !in seenToolIds) {
            appendToolBlocks(tool)
        }
    }
    return result
}

/** Restore the actual ACP identity from a focused native receipt, not from
 * a selected agent preference. A cold catalog may initially know only "acp". */
internal fun Conversation.withConfirmedAcpIdentity(key: SessionKey, nativeExt: JsonElement): Conversation {
    if (key.provider != ProviderId.ACP || toProviderId() != ProviderId.ACP || id != key.conversationId) return this
    val ext = nativeExt as? JsonObject ?: return this
    val confirmed = ext.str("acpProvider") ?: ext.str("providerId") ?: return this
    val name = ext.str("acpProviderName") ?: ext.str("providerName")
    return copy(
        acpProvider = confirmed,
        acpProviderName = name ?: acpProviderName.takeIf { acpProvider == confirmed },
    )
}

fun SessionSummary.toConversation(): Conversation {
    val ext = nativeExt.objOrNull()
    val runPhase = phase.toAgentRunPhase()
    val isAgy = key.provider == ProviderId.AGY
    val cloudProject = if (isAgy) nativeExt.agyCloudProjectId() else null
    val pendingApprovals = maxOf(
        pendingApprovalCount,
        ext?.int("pendingApprovalCount") ?: 0,
        if (isAgy) ext?.int("waitingStepCount") ?: 0 else 0,
        0,
    )
    val awaitingApproval = runPhase == AgentRunPhase.WAITING_APPROVAL || pendingApprovals > 0
    val waitingStepCount = when {
        pendingApprovals > 0 -> pendingApprovals
        awaitingApproval -> 1
        else -> 0
    }
    val isAcp = key.provider == ProviderId.ACP
    return Conversation(
        id = key.conversationId,
        title = title.ifBlank { "Conversation" },
        sessionId = key.conversationId,
        workingDirectory = if (cloudProject != null) null else cwd,
        workspaceUri = if (cloudProject != null || ext?.bool("cloud") == true) "" else
            ext?.str("workspaceUri")?.takeIf { it.isNotBlank() } ?: RustPublicServices.workspaceIdentityUri(cwd.orEmpty()),
        summary = ext?.str("preview")?.takeIf { it.isNotBlank() },
        cloudProjectId = cloudProject,
        createdAt = ext?.long("createdAtMs")?.takeIf { it > 0L } ?: updatedAtMs,
        updatedAt = updatedAtMs,
        isRunning = runPhase.isActive,
        notFullyIdle = isAgy && ext?.bool("notFullyIdle") == true,
        runStatus = if (isAgy) ext?.str("runStatus") ?: "CASCADE_RUN_STATUS_IDLE" else "CASCADE_RUN_STATUS_IDLE",
        stepCount = if (isAgy) (ext?.int("stepCount") ?: 0).coerceAtLeast(0) else 0,
        pinned = ext?.bool("pinned") == true,
        hasUnread = isAgy && ext?.bool("markedAsUnread") == true,
        awaitingApproval = awaitingApproval,
        waitingStepCount = waitingStepCount,
        agent = key.provider.toAgentKind(),
        archived = ext?.bool("archived") ?: canonicalMeta.archived,
        parentConversationId = when (key.provider) {
            ProviderId.OPENCODE -> ext?.str("parentID") ?: ext?.str("parentConversationId")
            else -> ext?.str("parentConversationId")
        }?.takeUnless { it == key.conversationId },
        subagentRole = ext?.str("subagentRole"),
        hideFromConversationList = ext?.bool("hideFromConversationList") == true,
        runPhase = runPhase,
        runSummary = ext?.str("runSummary"),
        acpProvider = if (isAcp) ext?.str("acpProvider") ?: ext?.str("providerId") ?: "acp" else null,
        acpProviderName = if (isAcp) ext?.str("acpProviderName") ?: ext?.str("providerName") else null,
    )
}

fun ConfigOption.toAgentControl(): AgentControl {
    val primitiveValue = value as? JsonPrimitive
    val isBooleanControl = controlType.equals("boolean", ignoreCase = true) ||
        (controlType.isNullOrBlank() && primitiveValue != null && !primitiveValue.isString && primitiveValue.booleanOrNull != null)
    val selected = primitiveValue?.contentOrNull
    val flattenedChoices = choices.flatMap { elem ->
        val obj = elem as? JsonObject
        val grouped = obj?.get("options") as? JsonArray
        if (grouped == null) {
            listOf(elem to null)
        } else {
            val groupName = obj.str("name")
            grouped.map { child -> child to groupName }
        }
    }
    val mappedChoices = flattenedChoices.mapNotNull { (elem, inheritedGroup) ->
        when (elem) {
            is JsonPrimitive -> elem.contentOrNull?.let { AgentControlChoice(id = it, label = it, groupLabel = inheritedGroup) }
            is JsonObject -> {
                val cid = elem.str("id") ?: elem.str("value") ?: return@mapNotNull null
                val clabel = elem.str("label") ?: elem.str("name") ?: cid
                AgentControlChoice(
                    id = cid,
                    label = clabel,
                    description = elem.str("description").orEmpty(),
                    argumentHint = elem.str("argumentHint").orEmpty(),
                    permissionKind = elem.str("permissionKind"),
                    groupLabel = elem.str("groupLabel") ?: inheritedGroup,
                    approvalKind = elem.str("approvalKind"),
                    speedBase = elem.str("speedBase"),
                    modelVariant = if (category == "model") elem.str("catalogKey")?.let { key ->
                        val native = elem["native"] as? JsonObject
                        AiModel(id = cid, displayName = clabel, key = key,
                            baseName = native?.str("baseName").orEmpty(), tier = native?.str("tier"))
                    } else null,
                )
            }
            else -> null
        }
    }.ifEmpty {
        if (isBooleanControl) {
            listOf(
                AgentControlChoice(id = "false", label = "Off"),
                AgentControlChoice(id = "true", label = "On"),
            )
        } else {
            emptyList()
        }
    }
    return AgentControl(
        id = id,
        label = label.ifBlank { id },
        selectedId = if(value==JsonNull){flattenedChoices.firstNotNullOfOrNull{(entry,_)->
            val choice=entry as? JsonObject
            choice?.takeIf{(it["nativeSelected"] as? JsonPrimitive)?.booleanOrNull==true&&it["value"]==JsonNull}?.str("id")
        }}else mappedChoices.firstOrNull{nativeComposerChoiceValue(it.id)==value}?.id
            ?: selected?.let { key -> mappedChoices.singleOrNull { it.modelVariant?.key == key }?.id ?: key },
        choices = mappedChoices,
        category = category.takeIf { it.isNotBlank() },
        type = if (isBooleanControl && !id.equals("planningMode", ignoreCase = true)) {
            AgentControlType.TOGGLE
        } else {
            AgentControlType.SELECT
        },
        description = description.orEmpty(),
    )
}

fun ApprovalItem.toAgentApproval(): AgentApproval {
    val payloadObj = payload.objOrNull()
    val resolvedPreview = preview?.takeIf { it.isNotBlank() }
        ?: payloadObj?.str("command")
        ?: payloadObj?.str("description")
        ?: payloadObj?.str("preview")
        ?: payloadObj?.str("reason")
    val typedChoices = options.mapNotNull { opt ->
        val cid = opt.id.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        AgentControlChoice(
            id = cid,
            label = opt.label.trim().ifEmpty { cid },
            approvalKind = opt.kind?.takeIf { it.isNotBlank() },
        )
    }
    val mappedChoices = typedChoices.ifEmpty {
        val rawOptions = (payloadObj?.get("options") as? JsonArray).orEmpty()
        rawOptions.mapNotNull { elem ->
            val obj = elem.objOrNull() ?: return@mapNotNull null
            val cid = obj.str("id") ?: obj.str("optionId") ?: return@mapNotNull null
            val clabel = obj.str("label") ?: obj.str("name") ?: cid
            AgentControlChoice(
                id = cid,
                label = clabel,
                approvalKind = obj.str("kind"),
            )
        }
    }.ifEmpty {
        listOf(
            AgentControlChoice(id = "allow", label = "Allow"),
            AgentControlChoice(id = "deny", label = "Deny"),
        )
    }
    fun decisionPrefix(value: String): String = value.trim().lowercase().split('_', '-', ' ', limit = 2).first()
    fun rejects(value: String): Boolean = when (decisionPrefix(value)) {
        "deny", "reject", "decline", "cancel" -> true
        else -> false
    }
    val denyId = mappedChoices.firstOrNull {
        val kind = it.approvalKind?.takeIf(String::isNotBlank)
        when {
            kind != null -> rejects(kind)
            decisionPrefix(it.id) in setOf("allow", "accept", "approve") -> false
            else -> rejects(it.id) || rejects(it.label)
        }
    }?.id
    return AgentApproval(
        id = requestId,
        title = title.ifBlank { kind },
        preview = resolvedPreview,
        choices = mappedChoices,
        denyId = denyId,
    )
}

fun SessionSnapshot.mcpToolProgress(): Map<String, McpToolProgress> {
    canonicalMeta.mcpToolProgress?.let { projected ->
        return projected.associate { row ->
            row.itemId to McpToolProgress(itemId = row.itemId, message = row.message, turnId = row.turnId)
        }
    }
    val progressObj = nativeExt.objOrNull()?.get("mcpToolProgress")?.objOrNull() ?: return emptyMap()
    return buildMap {
        for ((entryKey, raw) in progressObj) {
            val obj = raw.objOrNull() ?: continue
            val message = obj.str("message") ?: continue
            val itemId = obj.str("itemId") ?: entryKey
            put(itemId, McpToolProgress(itemId = itemId, message = message, turnId = obj.str("turnId")))
        }
    }
}

fun SessionSnapshot.openCodeLastErrorCode(): Int? {
    if (key.provider != ProviderId.OPENCODE) return null
    canonicalMeta.providerPresentation?.let { return it.lastErrorCode }
    return nativeExt.objOrNull()?.int("lastErrorCode")
}

fun SessionSnapshot.openCodeQuotaExhausted(): Boolean {
    if (key.provider != ProviderId.OPENCODE) return false
    canonicalMeta.providerPresentation?.let { return it.quotaExhausted }
    return nativeExt.objOrNull()?.bool("quotaExhausted") == true ||
        openCodeLastErrorCode() == AgclioSessionClient.ERR_QUOTA_EXHAUSTED
}

fun SessionSnapshot.acpSessionTitle(): String? =
    canonicalMeta.title?.trim()?.takeIf { it.isNotEmpty() }
        ?: nativeExt.objOrNull()?.str("title")?.trim()?.takeIf { it.isNotEmpty() }

fun SessionSnapshot.acpSessionNotice(): String? {
    if (key.provider != ProviderId.ACP) return null
    canonicalMeta.providerPresentation?.let { return it.sessionNotice }
    val raw = nativeExt.objOrNull()?.get("lastNotice") ?: return null
    return when (raw) {
        is JsonPrimitive -> raw.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        is JsonObject -> raw.str("message") ?: raw.str("text") ?: raw.str("title")
        else -> null
    }
}

fun SessionSnapshot.openCodeShellActive(): Boolean =
    key.provider == ProviderId.OPENCODE &&
        (canonicalMeta.providerPresentation?.shellActive ?: (nativeExt.objOrNull()?.bool("shellActive") == true))

fun SessionSnapshot.openCodeRevertStaged(): Boolean =
    key.provider == ProviderId.OPENCODE &&
        (canonicalMeta.providerPresentation?.revertStaged ?: (nativeExt.objOrNull()?.bool("revertStaged") == true))

fun SessionSnapshot.claudeActiveHookNotice(): String? {
    if (key.provider != ProviderId.CLAUDE) return null
    canonicalMeta.providerPresentation?.let { return it.activeHookNotice }
    val hook = nativeExt.objOrNull()?.get("lastHookEvent")?.objOrNull() ?: return null
    val subtype = hook.str("subtype") ?: return null
    if (subtype != "hook_started" && subtype != "hook_progress") return null
    return hook.str("hookName") ?: hook.str("hookEvent")
}

fun SessionSnapshot.acpPromptSuggestions(): List<String> {
    if (key.provider != ProviderId.ACP) return emptyList()
    canonicalMeta.providerPresentation?.let { return it.promptSuggestions }
    val arr = nativeExt.objOrNull()?.get("promptSuggestions") as? JsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        when (el) {
            is JsonPrimitive -> el.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            is JsonObject -> (el.str("prompt") ?: el.str("text") ?: el.str("label"))?.trim()?.takeIf { it.isNotEmpty() }
            else -> null
        }
    }.distinct().take(4)
}

/** AGY distinguishes a finished foreground turn from an entirely idle session. */
fun SessionSnapshot.agyHasBackgroundActivity(): Boolean =
    key.provider == ProviderId.AGY && runState.phase == RunPhase.IDLE &&
        (canonicalMeta.providerPresentation?.backgroundActivity ?: (nativeExt.objOrNull()?.bool("fullyIdle") == false))

fun SessionSnapshot.isCompacting(): Boolean {
    if (canonicalMeta.compacting) return true
    val ext = nativeExt.objOrNull() ?: return false
    if ((ext["compacting"] as? JsonPrimitive)?.booleanOrNull == true) return true
    if (key.provider == ProviderId.ACP) {
        val status = ext["compaction"]?.objOrNull()?.str("status")?.lowercase()
        if (status == "started" || status == "in_progress" || status == "running" || status == "compacting") {
            return true
        }
    }
    return false
}

/** Existing Rust terminal receipt, checked against the same native owner; it may precede idle. */
internal fun SessionSnapshot.nativeTerminalReceipt(): com.agclio.domain.model.AgentNativeTerminalReceipt? {
    val ext = nativeExt.objOrNull() ?: return null
    val receipt = ext["teamTurnReceipt"]?.objOrNull() ?: return null
    val turn = receipt.str("turnId")?.takeIf(String::isNotBlank) ?: return null
    val phase = when (receipt.str("status")) {
        "COMPLETED" -> AgentRunPhase.COMPLETED
        "FAILED" -> AgentRunPhase.FAILED
        "CANCELLED" -> AgentRunPhase.CANCELED
        else -> return null
    }
    // Numeric Hub/CLI generations and string transport generations share the same wire identity.
    fun value(obj: JsonObject?, name: String): String? = (obj?.get(name) as? JsonPrimitive)?.contentOrNull
    val runtime = value(receipt, "runtimeId")
    val generation = value(receipt, "generation")
    val execution = value(receipt, "executionId")
    fun sameOwner(owner: JsonObject?) = owner != null && runtime != null && generation != null &&
        runtime == value(owner, "runtimeId") && generation == value(owner, "generation")
    val owned = when (key.provider) {
        ProviderId.AGY -> sameOwner(ext["agyHub"]?.objOrNull())
        ProviderId.CODEX -> sameOwner(ext["codexOwner"]?.objOrNull())
        ProviderId.CLAUDE -> sameOwner(ext["claudeOwner"]?.objOrNull())
        ProviderId.DSH -> {
            val owner = ext["dshOwner"]?.objOrNull()
            generation != null && generation == value(owner, "generation") &&
                ((value(owner, "kind") == "hosted" && runtime != null && runtime == value(owner, "runtimeId")) ||
                    (value(owner, "kind") == "direct" && runtime == null))
        }
        ProviderId.OPENCODE -> runtime != null && generation != null &&
            runtime == value(ext, "openCodeRuntimeId") &&
            generation == value(ext["openCodeTerminal"]?.objOrNull(), "generation") &&
            turn == value(ext["openCodeTerminal"]?.objOrNull(), "executionId")
        ProviderId.ACP -> runtime != null && execution != null &&
            runtime == value(ext, "runtimeId") && execution == value(ext, "executionId")
        ProviderId.PASEO -> false
    }
    if (!owned) return null
    return com.agclio.domain.model.AgentNativeTerminalReceipt(
        listOf(runtime.orEmpty(), generation.orEmpty(), execution.orEmpty(), turn).joinToString("|") { "${it.length}:$it" },
        turn, phase,
    )
}

fun SessionSnapshot.toAgentRunSnapshot(): AgentRunSnapshot {
    val rawPhase = runState.phase.toAgentRunPhase()
    val projected = canonicalMeta.runProjection
    val phase: AgentRunPhase
    val foregroundActive: Boolean
    val allTasksIdle: Boolean
    val pendingApprovalCount: Int
    val pendingInputCount: Int?
    val attentionRequestIds: List<String>
    if (projected != null) {
        phase = runCatching { AgentRunPhase.valueOf(projected.phase) }.getOrDefault(rawPhase)
        foregroundActive = projected.foregroundActive
        allTasksIdle = projected.allTasksIdle
        pendingApprovalCount = projected.pendingApprovalCount
        pendingInputCount = projected.pendingInputCount
        attentionRequestIds = projected.attentionRequestIds
    } else {
        val dshBlockingQuestions = if (key.provider == ProviderId.DSH) pendingApprovals.count { it.kind == "dsh_question" || it.kind == "dsh_plan_review" } else 0
        phase = if (key.provider == ProviderId.DSH && runState.phase == RunPhase.WAITING_APPROVAL &&
            pendingApprovals.isNotEmpty() && dshBlockingQuestions == pendingApprovals.size) AgentRunPhase.WAITING_INPUT
        else if (runState.phase != RunPhase.CANCELLING && isCompacting() && (rawPhase == AgentRunPhase.GENERATING || rawPhase == AgentRunPhase.WAITING_MODEL)) {
            AgentRunPhase.COMPACTING
        } else if (agyHasBackgroundActivity()) AgentRunPhase.GENERATING else {
            rawPhase
        }
        foregroundActive = rawPhase.isActive
        allTasksIdle = !phase.isActive
        pendingApprovalCount = pendingApprovals.size - dshBlockingQuestions
        pendingInputCount = dshBlockingQuestions.takeIf { key.provider == ProviderId.DSH }
        attentionRequestIds = pendingApprovals.filter { it.blocksComposer() && it.requestId.isNotBlank() }
            .map(::approvalAlertIdentity).distinct()
    }
    val effectiveTurnId = runState.activeTurnId
    return AgentRunSnapshot(
        conversationId = key.conversationId,
        agent = key.provider.toAgentKind(),
        displayName = key.provider.wire,
        phase = phase,
        label = runState.statusText ?: if (runState.phase == RunPhase.CANCELLING) "正在取消..." else phase.defaultLabel(),
        updatedAtMs = updatedAtMs,
        notice = runState.error,
        foregroundActive = foregroundActive,
        allTasksIdle = allTasksIdle,
        pendingApprovalCount = pendingApprovalCount,
        pendingInputCount = pendingInputCount,
        turnId = effectiveTurnId,
        terminalConfirmed = false,
        nativeTerminalReceipt = nativeTerminalReceipt(),
        attentionRequestIds = attentionRequestIds,
        isCanceling = runState.phase == RunPhase.CANCELLING,
    )
}

fun SessionSnapshot.toContextWindowState(
    fallbackModelId: String = "",
    fallbackMaxTokens: Int? = null,
): ContextWindowState = projectContextWindowState(fallbackModelId, fallbackMaxTokens)

fun SessionSnapshot.toSessionUsageSummary(fallbackModelId: String = ""): SessionUsageSummary =
    projectSessionUsageSummary(fallbackModelId)

internal fun SessionSnapshot.projectChatMessages(): List<ChatMessage> {
    val agyApprovals = if (key.provider == ProviderId.AGY) pendingApprovals.associateBy(ApprovalItem::requestId) else null
    val agyCloudPresentation = hasAgyCloudPresentation()
    val projected = messages.map { it.toChatMessage(key.conversationId, agyApprovals, key.provider, agyCloudPresentation) }
    return finalizeChatMessageRows(projected)
}

/** Keep provider-specific whole-transcript semantics identical for full and incremental projection. */
internal fun SessionSnapshot.finalizeChatMessageRows(projected: List<ChatMessage>): List<ChatMessage> =
    if (key.provider == ProviderId.CODEX) codexReplyFooters(projected)
    else foldClaudeSubagentMessages(messages, projected, key.provider)
