package ai.antigem.ui.agents

import ai.antigem.theme.AppColors
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import ai.antigem.core.resources.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AntiGemDesign
import ai.antigem.theme.isAppInDarkTheme
import ai.antigem.ui.components.MarkdownContent
import ai.antigem.ui.components.label
import ai.antigem.ui.designsystem.DsPrimaryPillButton
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.designsystem.dsHighContrastFill
import ai.antigem.ui.designsystem.dsOnHighContrastFill
import ai.antigem.ui.designsystem.dsSoftSelectedFill

private val AllowGreen: androidx.compose.ui.graphics.Color get() = ai.antigem.theme.AppColors.success
private val DenyRed: androidx.compose.ui.graphics.Color get() = ai.antigem.theme.AppColors.danger

class ApprovalChoice(val label: String, val description: String? = null, val onClick: () -> Unit)

/** One permission request in the approval panel, whichever agent asked. */
class ApprovalItem(
    val key: String,
    val agent: AgentKind,
    val icon: ImageVector,
    val title: String,
    /** Tool name or short context under the title. */
    val subtitle: String? = null,
    /** File path, URL or host the request is about. */
    val target: String? = null,
    /** Monospace body; lines starting with "+ " / "- " are colored as a diff. */
    val preview: String? = null,
    /** Markdown body (a plan to review). */
    val markdown: String? = null,
    /** Why the agent is asking (shown under the preview). */
    val reason: String? = null,
    val primary: ApprovalChoice?,
    /** Extra full-width choices (plan approval). */
    val secondary: List<ApprovalChoice> = emptyList(),
    /** "Always allow…" menu. */
    val always: List<ApprovalChoice> = emptyList(),
    val denyLabel: String? = null,
    val denyPlaceholder: String? = null,
    val directActions: List<ApprovalChoice>? = null,
    val onDeny: (feedback: String?) -> Unit
) {
    fun disabled(): ApprovalItem = ApprovalItem(
        key, agent, icon, title, subtitle, target, preview, markdown, reason,
        primary?.disabled(), secondary.map { it.disabled() }, always.map { it.disabled() },
        denyLabel, denyPlaceholder, directActions?.map { it.disabled() }, onDeny = {},
    )

    private fun ApprovalChoice.disabled() = ApprovalChoice(label, description) {}
}

/**
 * Approval panel docked above the input. Shows one request at a time (the oldest), with allow / always allow /
 * deny-with-feedback; with several waiting, a counter and allow-all / deny-all.
 */
@Composable
fun AgentApprovalPanel(
    items: List<ApprovalItem>,
    modifier: Modifier = Modifier,
    onAllowAll: (() -> Unit)? = null,
    onDenyAll: (() -> Unit)? = null,
    interactive: Boolean = true,
) {
    val item = items.firstOrNull() ?: return
    val pulseScale = remember { Animatable(1f) }
    val reducedMotion = LocalReducedMotion.current
    LaunchedEffect(item.key, reducedMotion) {
        if (reducedMotion) {
            pulseScale.snapTo(1f)
        } else {
            pulseScale.snapTo(0.985f)
            pulseScale.animateTo(1.015f, AppMotion.standardTween(AppMotion.Durations.MICRO))
            pulseScale.animateTo(1f, AppMotion.Springs.gentle())
        }
    }
    val isDark = isAppInDarkTheme()
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .graphicsLayer {
                scaleX = pulseScale.value
                scaleY = pulseScale.value
                transformOrigin = TransformOrigin(0.5f, 1f)
            },
        shape = RoundedCornerShape(AntiGemDesign.radii.cardGroup),
        color = dsGroupedCardColor(),
        border = BorderStroke(
            AntiGemDesign.borders.hairline,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.55f else 0.35f)
        ),
        shadowElevation = if (isDark) 0.dp else 4.dp
    ) {
        AnimatedContent(targetState = item, contentKey = { it.key }, transitionSpec = {
            fadeIn(AppMotion.standardTween(AppMotion.Durations.FAST, reducedMotion)) togetherWith
                fadeOut(AppMotion.standardTween(AppMotion.Durations.MICRO, reducedMotion))
        }, label = "approval") { current ->
            key(current.key) {
                val canAnswer = interactive && current.key == item.key
                ApprovalBody(
                    item = if (canAnswer) item else current.disabled(),
                    count = items.size,
                    onAllowAll = onAllowAll.takeIf { canAnswer },
                    onDenyAll = onDenyAll.takeIf { canAnswer },
                )
            }
        }
    }
}

@Composable
private fun ApprovalBody(item: ApprovalItem, count: Int, onAllowAll: (() -> Unit)?, onDenyAll: (() -> Unit)?) {
    val accent = AppColors.primary
    var denying by remember { mutableStateOf(false) }
    val denyLabel = item.denyLabel ?: stringResource(R.string.mini_app_ui_deny)
    val denyPlaceholder = item.denyPlaceholder ?: stringResource(R.string.main_ui_tell_the_agent_what_to_do_instead)
    var feedback by remember { mutableStateOf("") }
    var alwaysMenu by remember { mutableStateOf(false) }
    var overflow by remember { mutableStateOf(false) }

    Column(Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp)) {
        // Restrained header: clean typography without loud tinted icon boxes
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(item.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Text(
                    listOfNotNull(item.agent.label(), item.subtitle).joinToString(" · "),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (count > 1) {
                Text(
                    stringResource(R.string.agent_approval_panel_1_of, count.toString()),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                )
            }
            if (count > 1 && (onAllowAll != null || onDenyAll != null)) {
                Box {
                    IconButton(onClick = { overflow = true }, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Outlined.MoreVert, stringResource(R.string.text_selection_more), tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), modifier = Modifier.size(18.dp))
                    }
                    DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                        onAllowAll?.let {
                            DropdownMenuItem(text = { Text(stringResource(R.string.agent_approval_panel_allow_all, count.toString())) }, onClick = {
                                overflow = false
                                it()
                            })
                        }
                        onDenyAll?.let {
                            DropdownMenuItem(text = { Text(stringResource(R.string.agent_approval_panel_deny_all, count.toString()), color = DenyRed) }, onClick = {
                                overflow = false
                                it()
                            })
                        }
                    }
                }
            } else {
                Spacer(Modifier.width(6.dp))
            }
        }

        Column(Modifier.padding(end = 6.dp)) {
            item.target?.let {
                Spacer(Modifier.height(8.dp))
                Text(
                    it,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!item.preview.isNullOrBlank()) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        previewText(item.preview),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.heightIn(max = 170.dp).verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }
            }
            if (!item.markdown.isNullOrBlank()) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.04f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()).padding(10.dp)) {
                        MarkdownContent(content = item.markdown)
                    }
                }
            }
            item.reason?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
            }

            Spacer(Modifier.height(10.dp))
            item.directActions?.let { actions ->
                actions.forEach { choice ->
                    OutlinedButton(
                        onClick = choice.onClick,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                    ) { Text(choice.label) }
                }
                return@Column
            }
            val primary = item.primary ?: return@Column
            if (denying) {
                OutlinedTextField(
                    value = feedback,
                    onValueChange = { feedback = it },
                    placeholder = { Text(denyPlaceholder, fontSize = 12.5.sp) },
                    textStyle = MaterialTheme.typography.bodyMedium,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 4
                )
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { denying = false }) { Text(stringResource(R.string.agent_approval_panel_back)) }
                    Spacer(Modifier.width(6.dp))
                    Button(
                        onClick = { item.onDeny(feedback.trim().ifBlank { null }) },
                        colors = ButtonDefaults.buttonColors(containerColor = if (item.secondary.isEmpty()) DenyRed else accent),
                        shape = RoundedCornerShape(12.dp)
                    ) { Text(denyLabel, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
                }
                return@Column
            }

            if (item.secondary.isNotEmpty()) {
                // plan review: stacked choices
                Button(
                    onClick = primary.onClick,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = dsHighContrastFill(),
                        contentColor = dsOnHighContrastFill()
                    )
                ) { Text(primary.label, fontWeight = FontWeight.SemiBold) }
                item.secondary.forEach { choice ->
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(onClick = choice.onClick, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(AntiGemDesign.radii.pill)) {
                        Text(choice.label, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
                TextButton(onClick = { denying = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("$denyLabel…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                return@Column
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    onClick = { denying = true },
                    shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                    color = dsSoftSelectedFill()
                ) {
                    Text(
                        denyLabel,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp)
                    )
                }
                Spacer(Modifier.weight(1f))
                if (item.always.isNotEmpty()) {
                    Box {
                        Surface(
                            onClick = { alwaysMenu = true },
                            shape = RoundedCornerShape(AntiGemDesign.radii.pill),
                            color = dsSoftSelectedFill()
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 14.dp, end = 10.dp, top = 9.dp, bottom = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(stringResource(R.string.agent_approval_panel_always), fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
                                Icon(Icons.Outlined.ExpandMore, null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        DropdownMenu(expanded = alwaysMenu, onDismissRequest = { alwaysMenu = false }) {
                            item.always.forEach { choice ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(choice.label, fontSize = 13.5.sp)
                                            choice.description?.let { Text(it, fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                        }
                                    },
                                    onClick = {
                                        alwaysMenu = false
                                        choice.onClick()
                                    }
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                }
                DsPrimaryPillButton(
                    text = primary.label,
                    onClick = primary.onClick
                )
            }
        }
    }
}

private fun previewText(raw: String): AnnotatedString = buildAnnotatedString {
    raw.lines().forEachIndexed { i, line ->
        if (i > 0) append('\n')
        when {
            line.startsWith("+ ") -> withStyle(SpanStyle(color = AllowGreen)) { append(line) }
            line.startsWith("- ") -> withStyle(SpanStyle(color = DenyRed)) { append(line) }
            line.startsWith("$ ") -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(line) }
            line.startsWith("# ") -> withStyle(SpanStyle(color = ai.antigem.theme.AppColors.textSecondary)) { append(line) }
            else -> append(line)
        }
    }
}
