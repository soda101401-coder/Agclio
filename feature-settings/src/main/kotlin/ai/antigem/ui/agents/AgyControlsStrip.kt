package ai.antigem.ui.agents

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ai.antigem.data.agent.agy.AgySecuritySettingsManager
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.AiModel
import ai.antigem.theme.AppColors
import ai.antigem.ui.claude.ClaudePickerSheet
import ai.antigem.ui.claude.ControlChip
import ai.antigem.ui.claude.PickerOption
import ai.antigem.ui.components.AgyAccent
import ai.antigem.ui.models.groupModelsByBaseName
import ai.antigem.ui.models.tierRank

private const val POLICY_EAGER = "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER"
private const val POLICY_AUTO = "CASCADE_COMMANDS_AUTO_EXECUTION_AUTO"
private const val POLICY_OFF = "CASCADE_COMMANDS_AUTO_EXECUTION_OFF"

/**
 * Antigravity (AGY) composer controls strip matching Codex / OpenCode / Claude:
 * maps the active model's tier variants (Low / Medium / High) and terminal command permission policy
 * directly above the chat input bar.
 */
@Composable
fun AgyControlsStrip(
    availableModels: List<AiModel>,
    selectedModelId: String,
    onSelectModel: (String) -> Unit,
    authPreferences: AuthPreferences,
    securityManager: AgySecuritySettingsManager,
    modifier: Modifier = Modifier
) {
    val policy by authPreferences.commandAutoExecutionPolicy.collectAsState(initial = POLICY_EAGER)
    var showTierSheet by remember { mutableStateOf(false) }
    var showPolicySheet by remember { mutableStateOf(false) }

    val families = remember(availableModels) { groupModelsByBaseName(availableModels) }
    val activeFamily = remember(families, selectedModelId) {
        families.firstOrNull { family -> family.variants.any { it.model.id == selectedModelId } }
    }
    val variants = remember(activeFamily) {
        activeFamily?.variants?.sortedBy { tierRank(it.tierLabel) }.orEmpty()
    }
    val activeVariant = remember(variants, selectedModelId) {
        variants.firstOrNull { it.model.id == selectedModelId }
    }

    val isEager = policy.contains("EAGER", ignoreCase = true)
    val isAuto = !isEager && policy.contains("AUTO", ignoreCase = true)
    val (policyLabel, policyIcon) = when {
        isEager -> "自动执行" to Icons.Outlined.WarningAmber
        isAuto -> "智能安全" to Icons.Outlined.VerifiedUser
        else -> "执行前询问" to Icons.Outlined.Shield
    }

    Column(modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp)) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (variants.size > 1) {
                val tierLabel = activeVariant?.tierLabel?.ifBlank { null } ?: "默认"
                val isHighTier = tierLabel.equals("high", ignoreCase = true) ||
                    tierLabel.equals("xhigh", ignoreCase = true) ||
                    tierLabel.equals("max", ignoreCase = true)
                ControlChip(
                    text = "推理：$tierLabel",
                    icon = Icons.Outlined.Psychology,
                    color = AgyAccent,
                    highlighted = isHighTier,
                    onClick = { showTierSheet = true }
                )
            }
            ControlChip(
                text = policyLabel,
                icon = policyIcon,
                color = if (isEager) AppColors.warning else MaterialTheme.colorScheme.onSurfaceVariant,
                highlighted = isEager,
                onClick = { showPolicySheet = true }
            )
        }
    }

    if (showTierSheet && activeFamily != null && variants.size > 1) {
        ClaudePickerSheet(
            title = "推理",
            detail = "${activeFamily.baseName} 回答前想多久",
            onDismiss = { showTierSheet = false },
            agent = AgentKind.AGY
        ) {
            variants.forEach { variant ->
                val label = variant.tierLabel.ifBlank { variant.model.displayName }
                PickerOption(
                    title = label,
                    description = when (label.lowercase()) {
                        "low", "minimal", "none" -> "简单任务快速作答。"
                        "medium", "med" -> "均衡：常用选择。"
                        "high" -> "难题上想得更久（更费额度）。"
                        else -> "想得最久（最费额度）。"
                    },
                    color = AgyAccent,
                    selected = variant.model.id == selectedModelId,
                    icon = Icons.Outlined.Psychology,
                    onClick = {
                        onSelectModel(variant.model.id)
                        showTierSheet = false
                    }
                )
            }
        }
    }

    if (showPolicySheet) {
        ClaudePickerSheet(
            title = "权限",
            detail = "Antigravity 执行终端命令前的审批方式",
            onDismiss = { showPolicySheet = false },
            agent = AgentKind.AGY
        ) {
            PickerOption(
                title = "自动执行",
                description = "直接执行终端命令，无需逐条确认。",
                color = AppColors.warning,
                selected = isEager,
                icon = Icons.Outlined.WarningAmber,
                onClick = {
                    securityManager.setCommandAutoExecutionPolicy(POLICY_EAGER)
                    showPolicySheet = false
                }
            )
            PickerOption(
                title = "智能安全",
                description = "常规安全命令自动放行，高风险操作先询问。",
                color = AgyAccent,
                selected = isAuto,
                icon = Icons.Outlined.VerifiedUser,
                onClick = {
                    securityManager.setCommandAutoExecutionPolicy(POLICY_AUTO)
                    showPolicySheet = false
                }
            )
            PickerOption(
                title = "执行前询问",
                description = "每条终端命令执行前都在输入框上方请求确认。",
                color = AgyAccent,
                selected = !isEager && !isAuto,
                icon = Icons.Outlined.Shield,
                onClick = {
                    securityManager.setCommandAutoExecutionPolicy(POLICY_OFF)
                    showPolicySheet = false
                }
            )
        }
    }
}
