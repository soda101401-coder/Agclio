package com.agclio.ui.chat

import com.agclio.core.resources.R
import com.agclio.data.agent.AgentApproval
import com.agclio.data.agent.acp.AcpElicitationForm
import com.agclio.data.agent.acp.AcpUrlElicitation
import com.agclio.data.remote.dto.AskQuestionResponseItemDto
import com.agclio.data.session.ApprovalItem as RustApprovalItem
import com.agclio.data.session.toAgentApproval
import com.agclio.domain.model.AgentKind
import com.agclio.domain.model.ChoiceOption
import com.agclio.domain.model.ChoiceQuestion
import com.agclio.domain.model.ChoiceQuestionnaire
import com.agclio.theme.AgclioDesign
import com.agclio.theme.chatContentColors
import com.agclio.ui.agents.AgentApprovalPanel
import com.agclio.ui.agents.AgentQuestionPanel
import com.agclio.ui.agents.ApprovalItem as UiApprovalItem
import com.agclio.ui.components.AgentRequestFrame
import com.agclio.ui.designsystem.DsActionPair
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsExpandableContent
import com.agclio.ui.designsystem.DsIconButton
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsStatusPill
import com.agclio.ui.designsystem.DsStatusTone
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.URI

/**
 * Provider-agnostic interactive chat requests projected from Rust `/api/v2/...` pending approvals.
 * Modeled on T3 Code (`UserInputQuestion`), Zed (`Elicitation` + `WaitingForConfirmation`),
 * and Vibe Kanban (`PendingApproval`), with zero per-provider branching.
 */
sealed interface UnifiedChatRequest {
    val requestId: String
    val raw: RustApprovalItem
    val title: String

    data class Unsupported(override val requestId:String,override val raw:RustApprovalItem,override val title:String) : UnifiedChatRequest

    data class Approval(
        override val requestId: String,
        override val raw: RustApprovalItem,
        override val title: String,
        val approval: AgentApproval,
    ) : UnifiedChatRequest

    data class Question(
        override val requestId: String,
        override val raw: RustApprovalItem,
        override val title: String,
        val questionnaire: ChoiceQuestionnaire,
        val dismissLabel: String? = null,
    ) : UnifiedChatRequest

    data class ElicitationForm(
        override val requestId: String,
        override val raw: RustApprovalItem,
        override val title: String,
        val form: AcpElicitationForm,
        val attribution: String? = null,
    ) : UnifiedChatRequest

    data class ElicitationUrl(
        override val requestId: String,
        override val raw: RustApprovalItem,
        override val title: String,
        val url: String,
        val host: String,
        val message: String,
        val warning: Boolean,
        val attribution: String? = null,
    ) : UnifiedChatRequest
}

object UnifiedChatRequestMapper {

    private val QUESTION_KINDS = setOf(
        "question",
        "user_input",
        "user_input_request",
        "ask_user",
        "ask_user_question",
        "input_request",
        "clarification",
    )

    fun classify(item: RustApprovalItem): UnifiedChatRequest {
        val kind = item.kind.trim().lowercase()
        val payloadObj = item.payload as? JsonObject
        val presentation = payloadObj?.get("presentation") as? JsonObject
        val nativeAgyQuestion = (payloadObj?.get("requestedInteraction") as? JsonObject)?.get("askQuestion") as? JsonObject
        val paramsObj = presentation ?: nativeAgyQuestion ?: (payloadObj?.get("params") as? JsonObject) ?: payloadObj
        if(presentation?.str("kind")=="unsupported")return UnifiedChatRequest.Unsupported(item.requestId,item,item.title)
        val attribution = paramsObj?.str("serverName")
            ?: paramsObj?.str("source")
            ?: payloadObj?.str("serverName")
            ?: payloadObj?.str("source")

        // 1. URL Elicitation (Zed / MCP out-of-band URL flow)
        if (paramsObj != null && (isUrlElicitationKind(kind) || paramsObj.str("mode") == "url")) {
            parseUrlElicitation(item, paramsObj, attribution)?.let { return it }
        }

        if(paramsObj?.str("mode")=="nativeForm"){
            val fields=(paramsObj["fields"] as? JsonArray)?.mapNotNull{it as? JsonObject}.orEmpty()
            val form=AcpElicitationForm.fromOpenCode(item.title,fields)
            return if(form==null)UnifiedChatRequest.Unsupported(item.requestId,item,item.title)else UnifiedChatRequest.ElicitationForm(item.requestId,item,item.title,form,attribution)
        }
        // 2. Form Elicitation (Zed / MCP JSON Schema form)
        if (paramsObj != null && (isFormElicitationKind(kind) || paramsObj.containsKey("requestedSchema"))) {
            val formParams=if(paramsObj["mode"]==null&&paramsObj["requestedSchema"] is JsonObject)JsonObject(paramsObj+("mode" to JsonPrimitive("form")))else paramsObj
            AcpElicitationForm.parse(formParams)?.let { form ->
                return UnifiedChatRequest.ElicitationForm(
                    requestId = item.requestId,
                    raw = item,
                    title = form.title?.takeIf { it.isNotBlank() } ?: item.title.ifBlank { item.kind },
                    form = form,
                    attribution = attribution,
                )
            }
        }

        // 3. Structured User Question (T3 Code UserInputQuestion / AskUserQuestion)
        if (paramsObj != null && (isQuestionKind(kind) || paramsObj.str("kind")=="question" || paramsObj["questions"] is JsonArray)) {
            parseQuestionnaire(item, paramsObj)?.let { questionnaire ->
                return UnifiedChatRequest.Question(
                    requestId = item.requestId,
                    raw = item,
                    title = questionnaire.title,
                    questionnaire = questionnaire,
                    dismissLabel = paramsObj.str("dismissLabel"),
                )
            }
        }

        if (isQuestionKind(kind) || isUrlElicitationKind(kind) || isFormElicitationKind(kind) || paramsObj?.str("kind") == "question") {
            return UnifiedChatRequest.Unsupported(item.requestId, item, item.title)
        }
        // 4. Default: Standard permission / tool approval
        val approval = item.toAgentApproval()
        return UnifiedChatRequest.Approval(
            requestId = item.requestId,
            raw = item,
            title = approval.title,
            approval = approval,
        )
    }

    private val URL_ELICITATION_KINDS = setOf(
        "url_elicitation",
        "elicitation_url",
        "url-elicitation",
        "elicitation/url",
    )

    private val FORM_ELICITATION_KINDS = setOf(
        "form_elicitation",
        "elicitation_form",
        "form-elicitation",
        "elicitation/form",
    )

    private fun isUrlElicitationKind(kind: String): Boolean =
        kind in URL_ELICITATION_KINDS || kind == "elicitation" || kind.contains("elicitation")

    private fun isFormElicitationKind(kind: String): Boolean =
        kind in FORM_ELICITATION_KINDS || kind == "elicitation" || kind.contains("elicitation")

    private fun isQuestionKind(kind: String): Boolean =
        kind in QUESTION_KINDS || kind.contains("question") || kind.contains("user_input")

    private fun parseUrlElicitation(
        item: RustApprovalItem,
        params: JsonObject,
        attribution: String?,
    ): UnifiedChatRequest.ElicitationUrl? {
        AcpUrlElicitation.parse(params)?.let { parsed ->
            return UnifiedChatRequest.ElicitationUrl(
                requestId = item.requestId,
                raw = item,
                title = item.title.ifBlank { parsed.host },
                url = parsed.url,
                host = parsed.host,
                message = parsed.message,
                warning = parsed.warning,
                attribution = attribution,
            )
        }
        val url = params.str("url") ?: return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        if (scheme !in setOf("http", "https") || uri.rawUserInfo != null || uri.port !in -1..65535) {
            return null
        }
        val warning = scheme == "http" || host.split('.').any { it.startsWith("xn--", ignoreCase = true) }
        val message = params.str("message") ?: item.preview?.takeIf { it.isNotBlank() } ?: item.title
        return UnifiedChatRequest.ElicitationUrl(
            requestId = item.requestId,
            raw = item,
            title = item.title.ifBlank { host },
            url = url,
            host = host,
            message = message,
            warning = warning,
            attribution = attribution,
        )
    }

    private fun parseQuestionnaire(item: RustApprovalItem, params: JsonObject): ChoiceQuestionnaire? {
        val rawQuestions = params["questions"] as? JsonArray ?: return null
        val questions = rawQuestions.mapIndexedNotNull { index, elem ->
            val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
            val prompt = obj.str("question")
                ?: obj.str("prompt")
                ?: obj.str("text")
                ?: obj.str("header")
                ?: return@mapIndexedNotNull null
            val id = obj.str("id") ?: "q_${index + 1}"
            val header = obj.str("header")
            val desc = obj.str("description") ?: header?.takeUnless { it.equals(prompt, ignoreCase = true) }
            val rawOptions = (obj["options"] as? JsonArray)
                ?: (obj["choices"] as? JsonArray)
                ?: JsonArray(emptyList())
            val options = rawOptions.mapIndexedNotNull { optIdx, optElem ->
                when (optElem) {
                    is JsonPrimitive -> optElem.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
                        ChoiceOption(id = text, label = text)
                    }
                    is JsonObject -> {
                        val label = optElem.str("label")
                            ?: optElem.str("text")
                            ?: optElem.str("name")
                            ?: optElem.str("title")
                            ?: optElem.str("value")
                            ?: optElem.str("id")
                            ?: return@mapIndexedNotNull null
                        val optId = optElem.str("id")
                            ?: optElem.str("value")
                            ?: label.ifBlank { "opt_${optIdx + 1}" }
                        ChoiceOption(
                            id = optId,
                            label = label,
                            description = optElem.str("description"),
                            isCustomInput = optElem.bool("isCustomInput") == true,
                        )
                    }
                    else -> null
                }
            }
            val allowCustom = obj.bool("allowCustomAnswer")
                ?: obj.bool("allowOther")
                ?: obj.bool("isOther")
                ?: true
            val isMultiSelect = obj.bool("multiSelect")
                ?: obj.bool("isMultiSelect")
                ?: obj.bool("multiple")
                ?: false
            val isSecret = obj.bool("isSecret") ?: obj.bool("secret") ?: false
            val allowEmpty = obj.bool("allowEmpty") ?: obj.bool("optional") ?: false
            ChoiceQuestion(
                id = id,
                prompt = prompt,
                description = desc,
                isMultiSelect = isMultiSelect,
                options = options,
                allowCustomAnswer = allowCustom,
                allowEmpty = allowEmpty,
                isSecret = isSecret,
            )
        }
        if (questions.isEmpty()) return null
        return ChoiceQuestionnaire(
            title = params.str("title") ?: item.title.ifBlank { "Clarification" },
            description = params.str("description") ?: item.preview?.takeIf { it.isNotBlank() },
            questions = questions,
            allowCustomNote = params.bool("allowCustomNote") ?: true,
            isBlocking = params.bool("isBlocking") ?: true,
        )
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}

object UnifiedChatRequestPayloads {

    fun approvalResult(choiceId: String, feedback: String? = null): JsonObject = buildJsonObject {
        put("choiceId", choiceId)
        put("decision", choiceId)
        feedback?.trim()?.takeIf { it.isNotEmpty() }?.let {
            put("feedback", it)
            put("message", it)
        }
    }

    fun approvalCancelError(feedback: String? = null): JsonObject = buildJsonObject {
        put("cancelled", true)
        feedback?.trim()?.takeIf { it.isNotEmpty() }?.let { put("feedback", it) }
    }

    fun questionResult(
        questionnaire: ChoiceQuestionnaire,
        responses: List<AskQuestionResponseItemDto>,
    ): JsonObject = buildJsonObject {
        put("answers", buildJsonObject {
            questionnaire.questions.zip(responses).forEach { (question, response) ->
                val values = if (response.skipped == true) emptyList() else response.selectedOptionIds.orEmpty() +
                    listOfNotNull(response.writeInResponse?.trim()?.takeIf { it.isNotEmpty() })
                put(question.id, buildJsonArray { values.forEach { add(JsonPrimitive(it)) } })
            }
        })
        put("responses", buildJsonArray {
            questionnaire.questions.zip(responses).forEach { (question, response) ->
                add(buildJsonObject {
                    put("questionId", question.id)
                    if (response.skipped == true) put("skipped", true)
                    put("selectedOptionIds", buildJsonArray {
                        response.selectedOptionIds.orEmpty().forEach { add(JsonPrimitive(it)) }
                    })
                    response.writeInResponse?.trim()?.takeIf { it.isNotEmpty() }?.let {
                        put("customText", it)
                    }
                })
            }
        })
    }

    fun questionCancelError(): JsonObject = buildJsonObject {
        put("cancelled", true)
    }

    fun elicitationResult(action: String, content: JsonObject? = null): JsonObject = buildJsonObject {
        put("action", action)
        if (action == "accept" && content != null) {
            put("content", content)
        }
    }
}

@Composable
internal fun UnifiedChatRequestContent(
    requests:List<UnifiedChatRequest>,
    submittingIds:Set<String>,
    onRespondQuestion:(UnifiedChatRequest.Question,List<AskQuestionResponseItemDto>?)->Unit,
    onRespondElicitation:(UnifiedChatRequest,String,JsonObject?)->Boolean,
){
    val activeNonApproval=remember(requests){requests.firstOrNull{it !is UnifiedChatRequest.Approval}}
    DsExpandableContent(expanded = activeNonApproval != null) {
        when (val req = activeNonApproval) {
            is UnifiedChatRequest.Question -> {
                AgentQuestionPanel(
                    requestId = req.requestId,
                    questionnaire = req.questionnaire,
                    onSubmit = { responses, _ -> onRespondQuestion(req, responses) },
                    onDismiss = { onRespondQuestion(req, null) },
                    submitting = req.requestId in submittingIds,
                    dismissLabel = req.dismissLabel,
                )
            }
            is UnifiedChatRequest.ElicitationForm -> {
                NativeElicitationFormPanel(
                    requestId = req.requestId,
                    form = req.form,
                    attribution = req.attribution,
                    submissionPending = req.requestId in submittingIds,
                    onAnswer = { action, content -> onRespondElicitation(req, action, content) },
                )
            }
            is UnifiedChatRequest.ElicitationUrl -> {
                UnifiedUrlElicitationCard(
                    request = req,
                    submitting = req.requestId in submittingIds,
                    onAnswer = { action -> onRespondElicitation(req, action, null) },
                )
            }
            is UnifiedChatRequest.Unsupported -> AgentRequestFrame(
                title = req.title.takeUnless { it.isBlank() || it == req.raw.kind }
                    ?: stringResource(R.string.choice_questionnaire_card_request_title),
                subtitle = stringResource(R.string.agclio_chat_native_question_unsupported),
                actions={DsButton(text=stringResource(R.string.accounts_ui_cancel),kind=DsButtonKind.SECONDARY,enabled=req.requestId !in submittingIds,onClick={onRespondElicitation(req,"cancel",null)})},
            ){}
            is UnifiedChatRequest.Approval, null -> Unit
        }
    }
}

@Composable
private fun UnifiedUrlElicitationCard(
    request: UnifiedChatRequest.ElicitationUrl,
    submitting: Boolean,
    onAnswer: (String) -> Boolean,
) {
    val uriHandler = LocalUriHandler.current

    val subtitle = listOfNotNull(request.attribution, request.message)
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.equals(request.title, ignoreCase = true) }
        .distinct()
        .joinToString("\n")
        .takeIf { it.isNotBlank() }

    AgentRequestFrame(
        title = request.title,
        subtitle = subtitle,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
        icon = DsRoundedIcons.Help,
        tone = if (request.warning) DsStatusTone.WARNING else DsStatusTone.NEUTRAL,
        iconColor = chatContentColors().interaction,
        headerTrailing = {
            DsIconButton(
                icon = DsRoundedIcons.Close,
                label = stringResource(R.string.accounts_ui_cancel),
                onClick = { onAnswer("cancel") },
                enabled = !submitting,
            )
        },
        actions = {
            DsActionPair(
                secondaryLabel = stringResource(R.string.agclio_chat_approval_decline),
                primaryLabel = stringResource(R.string.agclio_chat_permission_confirm),
                onSecondary = { onAnswer("decline") },
                onPrimary = { onAnswer("accept") },
                primaryEnabled = !submitting,
                secondaryEnabled = !submitting,
                primaryLoading = submitting,
            )
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm),
        ) {
            DsStatusPill(
                label = request.host,
                tone = if (request.warning) DsStatusTone.WARNING else DsStatusTone.NEUTRAL,
            )
            Text(
                text = request.url,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            DsButton(
                text = stringResource(
                    R.string.agclio_chat_eli_open_url,
                    request.host.ifBlank { request.url },
                ),
                kind = DsButtonKind.SECONDARY,
                enabled = !submitting,
                onClick = {
                    runCatching {
                        uriHandler.openUri(request.url)
                    }
                },
            )
        }
    }
}
