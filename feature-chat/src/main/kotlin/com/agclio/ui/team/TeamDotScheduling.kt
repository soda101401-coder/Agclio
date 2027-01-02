package com.agclio.ui.team

import com.agclio.core.resources.R
import com.agclio.data.agent.team.dotVisibleReply
import com.agclio.data.automation.AutomationEngine
import com.agclio.data.automation.AutomationScheduleType
import com.agclio.data.automation.LocalAutomationScheduler
import com.agclio.data.automation.LocalAutomationTask
import com.agclio.data.local.AgentPersistentStorage
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.AgentKind
import com.agclio.ui.designsystem.DsConfirmDialog
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.ResolverStyle
import java.util.Locale

private const val SCHEDULE_FENCE = "```agclio-schedule"
private const val SCHEDULE_END = "```"
private val scheduleDailyTime = DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(ResolverStyle.STRICT)

internal data class DotScheduleContext(
    val runtimeId: String,
    val profile: String,
    val home: String,
    val engine: AutomationEngine,
    val zone: ZoneId,
    val nonce: String
) {
    fun prompt(userText: String, now: Long, workProfile: DotWorkProfile? = null): String = """
        [Agclio Dot scheduling]
        When the latest user explicitly asks to schedule a local task, propose it through the app.
        Do not use shell commands or external services to schedule it. Do not say it was saved.
        Reply with exactly one fenced JSON object starting with $SCHEDULE_FENCE and ending with $SCHEDULE_END.
        Include "request": "$nonce", "name", "prompt" (self-contained task instructions), and "type".
        For "type": "interval" include "minutes" (at least 5). Ask if the recurrence timing is unclear.
        For "type": "daily" include "time" in HH:mm local time.
        For "type": "once" use "delay_minutes" for a positive relative delay (minutes), or "at" as a future local ISO date and time (YYYY-MM-DDTHH:mm), not both.
        Include "run_now": true only if the user asked to also run the recurring task immediately.
        Include "require_wifi", "require_charging", or "notify_only_on_issue" as true only when explicitly requested.
        Include "directory" only for an absolute Linux project path supplied by the user.
        ${if (workProfile == DotWorkProfile.PURE_CHAT) "If directory is omitted, Agclio uses its configured default directory." else "Default directory: $home."} Execution engine: ${engine.displayName}.
        Local clock: ${Instant.ofEpochMilli(now).atZone(zone)}.
        Ask for clarification if a referenced project cannot be identified. For unrelated requests,
        respond normally. Agclio asks the user to approve the proposal before saving it.
        [/Agclio Dot scheduling]

        $userText
    """.trimIndent()
}

internal fun dotScheduleContext(context: Context, agent: AgentKind, nonce: String): DotScheduleContext? {
    if (AuthPreferences.isRemoteEndpoint()) return null
    val runtime = RuntimeEnvironments.current(context)
    if (!runtime.isInstalled || RuntimeEnvironments.independentDistro(runtime) == null) return null
    val engine = when (agent) {
        AgentKind.CODEX -> AutomationEngine.CODEX
        AgentKind.AGY -> AutomationEngine.AGY
        AgentKind.CLAUDE -> AutomationEngine.CLAUDE
        AgentKind.OPENCODE -> AutomationEngine.OPENCODE
        AgentKind.DSH -> AutomationEngine.DSH
    }
    return DotScheduleContext(runtime.id, AgentPersistentStorage.activeProfile(context), runtime.homePath,
        engine, ZoneId.systemDefault(), nonce)
}

internal fun isDotScheduleReply(raw: String, streaming: Boolean = false): Boolean {
    val text = dotVisibleReply(raw, streaming).trimStart()
    return text.startsWith(SCHEDULE_FENCE) ||
        (streaming && text.isNotEmpty() && SCHEDULE_FENCE.startsWith(text))
}

internal data class DotScheduleDraft(val task: LocalAutomationTask, val runImmediately: Boolean)

internal fun parseDotScheduleReply(raw: String, context: DotScheduleContext, now: Long): DotScheduleDraft? {
    val text = dotVisibleReply(raw).trim().replace("\r\n", "\n")
    if (!text.startsWith("$SCHEDULE_FENCE\n") || !text.endsWith("\n$SCHEDULE_END") || text.length > 20_000) return null
    return runCatching {
        val payload = Json.parseToJsonElement(text.removePrefix("$SCHEDULE_FENCE\n").removeSuffix("\n$SCHEDULE_END")) as JsonObject
        fun string(key: String): String? = (payload[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        require(string("request") == context.nonce)
        val name = string("name").orEmpty()
        val prompt = string("prompt").orEmpty()
        val directory = string("directory").orEmpty().ifEmpty { context.home }
        require(name.length in 1..120 && name.none(Char::isISOControl))
        require(prompt.length in 1..8_000 && !prompt.startsWith("-") && '\u0000' !in prompt)
        require(directory.startsWith("/") && directory.none(Char::isISOControl))
        val type = AutomationScheduleType.entries.single { it.id == string("type") }
        fun flag(key: String): Boolean = payload[key]?.let {
            checkNotNull((it as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull)
        } ?: false
        val immediately = flag("run_now")
        val minutes = if (type == AutomationScheduleType.INTERVAL) {
            val value = payload["minutes"]?.let {
                checkNotNull((it as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull)
            } ?: 60
            require(value in LocalAutomationTask.MIN_INTERVAL_MINUTES..9_999)
            value
        } else 60
        val time = if (type == AutomationScheduleType.DAILY) {
            LocalTime.parse(string("time"), scheduleDailyTime)
        } else LocalTime.MIDNIGHT
        val onceAt = if (type == AutomationScheduleType.ONCE) {
            require(!immediately)
            val delay = payload["delay_minutes"]
            if (delay != null) {
                require(!payload.containsKey("at"))
                val minutes = checkNotNull((delay as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull)
                require(minutes > 0)
                Math.addExact(now, Math.multiplyExact(minutes.toLong(), 60_000L))
            } else {
                val local = LocalDateTime.parse(string("at"))
                val offset = context.zone.rules.getValidOffsets(local).single()
                local.toInstant(offset).toEpochMilli().also { require(it > now) }
            }
        } else 0L
        DotScheduleDraft(
            LocalAutomationTask(name = name, prompt = prompt, engine = context.engine, workingDir = directory,
                scheduleType = type, intervalMinutes = minutes, dailyHour = time.hour,
                dailyMinute = time.minute, onceAtMs = onceAt,
                requireWifi = flag("require_wifi"), requireCharging = flag("require_charging"),
                notifyOnlyOnIssue = flag("notify_only_on_issue")),
            immediately
        )
    }.getOrNull()
}

internal data class DotScheduleProposal(
    val context: DotScheduleContext,
    val draft: DotScheduleDraft,
    val threadId: String,
    val messageId: String
)

internal fun TeamDotController.resolveScheduleProposal(proposal: DotScheduleProposal, approved: Boolean) {
    if ((approved && convStore.activeThreadId.value != proposal.threadId) ||
        !scheduleProposal.compareAndSet(proposal, null)) return
    if (!approved) {
        publishScheduleReceipt(proposal, appContext.getString(R.string.team_dot_schedule_cancelled))
        return
    }
    scope.launch {
        val text = try {
            check(!AuthPreferences.isRemoteEndpoint() && ZoneId.systemDefault() == proposal.context.zone)
            val saved = LocalAutomationScheduler.createTask(
                appContext, proposal.draft.task, proposal.context.runtimeId, proposal.context.profile,
                proposal.draft.runImmediately
            )
            val next = formatDotScheduleDate(saved.nextRunAtMs, proposal.context.zone)
            appContext.getString(R.string.team_dot_schedule_saved, saved.name, next) +
                if (proposal.draft.runImmediately) "\n" + appContext.getString(R.string.team_dot_schedule_queued) else ""
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            appContext.getString(R.string.team_dot_schedule_save_failed)
        }
        publishScheduleReceipt(proposal, text)
    }
}

private fun TeamDotController.publishScheduleReceipt(proposal: DotScheduleProposal, text: String) {
    val previous = convStore.messagesOfThread(proposal.threadId)
        .firstOrNull { it.id == proposal.messageId } as? TeamDotThreadItem.DotBubble ?: return
    convStore.upsertMessage(
        proposal.threadId,
        previous.copy(text = text, isAck = false)
    )
}

@Composable
internal fun TeamDotScheduleConfirmation(controller: TeamDotController, threadId: String) {
    val pending by controller.scheduleProposal.collectAsStateWithLifecycle()
    LaunchedEffect(pending, threadId) {
        pending?.takeIf { it.threadId != threadId }?.let { controller.resolveScheduleProposal(it, approved = false) }
    }
    val proposal = pending?.takeIf { it.threadId == threadId } ?: return
    val task = proposal.draft.task
    val whenText = when (task.scheduleType) {
        AutomationScheduleType.DAILY -> stringResource(
            R.string.team_dot_schedule_daily, "%02d:%02d".format(Locale.ROOT, task.dailyHour, task.dailyMinute)
        )
        AutomationScheduleType.INTERVAL -> stringResource(R.string.team_dot_schedule_interval, task.intervalMinutes)
        AutomationScheduleType.ONCE -> formatDotScheduleDate(task.onceAtMs, proposal.context.zone)
    }
    DsConfirmDialog(
        title = stringResource(R.string.team_dot_schedule_confirm_title),
        message = stringResource(
            R.string.team_dot_schedule_confirm_body, task.name, whenText,
            task.engine.displayName, task.workingDir, task.prompt
        ) + listOfNotNull(
            stringResource(R.string.team_dot_schedule_first_run).takeIf { proposal.draft.runImmediately },
            stringResource(R.string.local_automations_opt_wifi).takeIf { task.requireWifi },
            stringResource(R.string.local_automations_opt_charging).takeIf { task.requireCharging },
            stringResource(R.string.local_automations_opt_quiet_desc).takeIf { task.notifyOnlyOnIssue },
        ).joinToString("\n", prefix = "\n\n").takeIf { it.isNotBlank() }.orEmpty(),
        confirmLabel = stringResource(R.string.team_dot_schedule_confirm),
        dismissLabel = stringResource(R.string.team_dot_schedule_cancel),
        onConfirm = { controller.resolveScheduleProposal(proposal, approved = true) },
        onDismiss = { controller.resolveScheduleProposal(proposal, approved = false) }
    )
}

private fun formatDotScheduleDate(at: Long, zone: ZoneId): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
        .withZone(zone).format(Instant.ofEpochMilli(at))
