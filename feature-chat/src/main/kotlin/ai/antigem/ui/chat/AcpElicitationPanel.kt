package ai.antigem.ui.chat

import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.ui.components.AgentRequestFrame
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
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
    val fields = request.form.fields
    val values = remember(request.id) {
        mutableStateMapOf<String, JsonElement>().apply {
            fields.forEach { field -> field.default?.let { put(field.id, it) } }
        }
    }
    val textStates = remember(request.id) { mutableStateMapOf<String, String>() }
    var submitted by remember(request.id) { mutableStateOf(false) }
    val content = JsonObject(values.toMap())
    val valid = request.form.accepts(content) && fields.all { field ->
        !textStates.containsKey(field.id) || textStates[field.id].isNullOrEmpty() ||
            values.containsKey(field.id)
    }
    fun answer(action: String) {
        if (!submitted && onAnswer(action, if (action == "accept") content else null)) submitted = true
    }
    AgentRequestFrame(
        title = "AGY 请求补充信息",
        subtitle = attributedSessionId?.let { "原生会话 $it\n${request.form.message}" } ?: request.form.message,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        icon = DsRoundedIcons.Help,
        actions = {
            DsActionPair(
                secondaryLabel = "拒绝",
                primaryLabel = "提交",
                onSecondary = { answer("decline") },
                onPrimary = { answer("accept") },
                primaryEnabled = valid && !submitted,
                secondaryEnabled = !submitted
            )
            DsButton(text = "取消", onClick = { answer("cancel") }, enabled = !submitted, kind = DsButtonKind.TEXT,
                modifier = Modifier.align(Alignment.End))
        }
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("请勿在表单中填写密码、密钥或其他登录凭据。",
                style = MaterialTheme.typography.bodySmall)
            fields.forEach { field ->
                key(field.id) {
                    Text(field.title + if (field.required) " *" else "", style = MaterialTheme.typography.titleSmall)
                    field.description?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    if (field.type == "array" || field.choices.isNotEmpty()) {
                        val selected = when (val v = values[field.id]) {
                            is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
                            is JsonPrimitive -> setOf(v.content)
                            else -> emptySet()
                        }
                        val multiple = field.type == "array"
                        Column(if (multiple) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().selectableGroup()) {
                            field.choices.forEach { choice ->
                                val checked = choice.value in selected
                                val interaction = if (multiple) {
                                    Modifier.toggleable(value = checked, enabled = !submitted, role = Role.Checkbox,
                                        onValueChange = { nextChecked ->
                                            val next = if (nextChecked) selected + choice.value else selected - choice.value
                                            values[field.id] = JsonArray(field.choices.filter { it.value in next }.map { JsonPrimitive(it.value) })
                                        })
                                } else {
                                    Modifier.selectable(selected = checked, enabled = !submitted, role = Role.RadioButton,
                                        onClick = { values[field.id] = JsonPrimitive(choice.value) })
                                }
                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(interaction).padding(horizontal = 8.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    if (multiple) DsCheckbox(checked = checked, enabled = !submitted, onCheckedChange = null)
                                    else DsRadioButton(selected = checked, enabled = !submitted, onClick = null)
                                    Column(Modifier.weight(1f)) {
                                        Text(choice.title)
                                        choice.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                    }
                                }
                            }
                        }
                    } else if (field.type == "boolean") {
                        Column(Modifier.fillMaxWidth().selectableGroup()) {
                            listOf(true, false).forEach { choice ->
                                val selected = values[field.id] == JsonPrimitive(choice)
                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .selectable(selected = selected, enabled = !submitted, role = Role.RadioButton,
                                        onClick = { values[field.id] = JsonPrimitive(choice) })
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    DsRadioButton(selected = selected, enabled = !submitted, onClick = null)
                                    Text(if (choice) "是" else "否")
                                }
                            }
                        }
                    } else {
                        val raw = textStates[field.id] ?: (values[field.id] as? JsonPrimitive)?.content.orEmpty()
                        DsTextField(value = raw, enabled = !submitted, placeholder = field.title,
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
