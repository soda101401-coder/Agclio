package ai.antigem.ui.git

import ai.antigem.core.resources.R
import ai.antigem.data.session.GitHubCiRepairClient
import ai.antigem.data.session.SessionSummary
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/** Explicit review and native receipt only, never an optimistic chat row. */
@Composable
internal fun GitHubCiRepairSection(cwd: String, isTargetCurrent: () -> Boolean) {
    val context = LocalContext.current
    val client = remember(cwd) { GitHubCiRepairClient(context) }
    val scope = rememberCoroutineScope()
    var expanded by remember(cwd) { mutableStateOf(false) }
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
    DsDisclosureHeader(title = stringResource(R.string.ci_repair_title), expanded = expanded,
        onToggle = {
            expanded = !expanded
            if (expanded && sessions.isEmpty() && pending == null && available) perform {
                sessions = client.sessions().filter { client.accepts(it, cwd) }
            }
        }, compact = true)
    DsExpandableContent(expanded = expanded) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)
            .verticalScroll(rememberScrollState())) {
            val saved = pending
            if (saved != null) {
                val matches = now && client.matchesPending(saved, cwd)
                DsHintBanner(text = stringResource(if (saved.optBoolean("rejected")) R.string.ci_repair_rejected else R.string.ci_repair_unknown),
                    tone = DsStatusTone.WARNING)
                if (!matches) Text(stringResource(R.string.ci_repair_scope_changed), style = AgclioDesign.typography.rowSubtitle)
                DsButton(text = stringResource(R.string.ci_repair_recover), enabled = matches && !busy && available,
                    onClick = { perform {
                        val result = client.recover(saved.getJSONObject("body"))
                        if (result.optString("receiptStatus") == "accepted") {
                            client.clear(saved.getJSONObject("body")); pending = null; reviewed = null
                            message = context.getString(R.string.ci_repair_accepted)
                        } else message = context.getString(R.string.ci_repair_unknown)
                    }})
                if (!saved.optBoolean("rejected")) {
                    DsButton(text = stringResource(R.string.ci_repair_forget), kind = DsButtonKind.SECONDARY,
                        enabled = !busy, onClick = { forget = true })
                }
                if (saved.optBoolean("rejected") && matches) {
                    DsInsetBlock { Text(saved.getJSONObject("body").getString("reviewedPrompt"),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState()).padding(10.dp),
                        style = AgclioDesign.typography.rowSubtitle) }
                    DsButton(text = stringResource(R.string.ci_repair_retry), enabled = matches && !busy && available,
                        onClick = { confirm = true })
                    DsButton(text = stringResource(R.string.ci_repair_discard), kind = DsButtonKind.SECONDARY,
                        enabled = matches && !busy, onClick = { client.clear(saved.getJSONObject("body")); pending = null; reviewed = null })
                }
            } else {
                Text(stringResource(R.string.ci_repair_target), style = AgclioDesign.typography.rowTitle)
                if (sessions.isEmpty()) {
                    Text(stringResource(R.string.ci_repair_no_session), style = AgclioDesign.typography.rowSubtitle)
                    DsButton(text = stringResource(R.string.ci_repair_refresh), enabled = now && !busy,
                        kind = DsButtonKind.SECONDARY, onClick = { perform {
                            sessions = client.sessions().filter { client.accepts(it, cwd) }; session = null; invalidate()
                        }})
                }
                sessions.forEach { item ->
                    DsButton(text = "${if (session?.key == item.key) "✓ " else ""}${item.title.ifBlank { item.key.conversationId }} · ${item.key.provider.wire}",
                        kind = DsButtonKind.SECONDARY, enabled = now && !busy,
                        onClick = { session = item; invalidate() })
                }
                DsTextField(value = repo, onValueChange = { repo = it; invalidate() }, enabled = now && !busy,
                    label = stringResource(R.string.ci_repair_repo), placeholder = "owner/repo", modifier = Modifier.fillMaxWidth())
                DsTextField(value = pr, onValueChange = { pr = it; invalidate() }, enabled = now && !busy,
                    label = stringResource(R.string.ci_repair_pr), modifier = Modifier.fillMaxWidth())
                DsButton(text = stringResource(R.string.ci_repair_find), enabled = now && !busy && session != null &&
                    repo.trim().matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) && (pr.toLongOrNull() ?: 0) > 0,
                    onClick = { val target = session ?: return@DsButton; val number = pr.toLongOrNull() ?: return@DsButton
                        perform { invalidate(); checkList = client.checks(client.selection(target, repo, number)) } })
                checkList?.let { result ->
                    Text(result.optString("headSha"), style = AgclioDesign.typography.rowSubtitle)
                    val rows = result.getJSONArray("checks")
                    if (rows.length() == 0) Text(stringResource(R.string.ci_repair_no_checks))
                    if (result.optBoolean("truncated")) Text(stringResource(R.string.ci_repair_truncated))
                    for (i in 0 until rows.length()) {
                        val check = rows.getJSONObject(i); val id = check.getLong("checkId")
                        DsButton(text = "${if (selectedId == id) "✓ " else ""}${check.getString("name")} · ${check.getString("conclusion")}",
                            kind = DsButtonKind.SECONDARY, enabled = now && !busy, onClick = { selectedId = id; reviewed = null })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DsCheckbox(includeLogs, { includeLogs = it; reviewed = null }, enabled = now && !busy)
                        Text(stringResource(R.string.ci_repair_logs))
                    }
                    DsButton(text = stringResource(R.string.ci_repair_preview), enabled = now && !busy && selectedId != null,
                        onClick = { val target = session ?: return@DsButton; val number = pr.toLongOrNull() ?: return@DsButton
                            val id = selectedId ?: return@DsButton
                            val request = client.selection(target, repo, number).put("headSha", result.getString("headSha"))
                                .put("checkId", id).put("includeLogs", includeLogs)
                            perform { reviewed = null; val response = client.preview(request)
                                val actual = response.getJSONObject("target")
                                check(actual.getString("cwd") == cwd)
                                check(listOf("profile", "provider", "conversationId", "runtimeId").all {
                                    actual.opt(it).toString() == request.opt(it).toString()
                                })
                                check(response.optBoolean("confirmationRequired") && !response.optBoolean("sent"))
                                reviewed = request to response } })
                }
                reviewed?.let { (_, response) ->
                    DsHintBanner(text = stringResource(R.string.ci_repair_review_notice), tone = DsStatusTone.WARNING)
                    DsInsetBlock {
                        Text(response.getString("prompt"), modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp)
                            .verticalScroll(rememberScrollState()).padding(10.dp), style = AgclioDesign.typography.rowSubtitle)
                    }
                    DsButton(text = stringResource(R.string.ci_repair_send), enabled = now && !busy, onClick = { confirm = true })
                }
            }
            if (busy) DsLoadingRow(stringResource(R.string.ci_repair_loading))
            message?.let { Text(it, style = AgclioDesign.typography.rowSubtitle) }
        }
    }
    if (forget) DsConfirmDialog(
        title = stringResource(R.string.ci_repair_forget),
        message = stringResource(R.string.ci_repair_forget_notice),
        confirmLabel = stringResource(R.string.ci_repair_forget), dismissLabel = stringResource(R.string.ci_repair_cancel),
        onDismiss = { forget = false }, onConfirm = {
            forget = false
            pending?.let { saved -> client.clear(saved.getJSONObject("body")); pending = null; reviewed = null }
        })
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
