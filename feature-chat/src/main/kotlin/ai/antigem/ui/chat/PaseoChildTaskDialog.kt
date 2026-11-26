package ai.antigem.ui.chat

import ai.antigem.data.agent.paseo.PaseoAgentProfile
import ai.antigem.data.agent.paseo.PaseoProvider
import ai.antigem.data.agent.paseo.PaseoWorkspace
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import java.util.UUID

enum class PaseoChildValidationError {
    EMPTY_CHILD_PROMPT,
    MISSING_WORKSPACE,
    MISSING_PROVIDER
}

data class PaseoChildTaskDraft(
    val title: String = "",
    val prompt: String = "",
    val workspaceId: String = "",
    val providerId: String = "",
    val modelId: String = "",
    val profileId: String? = null,
    val idempotencyKey: String = ""
) {
    fun validationError(): PaseoChildValidationError? = when {
        prompt.isBlank() -> PaseoChildValidationError.EMPTY_CHILD_PROMPT
        workspaceId.isBlank() -> PaseoChildValidationError.MISSING_WORKSPACE
        providerId.isBlank() -> PaseoChildValidationError.MISSING_PROVIDER
        else -> null
    }
}

@Composable
fun PaseoChildTaskDialog(
    workspaces: List<PaseoWorkspace>,
    providers: List<PaseoProvider>,
    profiles: List<PaseoAgentProfile>,
    initialWorkspaceId: String?,
    initialProviderId: String?,
    initialModelId: String?,
    onDismiss: () -> Unit,
    onCreate: suspend (PaseoChildTaskDraft) -> Unit
) {
    val scope = rememberCoroutineScope()
    var creating by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var workspaceId by remember { mutableStateOf(initialWorkspaceId.orEmpty().ifBlank { workspaces.firstOrNull()?.id.orEmpty() }) }
    var providerId by remember { mutableStateOf(initialProviderId.orEmpty().ifBlank { providers.firstOrNull { it.available }?.id.orEmpty() }) }
    var modelId by remember { mutableStateOf(initialModelId.orEmpty()) }
    var profileId by remember { mutableStateOf<String?>(null) }
    var attempted by remember { mutableStateOf(false) }
    val availableProviders = providers.filter { it.available }
    val selectedProvider = availableProviders.firstOrNull { it.id == providerId }
    val idempotencyKey = remember(title, prompt, workspaceId, providerId, modelId, profileId) {
        "antigem-delegate:${UUID.randomUUID()}"
    }
    val draft = PaseoChildTaskDraft(title, prompt, workspaceId, selectedProvider?.id.orEmpty(), modelId, profileId, idempotencyKey)

    AlertDialog(
        onDismissRequest = { if (!creating) onDismiss() },
        title = { Text("委派任务") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth(), label = { Text("标题（可选）") }, singleLine = true)
                OutlinedTextField(prompt, { prompt = it }, Modifier.fillMaxWidth(), label = { Text("任务提示") }, minLines = 4)
                PaseoChildChoice("工作区", workspaces.map { it.id to it.displayName }, workspaceId) { workspaceId = it }
                PaseoChildChoice("Provider", availableProviders.map { it.id to it.id }, providerId) {
                    providerId = it
                    modelId = ""
                    profileId = null
                }
                PaseoChildChoice("模型", selectedProvider?.models.orEmpty().map { it.id to it.label }, modelId) { modelId = it; profileId = null }
                PaseoChildChoice(
                    "Agent Profile",
                    listOf("" to "不使用 Profile") + profiles.filter { profile -> availableProviders.any { it.id == profile.provider } }.map { it.id to it.name },
                    profileId.orEmpty()
                ) { id ->
                    profileId = id.takeIf(String::isNotBlank)
                    profiles.firstOrNull { it.id == id }?.let { profile ->
                        providerId = profile.provider
                        modelId = profile.model.orEmpty()
                    }
                }
                if (attempted) {
                    val message = when (draft.validationError()) {
                        PaseoChildValidationError.EMPTY_CHILD_PROMPT -> "请输入明确的子任务提示"
                        PaseoChildValidationError.MISSING_WORKSPACE -> "请选择工作区"
                        PaseoChildValidationError.MISSING_PROVIDER -> "请选择可用 Provider"
                        null -> null
                    }
                    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !creating, onClick = {
                attempted = true
                if (draft.validationError() != null) return@TextButton
                creating = true
                failure = null
                scope.launch {
                    try {
                        onCreate(draft)
                        onDismiss()
                    } catch (_: TimeoutCancellationException) {
                        failure = "Paseo 创建确认超时，可重试同一任务。"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        failure = error.message ?: "Paseo 创建子任务失败。"
                    } finally {
                        creating = false
                    }
                }
            }) { Text(if (creating) "正在委派…" else "创建并发送") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !creating) { Text("取消") } }
    )
}

@Composable
private fun PaseoChildChoice(
    label: String,
    values: List<Pair<String, String>>,
    selectedId: String,
    onSelected: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = values.firstOrNull { it.first == selectedId }?.second
    Column {
        OutlinedButton(onClick = { expanded = true }, Modifier.fillMaxWidth(), enabled = values.isNotEmpty()) {
            Text("$label：${selected ?: if (values.isEmpty()) "无可用项" else "未选择"}")
        }
        DropdownMenu(expanded, { expanded = false }) {
            values.forEach { (id, name) ->
                DropdownMenuItem(text = { Text(name) }, onClick = {
                    expanded = false
                    onSelected(id)
                })
            }
        }
    }
}
