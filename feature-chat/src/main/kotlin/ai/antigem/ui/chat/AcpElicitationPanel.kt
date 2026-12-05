package ai.antigem.ui.chat

import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AcpElicitationForm
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import ai.antigem.ui.components.AgentRequestFrame
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*

@Composable
internal fun AcpElicitationPanel(
    request: AcpChatBackend.Elicitation,
    attributedSessionId: String? = null,
    onAnswer: (String, JsonObject?) -> Boolean,
) {
    val url = request.urlRequest
    val attribution = listOfNotNull(request.agentName.takeIf { it.isNotBlank() },
        attributedSessionId?.let { "原生会话 $it" }).joinToString(" · ")
    if (url == null) {
        request.form?.let {
            NativeElicitationFormPanel(request.id, it, attribution = attribution, onAnswer = onAnswer)
        }
        return
    }
    var submitted by remember(request.id) { mutableStateOf(false) }
    fun answer(action: String) {
        if (!submitted && onAnswer(action, null)) submitted = true
    }
    AgentRequestFrame(
        title = "外部网页授权",
        subtitle = attribution,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        icon = DsRoundedIcons.Help,
        actions = {
            DsActionPair(
                secondaryLabel = "拒绝",
                primaryLabel = "同意并打开",
                onSecondary = { answer("decline") },
                onPrimary = { answer("accept") },
                primaryEnabled = !submitted,
                secondaryEnabled = !submitted,
            )
            DsButton(text = "取消", onClick = { answer("cancel") }, enabled = !submitted,
                kind = DsButtonKind.TEXT, modifier = Modifier.align(Alignment.End))
        }
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(url.message, style = MaterialTheme.typography.bodyMedium)
            Text(url.host, style = MaterialTheme.typography.titleSmall)
            Text(url.url, style = MaterialTheme.typography.bodySmall)
            if (url.warning) Text("请仔细核对域名及连接安全性。", color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
            Text("授权在外部浏览器完成，打开网页不代表授权成功。", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Render standard MCP/ACP form fields without changing the native response contract. */
@Composable
internal fun NativeElicitationFormPanel(
    requestId: String,
    form: AcpElicitationForm,
    attribution: String? = null,
    submissionPending: Boolean? = null,
    nativeCancelOnly: Boolean = false,
    onAnswer: (String, JsonObject?) -> Boolean,
) {
    val fields = form.fields
    val values = remember(requestId, form) {
        mutableStateMapOf<String, JsonElement>().apply {
            fields.forEach { field -> field.default?.let { put(field.id, it) } }
        }
    }
    val textStates = remember(requestId, form) { mutableStateMapOf<String, String>() }
    var localSubmitted by remember(requestId, form) { mutableStateOf(false) }
    val submitted = submissionPending ?: localSubmitted
    val content = form.activeContent(values.toMap())
    val valid = form.accepts(content) && fields.all { field ->
        !field.active(content) || if (field.custom && field.type == "array")
            textStates[field.id].isNullOrEmpty()
        else !textStates.containsKey(field.id) || textStates[field.id].isNullOrEmpty() || values.containsKey(field.id)
    }
    fun answer(action: String) {
        if (!submitted && onAnswer(action, if (action == "accept") content else null) && submissionPending == null)
            localSubmitted = true
    }
    AgentRequestFrame(
        title = form.title?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.choice_questionnaire_card_request_title),
        subtitle = listOfNotNull(attribution, form.message, form.description)
            .filter { it.isNotBlank() }.distinct().joinToString("\n"),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        icon = DsRoundedIcons.Help,
        actions = {
            DsActionPair(
                secondaryLabel = if (nativeCancelOnly) "取消" else "拒绝",
                primaryLabel = "提交",
                onSecondary = { answer(if (nativeCancelOnly) "cancel" else "decline") },
                onPrimary = { answer("accept") },
                primaryEnabled = valid && !submitted,
                secondaryEnabled = !submitted
            )
            if (!nativeCancelOnly) DsButton(text = "取消", onClick = { answer("cancel") }, enabled = !submitted, kind = DsButtonKind.TEXT,
                modifier = Modifier.align(Alignment.End))
        }
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("请勿在表单中填写密码、密钥或其他登录凭据。",
                style = MaterialTheme.typography.bodySmall)
            fields.filter { !it.hidden && it.active(content) }.forEach { field ->
                key(field.id) {
                    Text(field.title + if (field.required) " *" else "", style = MaterialTheme.typography.titleSmall)
                    field.description?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    if (field.type == "external") {
                        val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
                        val url = field.externalUrl
                        if (url != null && runCatching { java.net.URI(url).scheme?.lowercase() in setOf("http", "https") }.getOrDefault(false)) {
                            DsButton(text = "打开链接", enabled = !submitted, kind = DsButtonKind.TEXT,
                                onClick = { runCatching { uriHandler.openUri(url) } })
                        }
                        val checked = values[field.id] == JsonPrimitive(true)
                        ai.antigem.ui.agents.QuestionOptionCard("已完成外部操作", null, checked, false, enabled = !submitted) {
                            if (checked) values.remove(field.id) else values[field.id] = JsonPrimitive(true)
                        }
                    } else if (field.type == "array" || field.choices.isNotEmpty()) {
                        val selected = when (val v = values[field.id]) {
                            is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
                            is JsonPrimitive -> setOf(v.content)
                            else -> emptySet()
                        }
                        val multiple = field.type == "array"
                        Column(if (multiple) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().selectableGroup(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            field.choices.forEach { choice ->
                                val checked = choice.value in selected
                                ai.antigem.ui.agents.QuestionOptionCard(choice.title, choice.description,
                                    checked, multiple, enabled = !submitted) {
                                    if (multiple) {
                                        val next = if (checked) selected - choice.value else selected + choice.value
                                        val ordered = if (field.custom) next.toList()
                                            else field.choices.filter { it.value in next }.map { it.value }
                                        values[field.id] = JsonArray(ordered.map { JsonPrimitive(it) })
                                    } else values[field.id] = JsonPrimitive(choice.value)
                                }
                            }
                            if (field.custom) {
                                val extra = selected.filter { value -> field.choices.none { it.value == value } }
                                if (multiple) extra.forEach { value ->
                                    ai.antigem.ui.agents.QuestionOptionCard(value, null, true, true, enabled = !submitted) {
                                        values[field.id] = JsonArray((selected - value).map { JsonPrimitive(it) })
                                    }
                                }
                                val raw = if (multiple) textStates[field.id].orEmpty() else extra.firstOrNull().orEmpty()
                                DsTextField(value = raw, enabled = !submitted, placeholder = field.placeholder ?: "自定义",
                                    onValueChange = { next ->
                                        if (multiple) textStates[field.id] = next
                                        else if (next.isEmpty()) values.remove(field.id) else values[field.id] = JsonPrimitive(next)
                                    })
                                if (multiple) DsButton(text = "添加", enabled = !submitted && raw.isNotBlank(),
                                    kind = DsButtonKind.TEXT, onClick = {
                                        values[field.id] = JsonArray((selected + raw).map { JsonPrimitive(it) })
                                        textStates.remove(field.id)
                                    })
                            }
                        }
                    } else if (field.type == "boolean") {
                        Column(Modifier.fillMaxWidth().selectableGroup(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(true, false).forEach { choice ->
                                val selected = values[field.id] == JsonPrimitive(choice)
                                ai.antigem.ui.agents.QuestionOptionCard(if (choice) "是" else "否",
                                    null, selected, false, enabled = !submitted) {
                                    values[field.id] = JsonPrimitive(choice)
                                }
                            }
                        }
                    } else {
                        val raw = textStates[field.id] ?: (values[field.id] as? JsonPrimitive)?.content.orEmpty()
                        DsTextField(value = raw, enabled = !submitted, placeholder = field.placeholder ?: field.title,
                            isError = raw.isNotEmpty() && values[field.id]?.let(field::accepts) != true,
                            onValueChange = { next ->
                                textStates[field.id] = next
                                val value = when (field.type) {
                                    "integer" -> next.toLongOrNull()?.let { JsonPrimitive(it) }
                                    "number" -> next.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) }
                                    else -> JsonPrimitive(next)
                                }
                                if (value != null && field.accepts(value)) values[field.id] = value
                                else values.remove(field.id)
                            })
                    }
                    if (!field.required && (values.containsKey(field.id) || textStates.containsKey(field.id))) {
                        DsButton(text = "不填写", enabled = !submitted, kind = DsButtonKind.TEXT,
                            onClick = { values.remove(field.id); textStates.remove(field.id) })
                    }
                }
            }
        }
    }
}
