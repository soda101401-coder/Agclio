package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.AgentChatControls
import ai.antigem.data.agent.AgentConnection
import ai.antigem.data.agent.AgentQuotaStatus
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ModelGroupPrefs
import ai.antigem.domain.model.ModelQuota
import ai.antigem.domain.model.QuotaAgent
import ai.antigem.domain.model.QuotaGroup
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.models.GroupMoveButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

internal data class AgyAcpQuotaPresentation(
    val ring: ModelQuota?,
    val groupPicker: (@Composable () -> Unit)?,
)

@Composable
internal fun observeAgyAcpQuotaPresentation(
    viewModel: ChatViewModel,
    conversation: Conversation?,
    controls: AgentChatControls?,
    enabled: Boolean,
): AgyAcpQuotaPresentation? {
    if (!enabled || conversation?.acpProvider != "agy" || conversation.isCloud || conversation.readOnly ||
        AuthPreferences.isRemoteEndpoint()) return null
    val id = conversation.id
    val modelId = controls?.takeIf { it.conversationId == id && it.connection == AgentConnection.READY }
        ?.modelId?.takeIf(String::isNotBlank) ?: return null
    val focus by viewModel.focusedAgyAcpAccount.collectAsStateWithLifecycle()
    val owner = focus?.takeIf { it.first == id }?.third?.takeIf { it.verifiedSession } ?: return null
    return key(id, owner.runtimeId, owner.email) {
        val quotaFlow = remember(viewModel, id) { viewModel.acpBackend.quotas(id) }
        val quota by quotaFlow.collectAsStateWithLifecycle(initialValue = null)
        val overrides by ModelGroupPrefs.overrides(QuotaAgent.AGY).collectAsStateWithLifecycle()
        val window by ModelGroupPrefs.pillWindow(QuotaAgent.AGY).collectAsStateWithLifecycle()
        val preferenceKey = "agy-acp:$modelId"
        var now by remember(quota?.observedAtMs) { mutableLongStateOf(System.currentTimeMillis()) }
        // The authenticated quota source is shared by the expanded composer
        // and this ring. View expiry does not start a polling job.
        LaunchedEffect(id, owner.runtimeId, owner.email) {
            val observed = quotaFlow.first()?.observedAtMs
            if ((observed == null || System.currentTimeMillis() - observed > AgentQuotaStatus.NATIVE_FRESHNESS_MS) &&
                viewModel.currentConversation.value?.id == id &&
                viewModel.focusedAgyAcpAccount.value?.third == owner) {
                viewModel.acpBackend.refreshQuotas(id)
            }
        }
        LaunchedEffect(quota, now) {
            quota?.nextAgyAcpQuotaExpiry(now)?.let { deadline ->
                delay((deadline - System.currentTimeMillis()).coerceAtLeast(0L))
                now = System.currentTimeMillis()
            }
        }
        val groups = agyAcpQuotaGroups(quota, now)
        val groupId = overrides[preferenceKey]
        val selected = groups.firstOrNull { it.id == groupId }
        val picker: (@Composable () -> Unit)? = if (groups.isEmpty()) null else {
            {
                DsSectionHeader(title = stringResource(R.string.quota_group_ui_edit_quota_groups)) {
                    GroupMoveButton(
                        current = selected,
                        automatic = null,
                        isMoved = selected != null,
                        groups = groups,
                        accent = MaterialTheme.colorScheme.primary,
                        onPick = { chosen ->
                            if (viewModel.currentConversation.value?.id == id &&
                                viewModel.focusedAgyAcpAccount.value?.third == owner &&
                                viewModel.acpBackend.controls(id)?.modelId == modelId) {
                                ModelGroupPrefs.setGroup(QuotaAgent.AGY, preferenceKey, chosen)
                            }
                        },
                    )
                }
            }
        }
        AgyAcpQuotaPresentation(groups.agyAcpRing(modelId, groupId, window), picker)
    }
}
