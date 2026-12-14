package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource

import ai.antigem.data.agent.agy.AgyNativeField
import ai.antigem.theme.AgclioDesign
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
    "command" to R.string.agclio_agy_permissions_rule_action_command,
    "read_file" to R.string.agclio_agy_permissions_rule_action_read_file,
    "write_file" to R.string.agclio_agy_permissions_rule_action_write_file,
    "mcp" to R.string.agclio_agy_permissions_rule_action_mcp,
    "read_url" to R.string.agclio_agy_permissions_rule_action_read_url,
    "execute_url" to R.string.agclio_agy_permissions_rule_action_execute_url,
    "unsandboxed" to R.string.agclio_agy_permissions_rule_action_unsandboxed
)

@Composable
private fun ruleActionPlaceholder(action: String): String {
    val example = when (action) {
        "command" -> "git status"
        "read_file" -> "/path/to/file"
        "write_file" -> "src/"
        "mcp" -> "server/tool"
        "read_url", "execute_url" -> "example.com"
        "unsandboxed" -> "docker ps"
        else -> null
    }
    return if (example == null) stringResource(R.string.agclio_agy_permissions_rule_target_hint) else stringResource(R.string.agclio_agy_permissions_rule_example, example)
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
        DsHintBanner(text = stringResource(R.string.agclio_agy_permissions_bypassed))
    }

    // 1. Execution & Review (matches AGY Native CommandsSubScreen & Claude Defaults)
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(title = stringResource(R.string.agclio_agy_permissions_execution_group))
        DsGroupedCard {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(AgclioDesign.spacing.lg),
                verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
            ) {
                // Agent execution mode
                val rawMode = agentModeField.stringOrNull().orEmpty()
                val modeEditable = agentModeField?.structuredEditable != false
                val selectedMode = if (modeEditable && rawMode in setOf("", "auto", "accept-edits", "plan")) rawMode else ""
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    Text(
                        text = stringResource(R.string.agclio_agy_permissions_execution_mode),
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (!modeEditable) {
                        DsHintBanner(text = stringResource(R.string.agclio_agy_permissions_nonstandard), tone = DsStatusTone.WARNING)
                    } else {
                        SettingsSegments(
                            options = listOf(
                                "" to stringResource(R.string.agclio_agy_permissions_default),
                                "auto" to stringResource(R.string.agclio_agy_permissions_auto),
                                "accept-edits" to stringResource(R.string.agclio_agy_permissions_edit_files),
                                "plan" to stringResource(R.string.agclio_agy_permissions_plan)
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
                                "auto" -> stringResource(R.string.agclio_agy_permissions_auto_detail)
                                "accept-edits" -> stringResource(R.string.agclio_agy_permissions_edit_detail)
                                "plan" -> stringResource(R.string.agclio_agy_permissions_plan_detail)
                                else -> stringResource(R.string.agclio_agy_permissions_default_detail)
                            },
                            style = AgclioDesign.typography.rowSubtitle,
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
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    Text(
                        text = stringResource(R.string.agclio_agy_permissions_tool_policy),
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (!toolPermEditable) {
                        DsHintBanner(text = stringResource(R.string.agclio_agy_permissions_nonstandard), tone = DsStatusTone.WARNING)
                    } else {
                        SettingsSegments(
                            options = listOf(
                                "request-review" to stringResource(R.string.agclio_agy_permissions_ask),
                                "proceed-in-sandbox" to stringResource(R.string.agclio_agy_permissions_sandbox),
                                "strict" to stringResource(R.string.agclio_agy_permissions_strict),
                                "always-proceed" to stringResource(R.string.agclio_agy_permissions_allow_always)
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
                                "proceed-in-sandbox" -> stringResource(R.string.agclio_agy_permissions_sandbox_detail)
                                "strict" -> stringResource(R.string.agclio_agy_permissions_strict_detail)
                                "always-proceed" -> stringResource(R.string.agclio_agy_permissions_allow_always_detail)
                                else -> if (rawToolPerm == null) stringResource(R.string.agclio_agy_permissions_ask_default_detail)
                                    else stringResource(R.string.agclio_agy_permissions_ask_detail)
                            },
                            style = AgclioDesign.typography.rowSubtitle,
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
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    Text(
                        text = stringResource(R.string.agclio_agy_permissions_artifact_review),
                        style = AgclioDesign.typography.rowTitle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (!artifactEditable) {
                        DsHintBanner(text = stringResource(R.string.agclio_agy_permissions_nonstandard), tone = DsStatusTone.WARNING)
                    } else {
                        SettingsSegments(
                            options = listOf(
                                "asks-for-review" to stringResource(R.string.agclio_agy_permissions_ask_always),
                                "agent-decides" to stringResource(R.string.agclio_agy_permissions_review_agent_decides),
                                "always-proceed" to stringResource(R.string.agclio_agy_permissions_auto)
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
                                "agent-decides" -> stringResource(R.string.agclio_agy_permissions_review_agent_detail)
                                "always-proceed" -> stringResource(R.string.agclio_agy_permissions_review_auto_detail)
                                else -> if (rawArtifact == null) stringResource(R.string.agclio_agy_permissions_review_default_detail)
                                    else stringResource(R.string.agclio_agy_permissions_review_ask_detail)
                            },
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    // 2. Sandbox, Access & Custom Rules (matches AGY Native CommandsSubScreen section 3)
    val totalRules = denyField.stringList().size + askField.stringList().size + allowField.stringList().size
    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
        DsSectionHeader(title = stringResource(R.string.agclio_agy_permissions_sandbox_rules))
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
                    title = stringResource(R.string.agclio_agy_permissions_terminal_sandbox),
                    subtitle = if (!sandboxEditable) stringResource(R.string.agclio_agy_permissions_nonstandard_short)
                        else if (sandboxOn) stringResource(R.string.agclio_agy_permissions_sandbox_on)
                        else stringResource(R.string.agclio_agy_permissions_sandbox_off),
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

                DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.lg))

                val nonWorkspaceOn = nonWorkspaceField.boolOrFalse()
                val nonWorkspaceEditable = nonWorkspaceField?.structuredEditable != false
                DsSettingsRow(
                    title = stringResource(R.string.agclio_agy_permissions_outside_workspace),
                    subtitle = if (!nonWorkspaceEditable) stringResource(R.string.agclio_agy_permissions_nonstandard_short)
                        else if (nonWorkspaceOn) stringResource(R.string.agclio_agy_permissions_outside_workspace_on)
                        else stringResource(R.string.agclio_agy_permissions_outside_workspace_off),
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

                DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.lg))

                val creditsOn = creditsField.boolOrFalse()
                val creditsEditable = creditsField?.structuredEditable != false
                DsSettingsRow(
                    title = stringResource(R.string.agclio_agy_permissions_credits),
                    subtitle = if (!creditsEditable) stringResource(R.string.agclio_agy_permissions_nonstandard_short)
                        else if (creditsOn) stringResource(R.string.agclio_agy_permissions_credits_on)
                        else stringResource(R.string.agclio_agy_permissions_credits_off),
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

                DsHairlineDivider(Modifier.padding(horizontal = AgclioDesign.spacing.lg))

                DsSettingsRow(
                    title = stringResource(R.string.agclio_agy_permissions_rule_list),
                    subtitle = stringResource(R.string.agclio_agy_permissions_rule_priority),
                    trailingText = stringResource(R.string.agclio_agy_permissions_rule_count, totalRules),
                    showChevron = true,
                    onClick = { showRulesPage = true }
                )
            }
        }
    }

    if (confirmCredits) {
        DsConfirmDialog(
            title = stringResource(R.string.agclio_agy_permissions_credits_confirm),
            message = stringResource(R.string.agclio_agy_permissions_credits_confirm_detail),
            confirmLabel = stringResource(R.string.agclio_agy_permissions_enable),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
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

    SettingsSubPage(title = stringResource(R.string.agclio_agy_permissions_rule_list), onBack = onBack) {
        Text(
            text = stringResource(R.string.agclio_agy_permissions_rules_detail),
            style = AgclioDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.agclio_agy_permissions_add_rule),
                icon = DsRoundedIcons.Add,
                expanded = addExpanded,
                onClick = { addExpanded = !addExpanded }
            )
        }

        DsExpandableContent(expanded = addExpanded) {
            SettingsContentCard {
                Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AGY_RULE_ACTIONS.forEach { (key, label) ->
                            DsPresetChip(
                                label = stringResource(label),
                                selected = action == key,
                                onClick = { action = key }
                            )
                        }
                    }

                    DsTextField(
                        value = target,
                        onValueChange = { target = it },
                        label = stringResource(R.string.agclio_agy_permissions_pattern, action),
                        placeholder = ruleActionPlaceholder(action),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    SettingsSegments(
                        options = listOf("allow" to stringResource(R.string.agclio_agy_permissions_allow), "ask" to stringResource(R.string.agclio_agy_permissions_ask), "deny" to stringResource(R.string.agclio_agy_permissions_deny)),
                        selected = decision,
                        onSelect = { decision = it }
                    )

                    val selectedField = fieldByKey[decision]
                    val canEditGroup = selectedField?.structuredEditable != false
                    val trimmed = target.trim()
                    val validTarget = trimmed.isNotBlank() && trimmed.none { it.isISOControl() }

                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        DsButton(
                            text = stringResource(R.string.agclio_agy_permissions_add),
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
            Triple("deny", stringResource(R.string.agclio_agy_permissions_deny_group), denyField),
            Triple("ask", stringResource(R.string.agclio_agy_permissions_ask_group), askField),
            Triple("allow", stringResource(R.string.agclio_agy_permissions_allow_group), allowField)
        )
        DsSettingsGroup(ruleGroups.size) { index ->
            val (key, title, field) = ruleGroups[index]
            val rules = field.stringList()
            val editable = field?.structuredEditable != false
            Column {
                DsSettingsRow(
                    title = title,
                    icon = DsRoundedIcons.Security,
                    trailingText = stringResource(R.string.agclio_agy_permissions_rule_count, rules.size),
                    expanded = key in expandedGroups,
                    onClick = {
                        expandedGroups = if (key in expandedGroups) expandedGroups - key else expandedGroups + key
                    }
                )
                DsExpandableContent(expanded = key in expandedGroups) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AgclioDesign.spacing.lg, vertical = AgclioDesign.spacing.sm),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (!editable) {
                            DsHintBanner(text = stringResource(R.string.agclio_agy_permissions_group_nonstandard), tone = DsStatusTone.WARNING)
                        } else if (rules.isEmpty()) {
                            Text(
                                text = stringResource(R.string.agclio_agy_permissions_rules_empty),
                                style = AgclioDesign.typography.rowSubtitle,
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
                                        style = AgclioDesign.typography.codeInline,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    DsIconButton(
                                        icon = DsRoundedIcons.Delete,
                                        label = stringResource(R.string.agclio_agy_permissions_delete_rule),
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
