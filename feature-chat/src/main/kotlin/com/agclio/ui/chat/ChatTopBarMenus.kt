@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)

package com.agclio.ui.chat

import com.agclio.theme.DsPopupTriggerState
import com.agclio.core.resources.R
import com.agclio.data.daemon.ProjectItem
import com.agclio.domain.model.ChatMessage
import com.agclio.domain.model.ContextWindowState
import com.agclio.domain.model.Conversation
import com.agclio.domain.model.SessionUsageSummary
import com.agclio.theme.AgclioDesign
import com.agclio.theme.AppMotion
import com.agclio.ui.components.ChatTelemetryContent
import com.agclio.ui.designsystem.DsActionItem
import com.agclio.ui.designsystem.DsAnchoredPopup
import com.agclio.ui.designsystem.DsNestedPopupContent
import com.agclio.ui.designsystem.DsPopupBackHeader
import com.agclio.ui.designsystem.DsRollingText
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSheetScrollColumn
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

@Composable
internal fun ChatTopBarSessionStatsSheet(
    viewModel: ChatViewModel,
    currentConv: Conversation?,
    messages: List<ChatMessage>,
    compact: ContextCompact?,
    onCompact: () -> Unit,
    contextState: ContextWindowState,
    sessionUsage: SessionUsageSummary,
    reportedUsage: com.agclio.domain.model.ReportedTokenUsage?,
    focusTelemetryMessage: ChatMessage?,
    onViewRawPayload: ((String) -> Unit)?,
    onOpenNativeReview: (() -> Unit)?,
    onOpenNativeTerminals: (() -> Unit)?,
    onDismissSessionStats: () -> Unit,
) {
    // Same conversation-scoped Rust projection used by the composer, for all providers.
    // No catalogue refresh, CLI wake or fallback to a previous conversation.
    val controls by viewModel.unifiedComposerControls.collectAsStateWithLifecycle()
    val scopedControls = controls?.takeIf { it.conversationId == currentConv?.id }
    val modelCatalog = scopedControls?.models.orEmpty()
    val currentModelId = scopedControls?.options?.firstOrNull {
        it.semantic == com.agclio.data.agent.AgentControlCategory.MODEL
    }?.selectedId?.takeIf { it.isNotBlank() }
        ?: scopedControls?.modelId?.takeIf { it.isNotBlank() }
    val nativeHeaderActions: (@Composable () -> Unit)? = if (onOpenNativeReview != null || onOpenNativeTerminals != null) {
        {
            com.agclio.ui.designsystem.DsGroupedCard {
                Column(Modifier.fillMaxWidth()) {
                    onOpenNativeReview?.let { open ->
                        com.agclio.ui.designsystem.DsSettingsRow(
                            title = stringResource(R.string.agclio_chat_shell_native_session_changes),
                            icon = DsRoundedIcons.Diff,
                            showChevron = true,
                            onClick = {
                                onDismissSessionStats()
                                open()
                            }
                        )
                    }
                    if (onOpenNativeReview != null && onOpenNativeTerminals != null) {
                        com.agclio.ui.designsystem.DsInsetDivider()
                    }
                    onOpenNativeTerminals?.let { open ->
                        com.agclio.ui.designsystem.DsSettingsRow(
                            title = stringResource(R.string.agclio_chat_shell_native_terminal),
                            icon = DsRoundedIcons.Terminal,
                            showChevron = true,
                            onClick = {
                                onDismissSessionStats()
                                open()
                            }
                        )
                    }
                }
            }
        }
    } else null

    // ChatTelemetryContent already owns its own DsSegmentedContent / DsMorphingContent
    // size transitions; avoid stacking an outer animateContentSize spring.
    com.agclio.ui.designsystem.DsBottomSheet(
        onDismiss = onDismissSessionStats,
        imePadding = false,
        animateContentSize = false
    ) {
        DsSheetScrollColumn(modifier = Modifier.fillMaxHeight()) {
            ChatTelemetryContent(
                conversation = currentConv,
                messages = messages,
                onDismiss = onDismissSessionStats,
                contextState = contextState,
                sessionUsage = sessionUsage,
                reportedUsage = reportedUsage,
                headerActions = nativeHeaderActions,
                focusMessage = focusTelemetryMessage,
                onViewRawPayload = onViewRawPayload,
                modelCatalog = modelCatalog,
                currentModelId = currentModelId,
                nativeContextActions = if (compact == null) null else {
                    {
                        Spacer(Modifier.height(6.dp))
                        if (compact.openCodeSnapshot && compact.session.isNotBlank() && currentConv?.isCloud == false) {
                            val openCodeCompactReq by viewModel.openCodeNativeCompactionRequest.collectAsStateWithLifecycle()
                            val openCodeRunning by viewModel.openCodeIsStreaming.collectAsStateWithLifecycle()
                            com.agclio.ui.opencode.OpenCodeNativeContextActions(
                                sessionId = compact.id,
                                request = openCodeCompactReq,
                                running = openCodeRunning,
                                onReadContext = viewModel::readOpenCodeNativeContext,
                                onRequestCompaction = viewModel::requestOpenCodeNativeCompaction,
                                blocked = compact.busy,
                                compacting = contextState.isCompacting,
                            )
                        } else {
                            ContextCompactButton(compact.available, compact.busy, contextState.isCompacting) {
                                onCompact()
                                onDismissSessionStats()
                            }
                        }
                    }
                }
            )
        }
    }
}

/** Top-bar choices reuse the anchored material and keep their actions pending until exit completes. */
@Composable
private fun TopBarDropdownPopup(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onClosed: () -> Unit,
    trigger: DsPopupTriggerState?,
    content: @Composable ColumnScope.(Boolean, (() -> Unit) -> Unit) -> Unit
) {
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val closeWithAction: (() -> Unit) -> Unit = { action ->
        if (expanded && pendingAction == null) {
            pendingAction = action
            onDismiss()
        }
    }
    DsAnchoredPopup(
        expanded = expanded,
        onDismissRequest = onDismiss,
        maxMenuWidth = 320.dp,
        fitContent = true,
        belowAnchor = true,
        trigger = trigger,
        onClosed = {
            val action = pendingAction
            pendingAction = null
            onClosed()
            action?.invoke()
        }
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            content(expanded && pendingAction == null, closeWithAction)
        }
    }
}

@Composable
internal fun TopBarAgentDropdownPopover(
    expanded: Boolean,
    trigger: DsPopupTriggerState,
    agents: List<com.agclio.domain.model.AgentKind>,
    selectedAgent: com.agclio.domain.model.AgentKind,
    onSelect: (com.agclio.domain.model.AgentKind) -> Unit,
    customAcpProviders: List<com.agclio.data.agent.acp.AcpProvider> = emptyList(),
    selectedCustomAcpId: String? = null,
    onSelectCustomAcp: (com.agclio.data.agent.acp.AcpProvider) -> Unit = {},
    onOpenAcpSettings: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    var acpSubmenuOpen by remember { mutableStateOf(false) }
    val useNestedAcpPage = customAcpProviders.size > 4
    val activeProvider = remember(customAcpProviders, selectedCustomAcpId) {
        customAcpProviders.firstOrNull { it.id == selectedCustomAcpId }
    }
    TopBarDropdownPopup(expanded, onDismiss, onClosed = { acpSubmenuOpen = false }, trigger = trigger) { interactive, closeWithAction ->
        DsNestedPopupContent(
            targetState = useNestedAcpPage && acpSubmenuOpen,
            isForward = { from, to -> !from && to },
        ) { showingAcpSubmenu ->
            if (showingAcpSubmenu) {
                DsPopupBackHeader(
                    title = stringResource(R.string.agclio_chat_shell_acp_agent_count, customAcpProviders.size),
                    onBack = { acpSubmenuOpen = false },
                )
                customAcpProviders.forEach { provider ->
                    key(provider.id) {
                        CustomAcpProviderMenuItem(
                            provider = provider,
                            selected = provider.id == selectedCustomAcpId,
                            interactive = interactive,
                            onClick = { closeWithAction { onSelectCustomAcp(provider) } },
                        )
                    }
                }
                if (onOpenAcpSettings != null) {
                    ManageAcpSettingsMenuItem(
                        interactive = interactive,
                        onClick = { closeWithAction(onOpenAcpSettings) },
                    )
                }
            } else {
                agents.forEach { agent ->
                    key(agent) {
                        val isSelected = selectedCustomAcpId == null && agent == selectedAgent
                        val label = com.agclio.domain.model.AgentNames.chat(agent)
                        DsActionItem(
                            text = { Text(label) },
                            onClick = { closeWithAction { onSelect(agent) } },
                            enabled = interactive, selected = isSelected,
                            leadingIconSize = com.agclio.ui.components.BrandLogoSizes.Menu,
                            leadingIcon = {
                                com.agclio.ui.components.AgentBrandLogo(agent = agent,
                                    size = com.agclio.ui.components.BrandLogoSizes.Menu,
                                    tone = com.agclio.ui.components.BrandLogoTone.BrandColor)
                            }
                        )
                    }
                }
                if (customAcpProviders.isNotEmpty()) {
                    com.agclio.ui.designsystem.DsHairlineDivider(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                    if (useNestedAcpPage) {
                        DsActionItem(
                            text = {
                                Text(
                                    stringResource(R.string.agclio_chat_shell_acp_agent_count, customAcpProviders.size),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            onClick = { acpSubmenuOpen = true },
                            onDwell = { acpSubmenuOpen = true },
                            enabled = interactive,
                            leadingIcon = {
                                Icon(DsRoundedIcons.Hub, null, modifier = Modifier.size(DsRoundedIcons.popoverSize))
                            },
                            trailingIcon = {
                                Icon(
                                    imageVector = DsRoundedIcons.Right,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                        )
                        if (activeProvider != null) {
                            CustomAcpProviderMenuItem(
                                provider = activeProvider,
                                selected = true,
                                interactive = interactive,
                                onClick = { closeWithAction { onSelectCustomAcp(activeProvider) } },
                            )
                        }
                    } else {
                        customAcpProviders.forEach { provider ->
                            key(provider.id) {
                                CustomAcpProviderMenuItem(
                                    provider = provider,
                                    selected = provider.id == selectedCustomAcpId,
                                    interactive = interactive,
                                    onClick = { closeWithAction { onSelectCustomAcp(provider) } },
                                )
                            }
                        }
                    }
                    if (onOpenAcpSettings != null) {
                        ManageAcpSettingsMenuItem(
                            interactive = interactive,
                            onClick = { closeWithAction(onOpenAcpSettings) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CustomAcpProviderMenuItem(
    provider: com.agclio.data.agent.acp.AcpProvider,
    selected: Boolean,
    interactive: Boolean,
    onClick: () -> Unit,
) {
    DsActionItem(
        text = { Text(provider.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        onClick = onClick,
        enabled = interactive,
        selected = selected,
        leadingIconSize = com.agclio.ui.components.BrandLogoSizes.Menu,
        leadingIcon = {
            com.agclio.ui.components.AcpAgentIcon(
                registryId = provider.registryId,
                name = provider.name,
                iconUrl = provider.iconUrl,
                containerSize = com.agclio.ui.components.BrandLogoSizes.Menu,
                iconSize = 13.dp,
            )
        }
    )
}

@Composable
private fun ManageAcpSettingsMenuItem(
    interactive: Boolean,
    onClick: () -> Unit,
) {
    com.agclio.ui.designsystem.DsHairlineDivider(
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
    )
    DsActionItem(
        text = { Text(stringResource(R.string.agclio_chat_shell_manage_acp)) },
        enabled = interactive,
        onClick = onClick,
        leadingIcon = {
            Icon(DsRoundedIcons.Settings, null, modifier = Modifier.size(DsRoundedIcons.popoverSize))
        }
    )
}
