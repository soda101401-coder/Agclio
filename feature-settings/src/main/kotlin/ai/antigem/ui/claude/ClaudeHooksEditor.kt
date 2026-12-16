package ai.antigem.ui.claude

import ai.antigem.core.resources.R
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.QuotaRed
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsEmptyStateKind
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsIconButton
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import ai.antigem.ui.designsystem.DsTopBarExpandCard
import ai.antigem.ui.designsystem.LocalDsScrollToTop
import ai.antigem.ui.settings.SettingsContentCard
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSegments
import ai.antigem.ui.settings.SettingsTopBarActions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.util.UUID

/** Standard Claude Code hook lifecycle events. Custom/unknown keys in settings.json are preserved too. */
val CLAUDE_STANDARD_HOOK_EVENTS: List<String> = listOf(
    "PreToolUse",
    "PostToolUse",
    "Notification",
    "Stop",
    "SubagentStop",
    "UserPromptSubmit",
    "SessionStart",
    "PreCompact",
)

private val hooksPrettyJson = Json { prettyPrint = true }

/**
 * Pure-Kotlin representation of a single Claude Code `"type": "command"` hook rule inside
 * `settings.json`'s `"hooks"` object.
 */
data class ClaudeHookRule(
    val id: String,
    val event: String,
    val matcher: String,
    val command: String,
    val timeoutSeconds: Int? = null,
)

private fun isCommandHookEntry(element: JsonElement): Boolean {
    if (element !is JsonObject) return false
    val type = (element["type"] as? JsonPrimitive)?.contentOrNull
    val command = (element["command"] as? JsonPrimitive)?.contentOrNull
    return type == "command" && (element["command"] as? JsonPrimitive)?.isString == true && !command.isNullOrBlank()
}

/**
 * Parses Claude Code's `settings.json` `"hooks"` JSON element into a flat list of editable
 * [ClaudeHookRule] entries. Standard and custom/unknown event keys are both parsed; non-command
 * hook entries (e.g. `prompt`, `http`) are skipped here and preserved by [buildClaudeHooksJson].
 */
fun parseClaudeHooksJson(hooksElement: JsonElement?): List<ClaudeHookRule> {
    val root = hooksElement as? JsonObject ?: return emptyList()
    val result = mutableListOf<ClaudeHookRule>()
    for ((event, eventValue) in root) {
        val matcherBlocks = eventValue as? JsonArray ?: continue
        matcherBlocks.forEachIndexed { blockIndex, blockElement ->
            val block = blockElement as? JsonObject ?: return@forEachIndexed
            val matcher = (block["matcher"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val innerHooks = block["hooks"] as? JsonArray ?: return@forEachIndexed
            innerHooks.forEachIndexed { hookIndex, hookElement ->
                if (!isCommandHookEntry(hookElement)) return@forEachIndexed
                val hookObj = hookElement as JsonObject
                val command = (hookObj["command"] as? JsonPrimitive)?.contentOrNull ?: return@forEachIndexed
                val timeout = (hookObj["timeout"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
                result += ClaudeHookRule(
                    id = "$event:$blockIndex:$hookIndex",
                    event = event,
                    matcher = matcher,
                    command = command,
                    timeoutSeconds = timeout,
                )
            }
        }
    }
    return result
}

/** Preserve order, duplicate matchers and opaque fields; edit known commands in their original slots. */
fun buildClaudeHooksJson(
    rules: List<ClaudeHookRule>,
    existing: JsonObject? = null,
): JsonObject {
    val pending = rules.filter { it.event.isNotBlank() && it.command.isNotBlank() }
        .associateByTo(linkedMapOf()) { it.id }
    val original = parseClaudeHooksJson(existing).associateBy { it.id }
    val raw = mutableMapOf<String, JsonObject>()
    val result = linkedMapOf<String, JsonElement>()
    fun serialize(rule: ClaudeHookRule): JsonObject {
        val fields = raw[rule.id].orEmpty().toMutableMap()
        fields["type"] = JsonPrimitive("command")
        fields["command"] = JsonPrimitive(rule.command)
        val timeout = rule.timeoutSeconds?.takeIf { it > 0 }
        if (timeout != original[rule.id]?.timeoutSeconds) {
            if (timeout == null) fields.remove("timeout") else fields["timeout"] = JsonPrimitive(timeout)
        }
        return JsonObject(fields)
    }

    for ((event, value) in existing.orEmpty()) {
        if (value !is JsonArray) {
            result[event] = value
            continue
        }
        val blocks = value.mapIndexedNotNull outer@{ blockIndex, block ->
            if (block !is JsonObject) return@outer block
            val hooks = block["hooks"] as? JsonArray ?: return@outer block
            val updated = hooks.mapIndexedNotNull inner@{ index, entry ->
                val id = "$event:$blockIndex:$index"
                val before = original[id] ?: return@inner entry
                raw[id] = entry as JsonObject
                val after = pending[id] ?: return@inner null
                if (after.event != event || after.matcher != before.matcher) return@inner null
                pending.remove(id)
                serialize(after)
            }
            if (updated.isEmpty() && hooks.isNotEmpty()) return@outer null
            JsonObject(block + ("hooks" to JsonArray(updated)))
        }
        if (blocks.isNotEmpty() || value.isEmpty()) result[event] = JsonArray(blocks)
    }
    for ((event, additions) in pending.values.groupBy { it.event }) {
        if (event in result && result[event] !is JsonArray) continue
        val blocks = additions.groupBy { it.matcher }.map { (matcher, items) ->
            buildJsonObject {
                if (matcher.isNotEmpty()) put("matcher", JsonPrimitive(matcher))
                put("hooks", JsonArray(items.map(::serialize)))
            }
        }
        result[event] = JsonArray((result[event] as? JsonArray).orEmpty() + blocks)
    }
    return JsonObject(result)
}

internal fun hasPreservedNonCommandEntries(existing: JsonObject?): Boolean {
    if (existing == null) return false
    return existing.values.any { value ->
        if (value !is JsonArray) return@any true
        value.any { entry ->
            if (entry !is JsonObject) return@any true
            val hooks = entry["hooks"] as? JsonArray ?: return@any true
            hooks.any { !isCommandHookEntry(it) } || entry.keys.any { it != "matcher" && it != "hooks" }
        }
    }
}

private enum class HookEditorMode {
    VISUAL,
    JSON,
}

@Composable
private fun claudeHookEventLabel(event: String): String = when (event) {
    "PreToolUse" -> stringResource(R.string.claude_hooks_event_pre_tool_use)
    "PostToolUse" -> stringResource(R.string.claude_hooks_event_post_tool_use)
    "Notification" -> stringResource(R.string.claude_hooks_event_notification)
    "Stop" -> stringResource(R.string.claude_hooks_event_stop)
    "SubagentStop" -> stringResource(R.string.claude_hooks_event_subagent_stop)
    "UserPromptSubmit" -> stringResource(R.string.claude_hooks_event_user_prompt_submit)
    "SessionStart" -> stringResource(R.string.claude_hooks_event_session_start)
    "PreCompact" -> stringResource(R.string.claude_hooks_event_pre_compact)
    else -> event
}

/**
 * Structured, event-grouped visual editor for Claude Code's `settings.json` `"hooks"` object,
 * with a segmented toggle to raw JSON editing for power users.
 */
@Composable
fun ClaudeStructuredHooksEditor(
    hooks: JsonElement?,
    saving: Boolean,
    onSave: (JsonObject) -> Unit,
    onReload: (() -> Unit)? = null,
) {
    val existingObject = hooks as? JsonObject
    val originalJson = remember(hooks) {
        hooksPrettyJson.encodeToString(JsonElement.serializer(), hooks ?: JsonObject(emptyMap()))
    }

    var mode by remember(hooks) {
        mutableStateOf(if (hooks == null || existingObject != null) HookEditorMode.VISUAL else HookEditorMode.JSON)
    }
    var workingBase by remember(hooks) { mutableStateOf(existingObject) }
    var rules by remember(hooks) { mutableStateOf(parseClaudeHooksJson(hooks)) }
    var jsonText by remember(hooks) { mutableStateOf(originalJson) }
    var jsonError by remember(hooks) { mutableStateOf<String?>(null) }

    var showAddCard by remember(hooks) { mutableStateOf(false) }
    var editingRule by remember(hooks) { mutableStateOf<ClaudeHookRule?>(null) }
    var deletingRule by remember(hooks) { mutableStateOf<ClaudeHookRule?>(null) }

    val jsonMustBeObjectMsg = stringResource(R.string.claude_hooks_json_must_be_object)
    val builtJson = remember(rules, workingBase) { buildClaudeHooksJson(rules, workingBase) }
    val conflictsWithUnknown = rules.any { rule ->
        workingBase?.get(rule.event)?.let { it !is JsonArray } == true
    }
    val visualDirty = builtJson != (existingObject ?: JsonObject(emptyMap()))
    val hasPreserved = remember(workingBase) { hasPreservedNonCommandEntries(workingBase) }
    val ruleCardExpanded = mode == HookEditorMode.VISUAL && (showAddCard || editingRule != null)

    if (mode == HookEditorMode.VISUAL) {
        SettingsTopBarActions {
            DsTopBarExpandButton(
                expanded = ruleCardExpanded,
                onToggle = {
                    if (ruleCardExpanded) {
                        showAddCard = false
                        editingRule = null
                    } else {
                        showAddCard = true
                    }
                },
                contentDescription = stringResource(R.string.claude_hooks_add_rule),
                enabled = !saving,
            )
        }
    }

    ClaudeHookRuleExpandCard(
        expanded = ruleCardExpanded,
        initial = editingRule,
        onDismiss = {
            showAddCard = false
            editingRule = null
        },
        onConfirm = { savedRule ->
            val target = editingRule
            rules = if (target == null) {
                rules + savedRule
            } else {
                rules.map { if (it.id == target.id) savedRule else it }
            }
            showAddCard = false
            editingRule = null
        },
    )

    SettingsSegments(
        options = listOf(
            HookEditorMode.VISUAL to stringResource(R.string.claude_hooks_mode_visual),
            HookEditorMode.JSON to stringResource(R.string.claude_hooks_mode_json),
        ),
        selected = mode,
        onSelect = { nextMode ->
            if (nextMode == mode || saving) return@SettingsSegments
            if (nextMode == HookEditorMode.JSON) {
                if (conflictsWithUnknown) return@SettingsSegments
                showAddCard = false
                editingRule = null
                jsonText = hooksPrettyJson.encodeToString(JsonObject.serializer(), builtJson)
                jsonError = null
                mode = HookEditorMode.JSON
            } else {
                val parsed = runCatching { Json.parseToJsonElement(jsonText) }.getOrElse {
                    jsonError = it.message ?: jsonMustBeObjectMsg
                    null
                }
                when (parsed) {
                    is JsonObject -> {
                        workingBase = parsed
                        rules = parseClaudeHooksJson(parsed)
                        jsonError = null
                        mode = HookEditorMode.VISUAL
                    }
                    null -> Unit
                    else -> {
                        jsonError = jsonMustBeObjectMsg
                    }
                }
            }
        },
    )

    if (mode == HookEditorMode.VISUAL) {
        if (rules.isEmpty()) {
            SettingsContentCard {
                DsEmptyState(
                    icon = DsRoundedIcons.Code,
                    title = stringResource(R.string.claude_hooks_empty_title),
                    subtitle = stringResource(R.string.claude_hooks_empty_subtitle),
                    kind = DsEmptyStateKind.INLINE,
                )
            }
            SettingsSection(title = stringResource(R.string.claude_hooks_templates_title)) {
                DsSettingsGroup(2) { index ->
                    when (index) {
                        0 -> DsSettingsRow(
                            title = stringResource(R.string.claude_hooks_template_bash_audit),
                            subtitle = stringResource(R.string.claude_hooks_template_bash_audit_desc),
                            icon = DsRoundedIcons.Terminal,
                            showChevron = true,
                            enabled = !saving,
                            onClick = {
                                rules = rules + ClaudeHookRule(
                                    id = UUID.randomUUID().toString(),
                                    event = "PreToolUse",
                                    matcher = "Bash",
                                    command = "echo \"[\$(date -Iseconds)] Bash tool invoked\" >> ~/.claude/bash-audit.log",
                                    timeoutSeconds = 10,
                                )
                            },
                        )
                        else -> DsSettingsRow(
                            title = stringResource(R.string.claude_hooks_template_stop_notify),
                            subtitle = stringResource(R.string.claude_hooks_template_stop_notify_desc),
                            icon = DsRoundedIcons.Notifications,
                            showChevron = true,
                            enabled = !saving,
                            onClick = {
                                rules = rules + ClaudeHookRule(
                                    id = UUID.randomUUID().toString(),
                                    event = "Stop",
                                    matcher = "",
                                    command = "echo \"Claude task completed at \$(date -Iseconds)\" >> ~/.claude/notifications.log",
                                    timeoutSeconds = 10,
                                )
                            },
                        )
                    }
                }
            }
        } else {
            val grouped = remember(rules) {
                val standardOrder = CLAUDE_STANDARD_HOOK_EVENTS.withIndex().associate { it.value to it.index }
                rules.groupBy { it.event }
                    .entries
                    .sortedWith(compareBy<Map.Entry<String, List<ClaudeHookRule>>> { standardOrder[it.key] ?: Int.MAX_VALUE }.thenBy { it.key })
            }

            grouped.forEach { (event, eventRules) ->
                SettingsContentCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = claudeHookEventLabel(event),
                            style = AgclioDesign.typography.rowTitle,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.claude_hooks_event_count, eventRules.size),
                            style = AgclioDesign.typography.rowSubtitle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    eventRules.forEachIndexed { idx, rule ->
                        if (idx > 0) {
                            Spacer(Modifier.height(AgclioDesign.spacing.xs))
                            DsHairlineDivider()
                            Spacer(Modifier.height(AgclioDesign.spacing.xs))
                        } else {
                            Spacer(Modifier.height(AgclioDesign.spacing.xs))
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                val matcherText = if (rule.matcher.isNotBlank()) {
                                    stringResource(R.string.claude_hooks_matcher_label, rule.matcher)
                                } else {
                                    stringResource(R.string.claude_hooks_matcher_all)
                                }
                                val metaParts = buildList {
                                    add(matcherText)
                                    rule.timeoutSeconds?.let {
                                        add(stringResource(R.string.claude_hooks_timeout_label, it))
                                    }
                                }
                                Text(
                                    text = metaParts.joinToString(" · "),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                SelectionContainer {
                                    Text(
                                        text = rule.command,
                                        style = AgclioDesign.typography.codeInline,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                            DsIconButton(
                                icon = DsRoundedIcons.Edit,
                                label = stringResource(R.string.claude_hooks_edit_rule),
                                enabled = !saving,
                                onClick = { showAddCard = false; editingRule = rule },
                            )
                            DsIconButton(
                                icon = DsRoundedIcons.Delete,
                                label = stringResource(R.string.claude_hooks_delete_rule),
                                tint = QuotaRed.copy(alpha = 0.8f),
                                enabled = !saving,
                                onClick = { deletingRule = rule },
                            )
                        }
                    }
                }
            }
        }

        if (conflictsWithUnknown) {
            DsHintBanner(text = stringResource(R.string.claude_hooks_event_conflict), tone = DsStatusTone.WARNING)
        }
        if (visualDirty) {
            DsHintBanner(
                text = stringResource(R.string.claude_hooks_unsaved_hint),
                tone = DsStatusTone.WARNING,
            )
        }
        if (hasPreserved) {
            Hint(stringResource(R.string.claude_hooks_preserved_hint))
        }

        DsButton(
            text = if (saving) stringResource(R.string.claude_hooks_saving) else stringResource(R.string.claude_hooks_save),
            kind = DsButtonKind.PRIMARY,
            enabled = !saving && visualDirty && !conflictsWithUnknown,
            loading = saving,
            onClick = { onSave(builtJson) },
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        SettingsContentCard {
            val events = (hooks as? JsonObject)?.keys.orEmpty()
            SectionTitle(stringResource(R.string.slash_hooks_label))
            Hint(if (events.isEmpty()) stringResource(R.string.claude_hooks_empty_title) else events.joinToString(" · "))
            DsTextField(
                value = jsonText,
                onValueChange = {
                    jsonText = it
                    jsonError = null
                },
                placeholder = "{ }",
                singleLine = false,
                minLines = 12,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 240.dp),
                isError = jsonError != null,
            )
            jsonError?.let {
                Text(
                    text = stringResource(R.string.claude_hooks_json_invalid, it),
                    color = QuotaRed,
                    style = AgclioDesign.typography.rowSubtitle,
                )
            }
            DsActionPair(
                secondaryLabel = stringResource(R.string.claude_hooks_reload),
                primaryLabel = stringResource(R.string.claude_hooks_validate_save),
                onSecondary = {
                    jsonText = originalJson
                    jsonError = null
                    onReload?.invoke()
                },
                onPrimary = {
                    val parsed = runCatching { Json.parseToJsonElement(jsonText) }.getOrElse {
                        jsonError = it.message ?: jsonMustBeObjectMsg
                        null
                    }
                    when (parsed) {
                        is JsonObject -> {
                            jsonError = null
                            onSave(parsed)
                        }
                        null -> Unit
                        else -> jsonError = jsonMustBeObjectMsg
                    }
                },
                primaryEnabled = !saving && jsonText != originalJson,
                secondaryEnabled = !saving,
            )
        }
    }

    deletingRule?.let { target ->
        DsConfirmDialog(
            title = stringResource(R.string.claude_hooks_delete_confirm_title),
            message = stringResource(R.string.claude_hooks_delete_confirm_message),
            confirmLabel = stringResource(R.string.claude_hooks_delete_rule),
            dismissLabel = stringResource(R.string.claude_hooks_dialog_cancel),
            destructive = true,
            onDismiss = { deletingRule = null },
            onConfirm = {
                rules = rules.filterNot { it.id == target.id }
                deletingRule = null
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ClaudeHookRuleExpandCard(
    expanded: Boolean,
    initial: ClaudeHookRule?,
    onDismiss: () -> Unit,
    onConfirm: (ClaudeHookRule) -> Unit,
) {
    var lastInitial by remember { mutableStateOf(initial) }
    var event by remember { mutableStateOf(CLAUDE_STANDARD_HOOK_EVENTS.first()) }
    var matcher by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    var timeoutText by remember { mutableStateOf("") }
    var validationError by remember { mutableStateOf<String?>(null) }
    val scrollToTop = LocalDsScrollToTop.current

    LaunchedEffect(expanded, initial?.id) {
        if (!expanded) return@LaunchedEffect
        val switchedWhileOpen = lastInitial?.id != initial?.id && initial != null
        lastInitial = initial
        event = initial?.event ?: CLAUDE_STANDARD_HOOK_EVENTS.first()
        matcher = initial?.matcher.orEmpty()
        command = initial?.command.orEmpty()
        timeoutText = initial?.timeoutSeconds?.toString().orEmpty()
        validationError = null
        if (switchedWhileOpen) scrollToTop?.invoke()
    }

    val displayInitial = if (expanded) initial else lastInitial
    val eventErr = stringResource(R.string.claude_hooks_field_event_error)
    val cmdErr = stringResource(R.string.claude_hooks_field_command_error)
    val timeoutErr = stringResource(R.string.claude_hooks_field_timeout_error)

    DsTopBarExpandCard(
        expanded = expanded,
        title = stringResource(
            if (displayInitial == null) R.string.claude_hooks_add_rule else R.string.claude_hooks_edit_rule
        ),
        label = "claude_hook_rule_expand_card",
    ) {
        DsTextField(
            value = event,
            onValueChange = {
                event = it
                validationError = null
            },
            label = stringResource(R.string.claude_hooks_field_event),
            placeholder = stringResource(R.string.claude_hooks_field_event_placeholder),
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CLAUDE_STANDARD_HOOK_EVENTS.forEach { preset ->
                DsButton(
                    text = preset,
                    kind = if (event.trim() == preset) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                    onClick = {
                        event = preset
                        validationError = null
                    },
                )
            }
        }
        DsTextField(
            value = matcher,
            onValueChange = { matcher = it },
            label = stringResource(R.string.claude_hooks_field_matcher),
            placeholder = stringResource(R.string.claude_hooks_field_matcher_placeholder),
            modifier = Modifier.fillMaxWidth(),
        )
        DsTextField(
            value = command,
            onValueChange = {
                command = it
                validationError = null
            },
            label = stringResource(R.string.claude_hooks_field_command),
            placeholder = stringResource(R.string.claude_hooks_field_command_placeholder),
            singleLine = false,
            minLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )
        DsTextField(
            value = timeoutText,
            onValueChange = {
                timeoutText = it
                validationError = null
            },
            label = stringResource(R.string.claude_hooks_field_timeout),
            placeholder = stringResource(R.string.claude_hooks_field_timeout_placeholder),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        validationError?.let { err ->
            Text(
                text = err,
                color = QuotaRed,
                style = AgclioDesign.typography.rowSubtitle,
            )
        }
        DsActionPair(
            secondaryLabel = stringResource(R.string.claude_hooks_dialog_cancel),
            primaryLabel = stringResource(R.string.claude_hooks_dialog_confirm),
            onSecondary = onDismiss,
            onPrimary = {
                val cleanEvent = event.trim()
                val cleanCmd = command
                val cleanTimeoutStr = timeoutText.trim()
                val parsedTimeout = if (cleanTimeoutStr.isEmpty()) {
                    null
                } else {
                    cleanTimeoutStr.toIntOrNull()?.takeIf { it > 0 }
                }
                when {
                    cleanEvent.isEmpty() -> validationError = eventErr
                    cleanCmd.isBlank() -> validationError = cmdErr
                    cleanTimeoutStr.isNotEmpty() && parsedTimeout == null -> validationError = timeoutErr
                    else -> {
                        onConfirm(
                            ClaudeHookRule(
                                id = initial?.id ?: UUID.randomUUID().toString(),
                                event = cleanEvent,
                                matcher = matcher.trim(),
                                command = cleanCmd,
                                timeoutSeconds = parsedTimeout,
                            )
                        )
                    }
                }
            },
        )
    }
}
