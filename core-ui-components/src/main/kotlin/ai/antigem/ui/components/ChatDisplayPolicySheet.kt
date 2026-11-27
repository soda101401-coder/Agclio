package ai.antigem.ui.components

import ai.antigem.ui.designsystem.DsRoundedIcons

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.ShortText
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.UnfoldLess
import androidx.compose.material.icons.outlined.UnfoldMore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.ChatDisplayMode
import ai.antigem.domain.model.ChatDisplayPolicy
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsSwitch

/**
 * Bottom sheet for configuring chat message display density (Concise / Standard / Detailed),
 * fine-grained visibility toggles, and quick expand/collapse all actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatDisplayPolicySheet(
    policy: ChatDisplayPolicy,
    onPolicyChange: (ChatDisplayPolicy) -> Unit,
    onExpandAll: () -> Unit,
    onCollapseAll: () -> Unit,
    onDismiss: () -> Unit
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    DsBottomSheet(onDismiss = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 22.dp)
                .navigationBarsPadding()
        ) {
            Text(
                text = "消息显示模式",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "仅影响界面展示密度，不会修改底层会话记录",
                fontSize = 12.sp,
                color = muted
            )

            Spacer(modifier = Modifier.height(14.dp))

            // Mode selector cards
            DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(AntiGemDesign.spacing.xs)) {
                    ChatDisplayMode.entries.forEach { mode ->
                        DsChoiceRow(
                            title = mode.label,
                            subtitle = mode.description,
                            selected = policy.mode == mode,
                            onClick = { onPolicyChange(ChatDisplayPolicy.forMode(mode)) }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Independent fine-grained toggles
            DsGroupedCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                    PolicyToggleRow(
                        icon = Icons.Outlined.Psychology,
                        title = "思考过程",
                        checked = policy.showThinking,
                        onCheckedChange = { onPolicyChange(policy.copy(showThinking = it)) }
                    )
                    DsHairlineDivider()
                    PolicyToggleRow(
                        icon = Icons.Outlined.Build,
                        title = "工具调用",
                        checked = policy.showToolCalls,
                        onCheckedChange = { onPolicyChange(policy.copy(showToolCalls = it)) }
                    )
                    DsHairlineDivider()
                    PolicyToggleRow(
                        icon = DsRoundedIcons.Terminal,
                        title = "工具结果",
                        checked = policy.showToolResults,
                        onCheckedChange = { onPolicyChange(policy.copy(showToolResults = it)) }
                    )
                    DsHairlineDivider()
                    PolicyToggleRow(
                        icon = Icons.Outlined.ShortText,
                        title = "中间过程说明",
                        checked = policy.showIntermediateText,
                        onCheckedChange = { onPolicyChange(policy.copy(showIntermediateText = it)) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Quick expand / collapse all actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                DsButton(
                    text = "展开全部步骤",
                    onClick = {
                        onExpandAll()
                        onDismiss()
                    },
                    kind = DsButtonKind.OUTLINE,
                    leadingIcon = Icons.Outlined.UnfoldMore,
                    modifier = Modifier.weight(1f)
                )
                DsButton(
                    text = "折叠全部步骤",
                    onClick = {
                        onCollapseAll()
                        onDismiss()
                    },
                    kind = DsButtonKind.OUTLINE,
                    leadingIcon = Icons.Outlined.UnfoldLess,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun PolicyToggleRow(
    icon: ImageVector,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = title,
            fontSize = 13.5.sp,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        DsSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}
