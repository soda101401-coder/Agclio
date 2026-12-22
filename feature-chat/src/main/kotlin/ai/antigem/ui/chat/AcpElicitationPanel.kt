package ai.antigem.ui.chat

import ai.antigem.core.resources.R
import ai.antigem.data.agent.acp.AcpChatBackend
import ai.antigem.data.agent.acp.AcpElicitationForm
import ai.antigem.theme.AgclioDesign
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.AnimatedVisibility
import ai.antigem.theme.AppMotion
import ai.antigem.theme.chatContentColors
import ai.antigem.ui.components.AgentRequestFrame
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.*
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.expandHorizontally

@Composable
internal fun AcpElicitationPanel(
    request: AcpChatBackend.Elicitation,
    attributedSessionId: String? = null,
    onAnswer: (String, JsonObject?) -> Boolean,
) {
    val url = request.urlRequest
    val attribution = request.agentName.takeIf { it.isNotBlank() }.orEmpty()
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
        title = stringResource(R.string.agclio_chat_eli_browser_title),
        subtitle = attribution.takeIf { it.isNotBlank() },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
        icon = DsRoundedIcons.Globe,
        tone = DsStatusTone.NEUTRAL,
        iconColor = chatContentColors().interaction,
        headerTrailing = {
            DsIconButton(
                icon = DsRoundedIcons.Close,
                label = stringResource(R.string.accounts_ui_cancel),
                onClick = { answer("cancel") },
                enabled = !submitted
            )
        },
        actions = {
            DsActionPair(
                secondaryLabel = stringResource(R.string.agclio_chat_approval_decline),
                primaryLabel = stringResource(R.string.agclio_chat_eli_allow_open),
                onSecondary = { answer("decline") },
                onPrimary = { answer("accept") },
                primaryEnabled = !submitted,
                secondaryEnabled = !submitted,
                primaryLoading = submitted
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 320.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
        ) {
            if (url.message.isNotBlank()) {
                Text(
                    text = url.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            DsInsetBlock(
                modifier = Modifier.fillMaxWidth(),
                radius = AgclioDesign.radii.md
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    if (url.host.isNotBlank()) {
                        Text(
                            text = url.host,
                            style = AgclioDesign.typography.rowTitle,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Text(
                        text = url.url,
                        style = AgclioDesign.typography.codeInline,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (url.warning) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xs)
                ) {
                    Icon(
                        imageVector = DsRoundedIcons.Warning,
                        contentDescription = null,
                        tint = dsStatusContentColor(DsStatusTone.DANGER),
                        modifier = Modifier.size(AgclioDesign.iconSizes.sm)
                    )
                    Text(
                        text = stringResource(R.string.agclio_chat_eli_check_domain),
                        color = dsStatusContentColor(DsStatusTone.DANGER),
                        style = AgclioDesign.typography.rowSubtitle
                    )
                }
            }
            Text(
                text = stringResource(R.string.agclio_chat_eli_browser_note),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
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

    val resolvedTitle = form.title?.trim()?.takeIf { it.isNotEmpty() }
        ?: stringResource(R.string.choice_questionnaire_card_request_title)
    val resolvedSubtitle = listOfNotNull(attribution, form.message, form.description)
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.equals(resolvedTitle, ignoreCase = true) }
        .distinct()
        .joinToString("\n")
        .takeIf { it.isNotBlank() }

    AgentRequestFrame(
        title = resolvedTitle,
        subtitle = resolvedSubtitle,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xs),
        icon = DsRoundedIcons.Help,
        tone = DsStatusTone.NEUTRAL,
        iconColor = chatContentColors().interaction,
        headerTrailing = if (!nativeCancelOnly) {
            {
                DsIconButton(
                    icon = DsRoundedIcons.Close,
                    label = stringResource(R.string.accounts_ui_cancel),
                    onClick = { answer("cancel") },
                    enabled = !submitted
                )
            }
        } else null,
        actions = {
            DsActionPair(
                secondaryLabel = if (nativeCancelOnly) stringResource(R.string.accounts_ui_cancel) else stringResource(R.string.agclio_chat_approval_decline),
                primaryLabel = stringResource(R.string.agent_question_panel_submit),
                onSecondary = { answer(if (nativeCancelOnly) "cancel" else "decline") },
                onPrimary = { answer("accept") },
                primaryEnabled = valid && !submitted,
                secondaryEnabled = !submitted,
                primaryLoading = submitted
            )
        }
    ) {
        val visibleFields = fields.filter { !it.hidden && it.active(content) }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.md)
        ) {
            visibleFields.forEachIndexed { index, field ->
                if (index > 0) DsHairlineDivider()
                key(field.id) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                    ) {
                        val canClear = !field.required && (values.containsKey(field.id) || textStates.containsKey(field.id))
                        val showFieldTitle = visibleFields.size > 1 ||
                            !field.title.trim().equals(resolvedTitle, ignoreCase = true)
                        if (showFieldTitle || canClear) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                            ) {
                                if (showFieldTitle) {
                                    Text(
                                        text = field.title + if (field.required) " *" else "",
                                        style = AgclioDesign.typography.sectionTitle,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f)
                                    )
                                } else {
                                    Spacer(Modifier.weight(1f))
                                }
                                if (canClear) {
                                    DsButton(
                                        text = stringResource(R.string.agclio_chat_eli_leave_blank),
                                        enabled = !submitted,
                                        kind = DsButtonKind.TEXT,
                                        size = DsButtonSize.COMPACT,
                                        onClick = {
                                            values.remove(field.id)
                                            textStates.remove(field.id)
                                        }
                                    )
                                }
                            }
                        }
                        field.description?.trim()?.takeIf {
                            it.isNotEmpty() && !it.equals(resolvedSubtitle, ignoreCase = true)
                        }?.let { desc ->
                            Text(
                                text = desc,
                                style = AgclioDesign.typography.rowSubtitle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (field.type == "external") {
                            val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
                            val url = field.externalUrl
                            if (url != null && runCatching {
                                    java.net.URI(url).scheme?.lowercase() in setOf("http", "https")
                                }.getOrDefault(false)
                            ) {
                                DsButton(
                                    text = stringResource(R.string.agclio_chat_eli_open_link),
                                    enabled = !submitted,
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT,
                                    onClick = { runCatching { uriHandler.openUri(url) } }
                                )
                            }
                            val checked = values[field.id] == JsonPrimitive(true)
                            DsInsetBlock(modifier = Modifier.fillMaxWidth(), radius = AgclioDesign.radii.md) {
                                ElicitationChoiceRow(
                                    label = stringResource(R.string.agclio_chat_eli_external_done),
                                    description = null,
                                    selected = checked,
                                    multi = true,
                                    enabled = !submitted,
                                    onClick = {
                                        if (checked) values.remove(field.id) else values[field.id] = JsonPrimitive(true)
                                    }
                                )
                            }
                        } else if (field.type == "array" || field.choices.isNotEmpty()) {
                            val selected = when (val v = values[field.id]) {
                                is JsonArray -> v.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
                                is JsonPrimitive -> setOf(v.content)
                                else -> emptySet()
                            }
                            val multiple = field.type == "array"
                            val extra = if (field.custom) {
                                selected.filter { value -> field.choices.none { it.value == value } }
                            } else emptyList()
                            val hasRows = field.choices.isNotEmpty() || (multiple && extra.isNotEmpty())
                            if (hasRows) {
                                val entries = buildList {
                                    field.choices.forEach { choice ->
                                        val checked = choice.value in selected
                                        add(
                                            Triple(choice.title, choice.description, checked) to {
                                                if (multiple) {
                                                    val next = if (checked) selected - choice.value else selected + choice.value
                                                    val ordered = if (field.custom) next.toList()
                                                    else field.choices.filter { it.value in next }.map { it.value }
                                                    values[field.id] = JsonArray(ordered.map { JsonPrimitive(it) })
                                                } else {
                                                    textStates.remove(field.id)
                                                    values[field.id] = JsonPrimitive(choice.value)
                                                }
                                            }
                                        )
                                    }
                                    if (multiple) {
                                        extra.forEach { value ->
                                            add(
                                                Triple(value, null as String?, true) to {
                                                    values[field.id] = JsonArray((selected - value).map { JsonPrimitive(it) })
                                                }
                                            )
                                        }
                                    }
                                }
                                val useTwoCol = entries.size in 2..6 &&
                                    entries.all { (meta, _) -> meta.second.isNullOrBlank() && meta.first.trim().length <= 18 }
                                Column(
                                    modifier = if (multiple) Modifier.fillMaxWidth()
                                    else Modifier.fillMaxWidth().selectableGroup(),
                                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                                ) {
                                    if (useTwoCol) {
                                        entries.chunked(2).forEach { pair ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                                            ) {
                                                pair.forEach { (meta, onPick) ->
                                                    ElicitationChoiceRow(
                                                        label = meta.first,
                                                        description = meta.second,
                                                        selected = meta.third,
                                                        multi = multiple,
                                                        enabled = !submitted,
                                                        modifier = Modifier.weight(1f),
                                                        onClick = onPick
                                                    )
                                                }
                                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                                            }
                                        }
                                    } else {
                                        entries.forEach { (meta, onPick) ->
                                            ElicitationChoiceRow(
                                                label = meta.first,
                                                description = meta.second,
                                                selected = meta.third,
                                                multi = multiple,
                                                enabled = !submitted,
                                                onClick = onPick
                                            )
                                        }
                                    }
                                }
                            }
                            if (field.custom) {
                                val raw = textStates[field.id] ?: if (multiple) "" else extra.firstOrNull().orEmpty()
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                                ) {
                                    DsTextField(
                                        value = raw,
                                        enabled = !submitted,
                                        placeholder = field.placeholder ?: stringResource(R.string.agclio_ui_custom),
                                        modifier = Modifier.weight(1f),
                                        onValueChange = { next ->
                                            if (multiple) {
                                                textStates[field.id] = next
                                            } else if (next.isEmpty()) {
                                                textStates.remove(field.id)
                                                values.remove(field.id)
                                            } else {
                                                textStates[field.id] = next
                                                values[field.id] = JsonPrimitive(next)
                                            }
                                        }
                                    )
                                    if (multiple) {
                                        DsButton(
                                            text = stringResource(R.string.browser_screen_add),
                                            enabled = !submitted && raw.isNotBlank(),
                                            kind = DsButtonKind.SECONDARY,
                                            size = DsButtonSize.COMPACT,
                                            onClick = {
                                                values[field.id] = JsonArray((selected + raw).map { JsonPrimitive(it) })
                                                textStates.remove(field.id)
                                            }
                                        )
                                    }
                                }
                            }
                        } else if (field.type == "boolean") {
                            Row(
                                modifier = Modifier.fillMaxWidth().selectableGroup(),
                                horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                            ) {
                                listOf(true, false).forEach { choice ->
                                    val selected = values[field.id] == JsonPrimitive(choice)
                                    ElicitationChoiceRow(
                                        label = stringResource(if (choice) R.string.agclio_chat_eli_yes else R.string.agclio_chat_eli_no),
                                        description = null,
                                        selected = selected,
                                        multi = false,
                                        enabled = !submitted,
                                        modifier = Modifier.weight(1f),
                                        onClick = { values[field.id] = JsonPrimitive(choice) }
                                    )
                                }
                            }
                        } else {
                            val raw = textStates[field.id] ?: (values[field.id] as? JsonPrimitive)?.content.orEmpty()
                            DsTextField(
                                value = raw,
                                enabled = !submitted,
                                placeholder = field.placeholder ?: field.title,
                                isError = raw.isNotEmpty() && values[field.id]?.let(field::accepts) != true,
                                modifier = Modifier.fillMaxWidth(),
                                onValueChange = { next ->
                                    textStates[field.id] = next
                                    val value = when (field.type) {
                                        "integer" -> next.toLongOrNull()?.let { JsonPrimitive(it) }
                                        "number" -> next.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { JsonPrimitive(it) }
                                        else -> JsonPrimitive(next)
                                    }
                                    if (value != null && field.accepts(value)) values[field.id] = value
                                    else values.remove(field.id)
                                }
                            )
                        }
                    }
                }
            }
            Text(
                text = stringResource(R.string.agclio_chat_eli_no_credentials),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** Modern adaptive choice chip (Plan D): high-contrast inverted fill + animated trailing check. */
@Composable
private fun ElicitationChoiceRow(
    label: String,
    description: String?,
    selected: Boolean,
    multi: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val reduced = AgclioDesign.reducedMotion
    val bg by animateColorAsState(
        targetValue = if (selected) dsHighContrastFill() else colors.surfaceVariant,
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
        label = "elicitation_chip_fill"
    )
    val titleColor by animateColorAsState(
        targetValue = if (selected) {
            colors.onPrimary.copy(alpha = if (enabled) 1f else AgclioDesign.alpha.disabled)
        } else {
            colors.onSurface.copy(alpha = if (enabled) 1f else AgclioDesign.alpha.disabled)
        },
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
        label = "elicitation_chip_title"
    )
    val subtitleColor by animateColorAsState(
        targetValue = if (selected) {
            colors.onPrimary.copy(alpha = AgclioDesign.alpha.secondaryText)
        } else {
            colors.onSurfaceVariant
        },
        animationSpec = AppMotion.standardTween(AppMotion.Durations.FAST, reduced),
        label = "elicitation_chip_subtitle"
    )
    val interaction = remember { MutableInteractionSource() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(AgclioDesign.radii.md))
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                enabled = enabled,
                role = if (multi) Role.Checkbox else Role.RadioButton,
                onClick = onClick
            )
            .semantics {
                if (multi) toggleableState = ToggleableState(selected)
                else this.selected = selected
            }
            .heightIn(min = 44.dp)
            .padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.xxs)
        ) {
            Text(
                text = label,
                style = AgclioDesign.typography.rowTitle.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                ),
                color = titleColor
            )
            description?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = it,
                    style = AgclioDesign.typography.rowSubtitle,
                    color = subtitleColor
                )
            }
        }
        AnimatedVisibility(
            visible = selected,
            enter = AppMotion.Transitions.selectionEnter(reduced) +
                expandHorizontally(AppMotion.Springs.disclosureSize(reduced), expandFrom = Alignment.End),
            exit = AppMotion.Transitions.selectionExit(reduced) +
                shrinkHorizontally(AppMotion.Springs.disclosureSize(reduced), shrinkTowards = Alignment.End)
        ) {
            Icon(
                imageVector = DsRoundedIcons.Check,
                contentDescription = null,
                tint = titleColor,
                modifier = Modifier
                    .padding(start = AgclioDesign.spacing.sm)
                    .size(AgclioDesign.iconSizes.sm)
            )
        }
    }
}
