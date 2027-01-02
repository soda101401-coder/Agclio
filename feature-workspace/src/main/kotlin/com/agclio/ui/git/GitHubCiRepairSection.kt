package com.agclio.ui.git

import com.agclio.core.resources.R
import com.agclio.data.session.GitHubCiRepairClient
import com.agclio.data.session.SessionSummary
import com.agclio.feature.workspace.R as WorkspaceResources
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

private enum class CiRepairPicker { CONVERSATION, CHECK }

private data class CiRepairCheckChoice(val id: Long, val name: String, val conclusion: String)

/** Explicit review and native receipt only, never an optimistic chat row. */
@Composable
internal fun GitHubCiRepairSection(cwd: String, isTargetCurrent: () -> Boolean) {
    val context = LocalContext.current
    val client = remember(cwd) { GitHubCiRepairClient(context) }
    val scope = rememberCoroutineScope()
    var pageOpen by remember(cwd) { mutableStateOf(false) }
    var picker by remember(cwd) { mutableStateOf<CiRepairPicker?>(null) }
    var available by remember(cwd) { mutableStateOf(client.capable()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var sessions by remember { mutableStateOf<List<SessionSummary>>(emptyList()) }
    var session by remember { mutableStateOf<SessionSummary?>(null) }
    var repo by remember { mutableStateOf("") }
    var pr by remember { mutableStateOf("") }
    var checkList by remember { mutableStateOf<JSONObject?>(null) }
    var selectedId by remember { mutableStateOf<Long?>(null) }
    var includeLogs by remember { mutableStateOf(false) }
    var reviewed by remember { mutableStateOf<Pair<JSONObject, JSONObject>?>(null) }
    var pending by remember { mutableStateOf(runCatching { client.pending() }.getOrNull()) }
    var confirm by remember { mutableStateOf(false) }
    var forget by remember { mutableStateOf(false) }
    var discardRejected by remember { mutableStateOf(false) }
    val now = isTargetCurrent() && client.current()
    LaunchedEffect(cwd) {
        repeat(10) {
            if (available || !isTargetCurrent() || !client.current()) return@LaunchedEffect
            kotlinx.coroutines.delay(800)
            available = client.capable()
        }
    }
    if (!available && pending == null) return
    fun invalidate() { checkList = null; selectedId = null; reviewed = null }
    fun perform(task: suspend () -> Unit) {
        if (busy || !isTargetCurrent() || !client.current()) return
        busy = true; message = null
        scope.launch {
            try { task() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: context.getString(R.string.ci_repair_failed) }
            finally { busy = false }
        }
    }
    fun send(body: JSONObject) {
        perform {
            if (!isTargetCurrent() || !client.current()) return@perform
            client.save(body, cwd)
            pending = client.pending()
            try {
                val result = client.confirm(body)
                // Native response says admission, not that repair is complete.
                if (result.optBoolean("receiptDurable", false) || result.optBoolean("receiptRecovered")) {
                    client.clear(body); pending = null; reviewed = null
                    message = context.getString(R.string.ci_repair_accepted)
                } else message = context.getString(R.string.ci_repair_unknown)
            } catch (e: GitHubCiRepairClient.Rejected) {
                if (e.outcome == "notDispatched") { client.save(body, cwd, rejected = true); pending = client.pending() }
                message = e.message
            }
        }
    }
    val title = stringResource(R.string.ci_repair_title)
    val checkTitle = stringResource(WorkspaceResources.string.workspace_ci_choose_failed_check)
    val checkChoices = remember(checkList) {
        val rows = checkList?.getJSONArray("checks")
        if (rows == null) emptyList() else List(rows.length()) { index ->
            val check = rows.getJSONObject(index)
            CiRepairCheckChoice(check.getLong("checkId"), check.getString("name"), check.getString("conclusion"))
        }
    }

    DsSheetCardGroup(count = 1) {
        DsSettingsRow(
            title = title,
            icon = DsRoundedIcons.Wrench,
            showChevron = true,
            onClick = {
                pageOpen = true
                if (sessions.isEmpty() && pending == null && available) perform {
                    sessions = client.sessions().filter { client.accepts(it, cwd) }
                }
            },
        )
    }

    if (pageOpen) {
        val closePage = { pageOpen = false; picker = null }
        DsFullScreenDialog(onDismissRequest = closePage) {
            DsPageFrame(
                overlayHeader = true,
                containerColor = dsGroupedCanvasColor(),
                header = {
                    DsTopBar(
                        title = title,
                        navigationIcon = DsRoundedIcons.Back,
                        navigationDescription = stringResource(R.string.agent_approval_panel_back),
                        onNavigateBack = closePage,
                    )
                },
            ) {
                DsSettingsSubPage {
                    if (busy) DsLoadingRow(stringResource(R.string.ci_repair_loading))
                    message?.let { DsSectionFooter(text = it) }
                    val saved = pending
                    if (saved != null) {
                        val matches = now && client.matchesPending(saved, cwd)
                        DsHintBanner(
                            text = stringResource(if (saved.optBoolean("rejected")) R.string.ci_repair_rejected else R.string.ci_repair_unknown),
                            tone = DsStatusTone.WARNING,
                        )
                        if (!matches) DsSectionFooter(text = stringResource(R.string.ci_repair_scope_changed))
                        DsSettingsRow(
                            title = stringResource(R.string.ci_repair_recover),
                            enabled = matches && !busy && available,
                            onClick = { perform {
                                val result = client.recover(saved.getJSONObject("body"))
                                if (result.optString("receiptStatus") == "accepted") {
                                    client.clear(saved.getJSONObject("body")); pending = null; reviewed = null
                                    message = context.getString(R.string.ci_repair_accepted)
                                } else message = context.getString(R.string.ci_repair_unknown)
                            } },
                        )
                        if (!saved.optBoolean("rejected")) {
                            DsDangerRow(
                                label = stringResource(R.string.ci_repair_forget),
                                enabled = !busy,
                                onClick = { forget = true },
                            )
                        } else if (matches) {
                            SelectionContainer {
                                Text(
                                    saved.getJSONObject("body").getString("reviewedPrompt"),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            DsActionPair(
                                secondaryLabel = stringResource(R.string.ci_repair_discard),
                                primaryLabel = stringResource(R.string.ci_repair_retry),
                                secondaryEnabled = !busy,
                                primaryEnabled = !busy && available,
                                onSecondary = { discardRejected = true },
                                onPrimary = { confirm = true },
                            )
                        }
                    } else {
                        DsSettingsRow(
                            title = stringResource(R.string.ci_repair_target),
                            trailingText = session?.let { it.title.ifBlank { it.key.conversationId } },
                            enabled = now && !busy && sessions.isNotEmpty(),
                            showChevron = true,
                            onClick = { picker = CiRepairPicker.CONVERSATION },
                        )
                        if (sessions.isEmpty()) {
                            DsSectionFooter(text = stringResource(R.string.ci_repair_no_session))
                            DsSettingsRow(
                                title = stringResource(R.string.ci_repair_refresh),
                                icon = DsRoundedIcons.Refresh,
                                enabled = now && !busy,
                                onClick = { perform {
                                    sessions = client.sessions().filter { client.accepts(it, cwd) }
                                    session = null
                                    invalidate()
                                } },
                            )
                        }
                        DsFormFieldRow(
                            label = stringResource(R.string.ci_repair_repo),
                            value = repo,
                            onValueChange = { repo = it; invalidate() },
                            placeholder = "owner/repo",
                            enabled = now && !busy,
                        )
                        DsFormFieldRow(
                            label = stringResource(R.string.ci_repair_pr),
                            value = pr,
                            onValueChange = { pr = it; invalidate() },
                            enabled = now && !busy,
                        )
                        DsButton(
                            text = stringResource(R.string.ci_repair_find),
                            kind = if (checkList == null) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                            enabled = now && !busy && session != null &&
                                repo.trim().matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) && (pr.toLongOrNull() ?: 0) > 0,
                            onClick = {
                                val target = session ?: return@DsButton
                                val number = pr.toLongOrNull() ?: return@DsButton
                                perform { invalidate(); checkList = client.checks(client.selection(target, repo, number)) }
                            },
                        )
                        checkList?.let { result ->
                            DsSectionFooter(text = result.optString("headSha"))
                            if (checkChoices.isEmpty()) DsSectionFooter(text = stringResource(R.string.ci_repair_no_checks))
                            if (result.optBoolean("truncated")) DsSectionFooter(text = stringResource(R.string.ci_repair_truncated))
                            if (checkChoices.isNotEmpty()) {
                                DsSettingsRow(
                                    title = checkTitle,
                                    trailingText = checkChoices.firstOrNull { it.id == selectedId }?.name,
                                    showChevron = true,
                                    enabled = now && !busy,
                                    onClick = { picker = CiRepairPicker.CHECK },
                                )
                            }
                            val logsLabel = stringResource(R.string.ci_repair_logs)
                            DsSettingsRow(
                                title = logsLabel,
                                enabled = now && !busy,
                                trailing = {
                                    DsSwitch(
                                        checked = includeLogs,
                                        onCheckedChange = { includeLogs = it; reviewed = null },
                                        enabled = now && !busy,
                                        modifier = Modifier.semantics { contentDescription = logsLabel },
                                    )
                                },
                            )
                            DsButton(
                                text = stringResource(R.string.ci_repair_preview),
                                kind = if (reviewed == null) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                                enabled = now && !busy && selectedId != null,
                                onClick = {
                                    val target = session ?: return@DsButton
                                    val number = pr.toLongOrNull() ?: return@DsButton
                                    val id = selectedId ?: return@DsButton
                                    val request = client.selection(target, repo, number).put("headSha", result.getString("headSha"))
                                        .put("checkId", id).put("includeLogs", includeLogs)
                                    perform {
                                        reviewed = null
                                        val response = client.preview(request)
                                        val actual = response.getJSONObject("target")
                                        check(actual.getString("cwd") == cwd)
                                        check(listOf("profile", "provider", "conversationId", "runtimeId").all {
                                            actual.opt(it).toString() == request.opt(it).toString()
                                        })
                                        check(response.optBoolean("confirmationRequired") && !response.optBoolean("sent"))
                                        reviewed = request to response
                                    }
                                },
                            )
                        }
                        reviewed?.let { (_, response) ->
                            DsHintBanner(text = stringResource(R.string.ci_repair_review_notice), tone = DsStatusTone.WARNING)
                            SelectionContainer {
                                Text(response.getString("prompt"), style = MaterialTheme.typography.bodyMedium)
                            }
                            DsButton(
                                text = stringResource(R.string.ci_repair_send),
                                enabled = now && !busy,
                                onClick = { confirm = true },
                            )
                        }
                    }
                }
            }
        }

        val search = stringResource(R.string.agclio_settings_picker_search)
        val clear = stringResource(R.string.terminal_find_clear)
        val empty = stringResource(R.string.agclio_settings_picker_empty)
        when (picker) {
            CiRepairPicker.CONVERSATION -> DsSelectionSheet(
                title = stringResource(R.string.ci_repair_target),
                items = sessions,
                selectedItem = session,
                itemLabel = { it.title.ifBlank { it.key.conversationId } },
                itemSubtitle = { it.key.provider.wire },
                itemKey = { it.key.toString() },
                searchPlaceholder = search,
                clearSearchDescription = clear,
                emptyTitle = empty,
                onSelect = { chosen -> if (now && !busy) { session = chosen; invalidate() } },
                onDismiss = { picker = null },
            )
            CiRepairPicker.CHECK -> DsSelectionSheet(
                title = checkTitle,
                items = checkChoices,
                selectedItem = checkChoices.firstOrNull { it.id == selectedId },
                itemLabel = { it.name },
                itemSubtitle = { it.conclusion },
                itemKey = { it.id },
                searchPlaceholder = search,
                clearSearchDescription = clear,
                emptyTitle = empty,
                onSelect = { chosen -> if (now && !busy) { selectedId = chosen.id; reviewed = null } },
                onDismiss = { picker = null },
            )
            null -> Unit
        }
    }
    if (forget) DsConfirmDialog(
        title = stringResource(R.string.ci_repair_forget),
        message = stringResource(R.string.ci_repair_forget_notice),
        confirmLabel = stringResource(R.string.ci_repair_forget), dismissLabel = stringResource(R.string.ci_repair_cancel),
        destructive = true,
        onDismiss = { forget = false }, onConfirm = {
            forget = false
            pending?.let { saved -> client.clear(saved.getJSONObject("body")); pending = null; reviewed = null }
        })
    if (discardRejected) DsConfirmDialog(
        title = stringResource(R.string.ci_repair_discard),
        message = stringResource(WorkspaceResources.string.workspace_ci_discard_rejected_confirmation),
        confirmLabel = stringResource(R.string.ci_repair_discard),
        dismissLabel = stringResource(R.string.ci_repair_cancel),
        destructive = true,
        confirmEnabled = now && !busy,
        onDismiss = { discardRejected = false },
        onConfirm = {
            discardRejected = false
            pending?.takeIf { it.optBoolean("rejected") && client.matchesPending(it, cwd) }?.let { saved ->
                client.clear(saved.getJSONObject("body")); pending = null; reviewed = null
            }
        },
    )
    if (confirm) DsConfirmDialog(
        title = stringResource(R.string.ci_repair_send),
        message = stringResource(R.string.ci_repair_confirm_notice),
        confirmLabel = stringResource(R.string.ci_repair_send), dismissLabel = stringResource(R.string.ci_repair_cancel),
        confirmEnabled = now && !busy, onDismiss = { confirm = false }, onConfirm = {
            confirm = false
            val saved = pending
            if (saved?.optBoolean("rejected") == true) send(saved.getJSONObject("body"))
            else reviewed?.let { (request, response) ->
                send(JSONObject().put("request", request).put("previewHash", response.getString("previewHash"))
                    .put("reviewedPrompt", response.getString("prompt")).put("clientTxnId", UUID.randomUUID().toString()).put("confirmed", true))
            }
        })
}
