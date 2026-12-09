package ai.antigem.ui.settings

import ai.antigem.data.agent.agy.AgyNativeField
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

private val AGY_RULE_ACTIONS = listOf(
    "command" to "终端命令",
    "read_file" to "读取文件",
    "write_file" to "修改文件",
    "mcp" to "MCP 工具",
    "read_url" to "读取网址",
    "execute_url" to "访问网址",
    "unsandboxed" to "沙箱外命令"
)

private fun ruleActionPlaceholder(action: String): String = when (action) {
    "command" -> "例如 git status"
    "read_file" -> "例如 /path/to/file"
    "write_file" -> "例如 src/"
    "mcp" -> "例如 server/tool"
    "read_url", "execute_url" -> "例如 example.com"
    "unsandboxed" -> "例如 docker ps"
    else -> "输入匹配目标"
}

private fun AgyNativeField?.stringOrNull(): String? =
    (this?.value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun AgyNativeField?.boolOrFalse(): Boolean =
    this?.value == JsonPrimitive(true)

private fun AgyNativeField?.stringList(): List<String> =
    (this?.value as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }

@Composable
internal fun AgyNativePermissionsPanel(
    fields: List<AgyNativeField>,
    enabled: Boolean,
    acpFullAccess: Boolean,
    onPatch: (path: List<String>, value: JsonElement?) -> Unit
) {
    val byPath = remember(fields) { fields.associateBy { it.path } }
    val agentModeField = byPath[listOf("agentMode")]
    val toolPermissionField = byPath[listOf("toolPermission")]
    val artifactReviewField = byPath[listOf("artifactReviewPolicy")]
    val sandboxField = byPath[listOf("enableTerminalSandbox")]
    val nonWorkspaceField = byPath[listOf("allowNonWorkspaceAccess")]
    val creditsField = byPath[listOf("useG1Credits")]
    val denyField = byPath[listOf("permissions", "deny")]
    val askField = byPath[listOf("permissions", "ask")]
    val allowField = byPath[listOf("permissions", "allow")]

    var showRulesPage by remember { mutableStateOf(false) }
    var confirmCredits by remember { mutableStateOf(false) }

    if (acpFullAccess) {
        DsHintBanner(text = "当前已开启「ACP 跳过工具审批」，下方 CLI 原生权限策略仅在关闭跳过审批后生效。")
    }

    // 1. Execution & Review (matches AGY Native CommandsSubScreen & Claude Defaults)
    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
        DsSectionHeader(title = "执行与审阅")
        DsGroupedCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AntiGemDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.md)
            ) {
                // Agent execution mode
                val rawMode = agentModeField.stringOrNull().orEmpty()
                val modeEditable = agentModeField?.structuredEditable != false
                val selectedMode = if (modeEditable && rawMode in setOf("", "auto", "accept-edits", "plan")) rawMode else ""
                Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    Text(
                        text = "执行模式",
                        style = AntiGemDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (!modeEditable) {
                        DsHintBanner(text = "当前为非标准原生值，请在下方高级配置中核对。", tone = DsStatusTone.WARNING)
                    } else {
                        SettingsSegments(
                            options = listOf(
                                "" to "默认",
                                "auto" to "自动",
                                "accept-edits" to "改文件",
                                "plan" to "规划"
                            ),
                            selected = selectedMode,
                            onSelect = { next ->
                                if (enabled && next != rawMode) {
                                    onPatch(listOf("agentMode"), if (next.isEmpty()) null else JsonPrimitive(next))
                                }
                            }
                        )
                        Text(
                            text = when (selectedMode) {
                                "auto" -> "自动执行任务，需要终端沙箱及账号支持。"
                                "accept-edits" -> "自动应用文件修改，终端命令仍按工具策略处理。"
                                "plan" -> "仅分析和制定计划，不直接修改文件或执行命令。"
                                else -> "遵循 AGY CLI 默认执行模式。"
                            },
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                DsHairlineDivider()

                // Tool permission policy
                val rawToolPerm = toolPermissionField.stringOrNull()
                val toolPermEditable = toolPermissionField?.structuredEditable != false
                val selectedToolPerm = rawToolPerm?.takeIf {
                    it in setOf("request-review", "proceed-in-sandbox", "strict", "always-proceed")
                } ?: "request-review"
                Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    Text(
                        text = "工具权限策略",
                        style = AntiGemDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (!toolPermEditable) {
                        DsHintBanner(text = "当前为非标准原生值，请在下方高级配置中核对。", tone = DsStatusTone.WARNING)
                    } else {
                        SettingsSegments(
                            options = listOf(
                                "request-review" to "询问",
                                "proceed-in-sandbox" to "沙箱",
                                "strict" to "严格",
                                "always-proceed" to "始终允许"
                            ),
                            selected = selectedToolPerm,
                            onSelect = { next ->
                                if (enabled && next != rawToolPerm) {
                                    onPatch(listOf("toolPermission"), JsonPrimitive(next))
                                }
                            }
                        )
                        Text(
                            text = when (selectedToolPerm) {
                                "proceed-in-sandbox" -> "沙箱可用时自动执行；沙箱不可用时由 CLI 按询问处理。"
                                "strict" -> "更严格地拦截并要求审批高风险操作。"
                                "always-proceed" -> "不询问直接执行工具。"
                                else -> if (rawToolPerm == null) "执行工具前请求你的审批（CLI 默认）。"
                                    else "执行工具前请求你的审批。"
                            },
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                DsHairlineDivider()

                // Artifact review policy
                val rawArtifact = artifactReviewField.stringOrNull()
                val artifactEditable = artifactReviewField?.structuredEditable != false
                val selectedArtifact = rawArtifact?.takeIf {
                    it in setOf("asks-for-review", "agent-decides", "always-proceed")
                } ?: "asks-for-review"
                Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    Text(
                        text = "Artifact 审阅",
                        style = AntiGemDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (!artifactEditable) {
                        DsHintBanner(text = "当前为非标准原生值，请在下方高级配置中核对。", tone = DsStatusTone.WARNING)
                    } else {
                        SettingsSegments(
                            options = listOf(
                                "asks-for-review" to "始终询问",
                                "agent-decides" to "智能审阅",
                                "always-proceed" to "自动"
                            ),
                            selected = selectedArtifact,
                            onSelect = { next ->
                                if (enabled && next != rawArtifact) {
                                    onPatch(listOf("artifactReviewPolicy"), JsonPrimitive(next))
                                }
                            }
                        )
                        Text(
                            text = when (selectedArtifact) {
                                "agent-decides" -> "由助手决定是否请求审阅。"
                                "always-proceed" -> "直接创建和修改文档，不询问。"
                                else -> if (rawArtifact == null) "保存前暂停并请求你的审阅（CLI 默认）。"
                                    else "保存前暂停并请求你的审阅。"
                            },
                            style = AntiGemDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    // 2. Sandbox, Access & Custom Rules (matches AGY Native CommandsSubScreen section 3)
    val totalRules = denyField.stringList().size + askField.stringList().size + allowField.stringList().size
    Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
        DsSectionHeader(title = "沙盒与高级规则")
        DsGroupedCard {
            Column(modifier = Modifier.fillMaxWidth()) {
                val context = androidx.compose.ui.platform.LocalContext.current
                val sandboxOn = sandboxField.boolOrFalse()
                val sandboxEditable = sandboxField?.structuredEditable != false
                val toggleAgySandbox: (Boolean) -> Unit = { checked ->
                    ai.antigem.data.local.LocalCliSandboxPrefs.setEnabled(
                        context,
                        ai.antigem.data.local.LocalCliSandboxAgent.AGY,
                        checked
                    )
                    onPatch(listOf("enableTerminalSandbox"), JsonPrimitive(checked))
                }
                DsSettingsRow(
                    title = "终端沙箱隔离",
                    subtitle = if (!sandboxEditable) "非标准原生值 · 请在下方高级配置中核对"
                        else if (sandboxOn) "开启后命令在 AGY 沙箱中运行（受设备环境支持限制）"
                        else "默认关闭，命令直接执行",
                    enabled = enabled && sandboxEditable,
                    onClick = { toggleAgySandbox(!sandboxOn) },
                    trailing = {
                        DsSwitch(
                            checked = sandboxOn,
                            enabled = enabled && sandboxEditable,
                            onCheckedChange = toggleAgySandbox
                        )
                    }
                )

                DsHairlineDivider(Modifier.padding(horizontal = AntiGemDesign.spacing.lg))

                val nonWorkspaceOn = nonWorkspaceField.boolOrFalse()
                val nonWorkspaceEditable = nonWorkspaceField?.structuredEditable != false
                DsSettingsRow(
                    title = "允许非工作区访问",
                    subtitle = if (!nonWorkspaceEditable) "非标准原生值 · 请在下方高级配置中核对"
                        else if (nonWorkspaceOn) "允许访问当前工作区之外的文件"
                        else "默认仅限当前工作区",
                    enabled = enabled && nonWorkspaceEditable,
                    trailing = {
                        DsSwitch(
                            checked = nonWorkspaceOn,
                            enabled = enabled && nonWorkspaceEditable,
                            onCheckedChange = { checked ->
                                onPatch(listOf("allowNonWorkspaceAccess"), JsonPrimitive(checked))
                            }
                        )
                    }
                )

                DsHairlineDivider(Modifier.padding(horizontal = AntiGemDesign.spacing.lg))

                val creditsOn = creditsField.boolOrFalse()
                val creditsEditable = creditsField?.structuredEditable != false
                DsSettingsRow(
                    title = "允许使用 AI Credits",
                    subtitle = if (!creditsEditable) "非标准原生值 · 请在下方高级配置中核对"
                        else if (creditsOn) "套餐额度耗尽后可使用付费 Credits"
                        else "仅使用当前套餐额度",
                    enabled = enabled && creditsEditable,
                    trailing = {
                        DsSwitch(
                            checked = creditsOn,
                            enabled = enabled && creditsEditable,
                            onCheckedChange = { checked ->
                                if (checked) confirmCredits = true
                                else onPatch(listOf("useG1Credits"), JsonPrimitive(false))
                            }
                        )
                    }
                )

                DsHairlineDivider(Modifier.padding(horizontal = AntiGemDesign.spacing.lg))

                DsSettingsRow(
                    title = "自定义权限规则",
                    subtitle = "优先级：拒绝 > 询问 > 允许",
                    trailingText = "$totalRules 条",
                    showChevron = true,
                    onClick = { showRulesPage = true }
                )
            }
        }
    }

    if (confirmCredits) {
        DsConfirmDialog(
            title = "启用 AI Credits？",
            message = "明确启用后，套餐额度耗尽时可能消耗付费 Credits。",
            confirmLabel = "启用",
            dismissLabel = "取消",
            onDismiss = { confirmCredits = false },
            onConfirm = {
                confirmCredits = false
                onPatch(listOf("useG1Credits"), JsonPrimitive(true))
            }
        )
    }

    if (showRulesPage) {
        AgyNativeRulesSubPage(
            allowField = allowField,
            askField = askField,
            denyField = denyField,
            enabled = enabled,
            onBack = { showRulesPage = false },
            onPatch = onPatch
        )
    }
}

@Composable
private fun AgyNativeRulesSubPage(
    allowField: AgyNativeField?,
    askField: AgyNativeField?,
    denyField: AgyNativeField?,
    enabled: Boolean,
    onBack: () -> Unit,
    onPatch: (path: List<String>, value: JsonElement?) -> Unit
) {
    var addExpanded by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf("command") }
    var target by remember { mutableStateOf("") }
    var decision by remember { mutableStateOf("allow") }
    var expandedGroups by remember { mutableStateOf(setOf("deny", "ask", "allow")) }

    val fieldByKey = mapOf("allow" to allowField, "ask" to askField, "deny" to denyField)

    SettingsSubPage(title = "自定义权限规则", onBack = onBack) {
        Text(
            text = "优先级：拒绝 > 询问 > 允许。规则写入 AGY 原生 settings.json，实际裁决由 CLI 执行。",
            style = AntiGemDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        DsSettingsGroup(1) {
            DsSettingsRow(
                title = "添加权限规则",
                icon = DsRoundedIcons.Add,
                expanded = addExpanded,
                onClick = { addExpanded = !addExpanded }
            )
        }

        DsExpandableContent(expanded = addExpanded) {
            SettingsContentCard {
                Column(verticalArrangement = Arrangement.spacedBy(AntiGemDesign.spacing.sm)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AGY_RULE_ACTIONS.forEach { (key, label) ->
                            DsPresetChip(
                                label = label,
                                selected = action == key,
                                onClick = { action = key }
                            )
                        }
                    }

                    DsTextField(
                        value = target,
                        onValueChange = { target = it },
                        label = "匹配目标（$action）",
                        placeholder = ruleActionPlaceholder(action),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    SettingsSegments(
                        options = listOf("allow" to "允许", "ask" to "询问", "deny" to "拒绝"),
                        selected = decision,
                        onSelect = { decision = it }
                    )

                    val selectedField = fieldByKey[decision]
                    val canEditGroup = selectedField?.structuredEditable != false
                    val trimmed = target.trim()
                    val validTarget = trimmed.isNotBlank() && trimmed.none { it.isISOControl() }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        DsButton(
                            text = "添加",
                            kind = DsButtonKind.PRIMARY,
                            enabled = enabled && canEditGroup && validTarget,
                            onClick = {
                                val rule = "$action($trimmed)"
                                val existing = selectedField.stringList()
                                if (rule !in existing) {
                                    onPatch(
                                        listOf("permissions", decision),
                                        JsonArray((existing + rule).map { JsonPrimitive(it) })
                                    )
                                }
                                target = ""
                                expandedGroups = expandedGroups + decision
                            }
                        )
                    }
                }
            }
        }

        val ruleGroups = listOf(
            Triple("deny", "拒绝规则（Deny）", denyField),
            Triple("ask", "询问规则（Ask）", askField),
            Triple("allow", "允许规则（Allow）", allowField)
        )
        DsSettingsGroup(ruleGroups.size) { index ->
            val (key, title, field) = ruleGroups[index]
            val rules = field.stringList()
            val editable = field?.structuredEditable != false
            Column {
                DsSettingsRow(
                    title = title,
                    icon = DsRoundedIcons.Security,
                    trailingText = "${rules.size} 条",
                    expanded = key in expandedGroups,
                    onClick = {
                        expandedGroups = if (key in expandedGroups) expandedGroups - key else expandedGroups + key
                    }
                )
                DsExpandableContent(expanded = key in expandedGroups) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AntiGemDesign.spacing.lg, vertical = AntiGemDesign.spacing.sm),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (!editable) {
                            DsHintBanner(text = "此分组包含非标准原生值，请在高级配置中核对。", tone = DsStatusTone.WARNING)
                        } else if (rules.isEmpty()) {
                            Text(
                                text = "暂无规则",
                                style = AntiGemDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            rules.forEach { rule ->
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = rule,
                                        style = AntiGemDesign.typography.codeInline,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    DsIconButton(
                                        icon = DsRoundedIcons.Delete,
                                        label = "删除规则",
                                        enabled = enabled,
                                        tint = MaterialTheme.colorScheme.error.copy(alpha = 0.8f),
                                        onClick = {
                                            val updated = rules.filterNot { it == rule }
                                            val nextValue = if (updated.isEmpty()) null
                                                else JsonArray(updated.map { JsonPrimitive(it) })
                                            onPatch(listOf("permissions", key), nextValue)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
