package com.agclio.ui.git

import com.agclio.core.resources.R
import com.agclio.data.git.GitRepoSnapshot
import com.agclio.data.local.RuntimeEnvironment
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.hasSharedBridgeCapability
import com.agclio.data.session.*
import com.agclio.theme.AgclioDesign
import com.agclio.ui.designsystem.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.UUID

/** Page draft retained with the owning workbench, never treated as a Rust receipt. */
internal class ComparisonDraft {
    val comparisonId = mutableStateOf("")
    val task = mutableStateOf("")
    val command = mutableStateOf("")
    val parallel = mutableStateOf(false)
    val dispatchUncertain = mutableStateMapOf<Int, Boolean>()
    val verificationPending = mutableStateMapOf<Int, String>()
    private val bindingDrafts = mutableMapOf<Pair<String, String>, ComparisonBindDraft>()

    internal fun binding(comparisonId: String, path: String): ComparisonBindDraft =
        bindingDrafts.getOrPut(comparisonId to path, ::ComparisonBindDraft)

    internal fun resetBindingDrafts() = bindingDrafts.clear()
}

internal class ComparisonBindDraft {
    val provider = mutableStateOf<ProviderId?>(null)
    val models = mutableStateMapOf<ProviderId, String>()
    val acpProvider = mutableStateOf<String?>(null)
    val attempted = mutableStateMapOf<ProviderId, Boolean>()
}

/** Dedicated workbench task page. All persisted results are Rust projections. */
@Composable
internal fun GitComparisonContent(
    repo: GitRepoSnapshot,
    runtime: RuntimeEnvironment,
    isTargetCurrent: () -> Boolean,
    onOpenSession: ((SessionKey, String, String?) -> Boolean)?,
    draft: ComparisonDraft,
) {
    if (!RustPublicServices.hasSharedBridgeCapability("workspace-comparisons-v1") || onOpenSession == null) return
    var pageOpen by remember(repo.repositoryId, runtime.id) { mutableStateOf(false) }
    val title = stringResource(R.string.comparison_title)
    DsSheetCardGroup(count = 1) {
        DsSettingsRow(
            title = title,
            icon = DsRoundedIcons.Branch,
            showChevron = true,
            onClick = { pageOpen = true },
        )
    }
    if (pageOpen) {
        val closePage = { pageOpen = false }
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
                    key(repo.repositoryId, runtime.id, draft) {
                        ComparisonPanel(repo, runtime, isTargetCurrent, onOpenSession, draft)
                    }
                }
            }
        }
    }
}

@Composable
private fun ComparisonPanel(
    repo: GitRepoSnapshot,
    runtime: RuntimeEnvironment,
    isTargetCurrent: () -> Boolean,
    onOpenSession: (SessionKey, String, String?) -> Boolean,
    draft: ComparisonDraft,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestTarget by rememberUpdatedState(isTargetCurrent)
    var client by remember { mutableStateOf<WorkspaceComparisonsClient?>(null) }
    var capabilities by remember { mutableStateOf<ComparisonCapabilities?>(null) }
    var providers by remember { mutableStateOf<List<ProviderId>>(emptyList()) }
    var record by remember { mutableStateOf<WorkspaceComparison?>(null) }
    var comparisonId by draft.comparisonId
    var task by draft.task
    var command by draft.command
    var parallel by draft.parallel
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmSlot by remember { mutableStateOf<Int?>(null) }
    var confirmation by remember { mutableStateOf(false) }
    val dispatching = remember { mutableStateMapOf<Int, Boolean>() }
    val dispatchUncertain = draft.dispatchUncertain
    val verificationPending = draft.verificationPending
    var refreshSerial by remember { mutableLongStateOf(0L) }
    val prefs = remember(context) { context.getSharedPreferences("workspace_comparison_navigation", 0) }
    fun pointer(c: WorkspaceComparisonsClient) = "${c.profile}:${c.runtimeId.orEmpty()}:${repo.repositoryId}"
    fun accept(c: WorkspaceComparisonsClient, value: WorkspaceComparison) {
        val sameProject = value.plan.project == repo.repoRoot || repo.worktrees.any {
            it.repositoryId == repo.repositoryId && it.path == value.plan.project
        }
        check(c.isCurrent() && value.plan.repositoryId == repo.repositoryId && sameProject) {
            "Comparison does not belong to this repository"
        }
        record = value
        prefs.edit().putString(pointer(c), value.id).apply()
        value.alternatives.forEachIndexed { slot, alt ->
            if (alt.dispatch != "notSent") dispatchUncertain.remove(slot)
            if (alt.verification?.requestId == verificationPending[slot] && alt.verification != null) verificationPending.remove(slot)
        }
    }
    suspend fun refresh(c: WorkspaceComparisonsClient, id: String, showFailure: Boolean) {
        if (id.isBlank() || !c.isCurrent()) return
        val seq = ++refreshSerial
        try {
            val next = c.get(id)
            if (seq == refreshSerial && comparisonId == id && c.isCurrent()) accept(c, next)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { if (showFailure && seq == refreshSerial && comparisonId == id) error = failure.message }
    }
    fun action(block: suspend (WorkspaceComparisonsClient) -> Unit) {
        if (loading || dispatching.values.any { it }) return
        val c = client ?: return
        loading = true; error = null
        scope.launch {
            try { check(c.isCurrent()); block(c) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: failure.toString() }
            finally { loading = false }
        }
    }
    fun connect() {
        if (loading) return
        loading = true; error = null
        scope.launch {
            try {
                val c = WorkspaceComparisonsClient.open(context, runtime) { latestTarget() }
                val cap = c.capabilities()
                val nativeProviders = c.providers()
                client = c; capabilities = cap; providers = nativeProviders
                if (comparisonId.isBlank()) comparisonId = prefs.getString(pointer(c), "").orEmpty()
                if (comparisonId.isNotBlank()) refresh(c, comparisonId, true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: failure.toString() }
            finally { loading = false }
        }
    }
    LaunchedEffect(Unit) { connect() }
    LaunchedEffect(client, record?.id) {
        val c = client ?: return@LaunchedEffect
        val id = record?.id ?: return@LaunchedEffect
        while (comparisonId == id && c.isCurrent()) {
            if (!loading) refresh(c, id, false)
            delay(1800)
        }
        if (!c.isCurrent()) {
            record = null
            error = context.getString(R.string.comparison_scope_changed)
        }
    }
    val busy = loading || dispatching.values.any { it }
    val c = client
    error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    if (c == null || capabilities == null || !c.isCurrent()) {
        if (loading) DsLoadingRow(stringResource(R.string.agclio_git_workbench_loading_status))
        else DsButton(text = stringResource(R.string.workspace_guidance_retry), onClick = ::connect)
        return
    }

    val current = record
    val baseHead = repo.worktrees.firstOrNull { it.isCurrent }?.head ?: repo.nativeHead
    if (current == null) {
        // Navigation ID is not authority. A restored or entered ID always goes through GET.
        DsFormFieldRow(
            label = stringResource(R.string.comparison_id),
            value = comparisonId,
            onValueChange = { comparisonId = it },
            enabled = !busy,
        )
        DsActionPair(
            secondaryLabel = stringResource(R.string.comparison_new),
            primaryLabel = stringResource(R.string.comparison_refresh),
            secondaryEnabled = !busy && comparisonId.isNotBlank(),
            primaryEnabled = !busy && comparisonId.isNotBlank(),
            onSecondary = { comparisonId = ""; prefs.edit().remove(pointer(c)).apply(); error = null },
            onPrimary = { action { refresh(it, comparisonId, true) } },
        )
        ComparisonCaption(stringResource(R.string.comparison_base, baseHead ?: "—"))
        DsTextField(task, { task = it }, label = stringResource(R.string.comparison_task), singleLine = false, minLines = 2, maxLines = 5, enabled = !busy)
        DsTextField(command, { command = it }, label = stringResource(R.string.comparison_command),
            placeholder = "cargo test", supportingText = stringResource(R.string.comparison_command_hint), enabled = !busy)
        if (capabilities?.parallelDispatchSupported == true) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.comparison_parallel), modifier = Modifier.weight(1f), style = AgclioDesign.typography.rowTitle)
                DsSwitch(checked = parallel, onCheckedChange = { parallel = it }, enabled = !busy)
            }
        } else ComparisonCaption(stringResource(R.string.comparison_serial))
        val argv = ComparisonInput.argv(command)
        DsButton(
            text = stringResource(R.string.comparison_prepare), enabled = !busy && comparisonId.isBlank() &&
                baseHead?.matches(Regex("[0-9a-f]{40}|[0-9a-f]{64}")) == true &&
                repo.repositoryId.matches(Regex("[0-9a-f]{64}")) && task.isNotBlank() && argv != null,
            onClick = { confirmation = true }, modifier = Modifier.fillMaxWidth(),
        )
        if (confirmation) DsConfirmDialog(
            title = stringResource(R.string.comparison_prepare), confirmLabel = stringResource(R.string.comparison_prepare),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            message = stringResource(R.string.comparison_prepare_confirm, baseHead.orEmpty()),
            onDismiss = { confirmation = false },
            onConfirm = {
                confirmation = false
                val plan = ComparisonPlan(repo.repoRoot, repo.repositoryId, checkNotNull(baseHead), task,
                    listOf(ComparisonCheck("Tests", checkNotNull(argv))), if (parallel && capabilities?.parallelDispatchSupported == true) "parallel" else "serial")
                val id = UUID.randomUUID().toString()
                // Persist only a navigation pointer before any network effect. A lost response is recovered by GET.
                comparisonId = id; prefs.edit().putString(pointer(c), id).apply()
                action { accept(it, it.prepare(id, plan)) }
            },
        )
        return
    }
    ComparisonCaption(current.plan.task)
    ComparisonCaption(stringResource(R.string.comparison_base, current.plan.baseSha))
    ComparisonCaption(stringResource(R.string.comparison_id_display, current.id))
    ComparisonCaption(if (current.plan.dispatchMode == "parallel") stringResource(R.string.comparison_parallel) else stringResource(R.string.comparison_serial))
    DsButton(text = stringResource(R.string.comparison_refresh), kind = DsButtonKind.SECONDARY, enabled = !busy,
        onClick = { action { refresh(it, current.id, true) } })
    if (!current.prepared) {
        DsButton(text = stringResource(R.string.comparison_resume_prepare), enabled = !busy,
            onClick = { action { accept(it, it.prepare(current.id, current.plan)) } })
        return
    }

    val snapshots = remember(current.id) { mutableStateMapOf<Int, SessionSnapshot>() }
    current.alternatives.forEachIndexed { slot, alt ->
        val path = alt.path!!
        val key = alt.key
        LaunchedEffect(c, key, path) {
            snapshots.remove(slot)
            if (key != null) {
                while (c.isCurrent()) {
                    val stream = try { c.stream(key, path) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { delay(2000); continue }
                    try {
                        // Stream replaces snapshots; no fabricated event history.
                        coroutineScope {
                            val reader = launch {
                                stream.snapshot.collect { snap ->
                                    if (c.isCurrent() && snap?.key == key && snap.canonicalMeta.cwd == path &&
                                        snap.canonicalMeta.runtimeId == c.runtimeId && !snap.canonicalMeta.archived) snapshots[slot] = snap
                                }
                            }
                            try { stream.disconnect.filterNotNull().first() } finally { reader.cancelAndJoin() }
                        }
                    } finally { stream.close(); snapshots.remove(slot) }
                    delay(1500)
                }
            }
        }
        val other = current.alternatives[1 - slot]
        val otherLive = snapshots[1 - slot]?.runState?.phase
        val stillParallel = current.plan.dispatchMode == "parallel" && current.parallelDispatchSupported
        val canOverlap = stillParallel && (otherLive == RunPhase.RUNNING || otherLive == RunPhase.WAITING_APPROVAL)
        val otherSafe = other.dispatch == "notSent" || other.nativeTaskComplete
        val canDispatch = current.selected == null && !loading && dispatching[slot] != true && dispatchUncertain[slot] != true &&
            (slot == 0 || other.dispatch != "notSent") &&
            ComparisonInput.mayDispatch(alt.dispatch, alt.nativeSessionBound,
                current.alternatives.all { it.nativeSessionBound }, otherSafe && !dispatching.values.any { it }, canOverlap)
        DsInsetBlock(radius = AgclioDesign.radii.sm, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(stringResource(if (slot == 0) R.string.comparison_a else R.string.comparison_b), style = AgclioDesign.typography.rowTitle)
                ComparisonCaption(alt.branch)
                ComparisonCaption(path)
                if (key == null) {
                    val binding = remember(draft, current.id, path) { draft.binding(current.id, path) }
                    ComparisonBindControls(c, path, providers, busy, binding, onBind = { native ->
                        action { accept(it, it.bind(current.id, slot, native)) }
                    })
                } else {
                    ComparisonCaption("${key.provider.wire} · ${key.conversationId}")
                    val label = when {
                        alt.nativeTaskComplete -> R.string.comparison_completed
                        alt.dispatch == "unconfirmed" || alt.dispatch == "reserved" -> R.string.comparison_unknown
                        alt.dispatch == "accepted" -> R.string.comparison_accepted
                        alt.nativeSessionBound -> R.string.comparison_bound
                        else -> R.string.comparison_missing
                    }
                    Text(stringResource(label), style = AgclioDesign.typography.rowSubtitle)
                    snapshots[slot]?.let { native ->
                        val phase = when (native.runState.phase) {
                            RunPhase.STARTING -> R.string.comparison_starting
                            RunPhase.RUNNING -> R.string.comparison_running
                            RunPhase.WAITING_APPROVAL -> R.string.comparison_waiting
                            RunPhase.CANCELLING -> R.string.comparison_cancelling
                            RunPhase.ERROR -> R.string.comparison_native_error
                            RunPhase.IDLE -> R.string.comparison_idle
                        }
                        ComparisonCaption(stringResource(phase))
                        native.runState.statusText?.let { ComparisonCaption(it) }
                        if (native.pendingApprovals.isNotEmpty()) ComparisonCaption(stringResource(R.string.comparison_approval_count, native.pendingApprovals.size))
                        native.messages.lastOrNull { it.role == "assistant" }?.let { last ->
                            last.toolCalls.lastOrNull()?.let { ComparisonCaption("${it.name} · ${it.status}") }
                            last.thought?.takeIf { it.isNotBlank() }?.let { ComparisonCaption(it.takeLast(300)) }
                            last.text.takeIf { it.isNotBlank() }?.let { ComparisonCaption(it.takeLast(300)) }
                        }
                    }
                    DsButton(text = stringResource(R.string.comparison_open_session), kind = DsButtonKind.SECONDARY,
                        enabled = !busy && alt.nativeSessionBound, onClick = {
                            action { pinned ->
                                pinned.snapshot(key, path)
                                if (pinned.isCurrent()) check(onOpenSession(key, path, pinned.runtimeId)) { "Session could not be opened" }
                            }
                        })
                    if (dispatchUncertain[slot] == true) ComparisonCaption(stringResource(R.string.comparison_pending_refresh))
                    DsButton(text = stringResource(R.string.comparison_dispatch), kind = DsButtonKind.SECONDARY, enabled = canDispatch, onClick = {
                        dispatching[slot] = true
                        dispatchUncertain[slot] = true
                        error = null
                        scope.launch {
                            try { c.dispatch(current.id, slot); refresh(c, current.id, true) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) {
                                error = failure.message
                                // Backend error text is exact explicit non-dispatch classification; transport errors are not.
                                if (failure is ComparisonRequestFailure && failure.status == 409 && failure.message == "Native comparison send rejected; inspect session controls") {
                                    dispatchUncertain.remove(slot)
                                }
                                refresh(c, current.id, false)
                            }
                            finally { dispatching.remove(slot) }
                        }
                    })
                }
                alt.verification?.let { ComparisonVerificationResult(it) }
                if (current.completed && current.selected == null) {
                    val verifying = current.alternatives.any { it.verification?.state == "running" }
                    if (verificationPending[slot] != null) ComparisonCaption(stringResource(R.string.comparison_pending_refresh))
                    DsButton(text = stringResource(R.string.comparison_verify), kind = DsButtonKind.SECONDARY, enabled = !busy && !verifying && verificationPending[slot] == null,
                        onClick = { confirmSlot = slot })
                }
                if (current.verified && current.selected == null && key != null) {
                    DsButton(text = stringResource(R.string.comparison_choose), kind = DsButtonKind.SECONDARY, enabled = !busy, onClick = {
                        action { scoped ->
                            val result = scoped.select(current.id, slot)
                            accept(scoped, result)
                            val selected = result.alternatives[slot]
                            check(result.selected == slot && selected.key == key)
                            scoped.snapshot(key, path)
                            if (scoped.isCurrent()) check(onOpenSession(key, path, scoped.runtimeId)) { "Selected session could not be opened" }
                        }
                    })
                }
                if (current.selected == slot) ComparisonCaption(stringResource(R.string.comparison_selected))
            }
        }
    }
    confirmSlot?.let { slot ->
        DsConfirmDialog(title = stringResource(R.string.comparison_verify), confirmLabel = stringResource(R.string.comparison_verify),
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            message = current.plan.checks.joinToString("\n") { check -> "${check.label}: ${check.argv.joinToString(" ") { kotlinx.serialization.json.JsonPrimitive(it).toString() }} (${check.timeoutSeconds}s)" },
            onDismiss = { confirmSlot = null }, onConfirm = {
                confirmSlot = null
                val id = UUID.randomUUID().toString()
                verificationPending[slot] = id
                action { accept(it, it.verify(current.id, slot, id)) }
            })
    }
    ComparisonCaption(stringResource(R.string.comparison_verification_limit))
    if (current.selected != null) DsButton(text = stringResource(R.string.comparison_new), kind = DsButtonKind.SECONDARY,
        enabled = !busy, onClick = {
            record = null
            comparisonId = ""
            task = ""
            command = ""
            dispatchUncertain.clear()
            verificationPending.clear()
            draft.resetBindingDrafts()
            prefs.edit().remove(pointer(c)).apply()
        })
}

@Composable
private fun ComparisonBindControls(
    client: WorkspaceComparisonsClient,
    path: String,
    providers: List<ProviderId>,
    busy: Boolean,
    draft: ComparisonBindDraft,
    onBind: (SessionKey) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var provider by draft.provider
    var models by remember(provider) { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var acpProviders by remember(provider) { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var acpProvider by draft.acpProvider
    var fresh by remember(provider) { mutableStateOf<List<SessionSummary>>(emptyList()) }
    val attempted = provider?.let { draft.attempted[it] } == true
    var localLoading by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    val disabled = busy || localLoading
    fun run(block: suspend () -> Unit) {
        if (disabled) return
        localLoading = true; localError = null
        scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { localError = failure.message ?: failure.toString() }
            finally { localLoading = false }
        }
    }
    ComparisonChoice(stringResource(R.string.comparison_provider), providers.map { it.wire to it.wire }, provider?.wire,
        !disabled) { id -> provider = providers.firstOrNull { it.wire == id }; localError = null }
    LaunchedEffect(client, provider) {
        val selected = provider ?: return@LaunchedEffect
        try {
            if (selected == ProviderId.ACP) acpProviders = client.acpProviders()
            fresh = client.freshCandidates(selected, path)
            try { models = client.models(selected, path) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { localError = failure.message }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { localError = failure.message }
    }
    if (provider == ProviderId.ACP) ComparisonChoice(stringResource(R.string.comparison_acp), acpProviders, acpProvider, !disabled) { acpProvider = it }
    provider?.let { selected ->
        if (models.isNotEmpty()) {
            val defaultLabel = stringResource(R.string.comparison_default_model)
            ComparisonChoice(
                stringResource(R.string.comparison_model),
                listOf("" to defaultLabel) + models,
                draft.models[selected].orEmpty(),
                !disabled,
            ) { model ->
                if (model.isBlank()) draft.models.remove(selected) else draft.models[selected] = model
            }
        }
    }
    localError?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
    if (attempted) ComparisonCaption(stringResource(R.string.comparison_create_uncertain))
    provider?.let { selected ->
        DsButton(text = stringResource(R.string.comparison_create_bind), kind = DsButtonKind.SECONDARY, enabled = !disabled && !attempted &&
            (selected != ProviderId.ACP || acpProvider != null), onClick = {
                draft.attempted[selected] = true
                run {
                    val model = draft.models[selected]?.takeIf { saved -> models.any { it.first == saved } }
                    val agent = acpProvider.takeIf { selected == ProviderId.ACP }
                    val native = client.create(selected, path, model, agent)
                    onBind(native.key)
                }
            })
        DsButton(text = stringResource(R.string.comparison_find_sessions), kind = DsButtonKind.SECONDARY,
            enabled = !disabled, onClick = { run { fresh = client.freshCandidates(selected, path) } })
        if (fresh.isNotEmpty()) {
            ComparisonChoice(stringResource(R.string.comparison_bind_existing),
                fresh.map { it.key.conversationId to it.title.ifBlank { it.key.conversationId } }, null, !disabled) { id ->
                val candidate = fresh.singleOrNull { it.key.conversationId == id } ?: return@ComparisonChoice
                run { client.requireFresh(candidate.key, path); onBind(candidate.key) }
            }
        }
    }
}

@Composable
private fun ComparisonChoice(
    title: String, choices: List<Pair<String, String>>, selected: String?, enabled: Boolean, onSelect: (String) -> Unit,
) {
    var open by remember(title) { mutableStateOf(false) }
    val current = choices.firstOrNull { it.first == selected }
    when (choices.size) {
        0 -> DsSettingsRow(title = title, enabled = false)
        1 -> DsSettingsRow(
            title = title,
            trailingText = choices.single().second,
            enabled = enabled && current == null,
            onClick = { onSelect(choices.single().first) },
        )
        in 2..5 -> DsOptionRow(
            title = title,
            options = choices.map { (id, label) -> DsSegmentOption(id, label) },
            selected = selected.orEmpty(),
            enabled = enabled,
            onSelect = onSelect,
        )
        else -> {
            DsSettingsRow(
                title = title,
                trailingText = current?.second,
                enabled = enabled,
                showChevron = true,
                onClick = { open = true },
            )
            if (open) DsSelectionSheet(
                title = title,
                items = choices,
                selectedItem = current,
                itemLabel = { it.second },
                itemKey = { it.first },
                searchPlaceholder = stringResource(R.string.agclio_settings_picker_search),
                clearSearchDescription = stringResource(R.string.terminal_find_clear),
                emptyTitle = stringResource(R.string.agclio_settings_picker_empty),
                onSelect = { option -> if (enabled) onSelect(option.first) },
                onDismiss = { open = false },
            )
        }
    }
}

@Composable
private fun ComparisonVerificationResult(v: ComparisonVerification) {
    val title = when (v.state) {
        "running" -> R.string.comparison_tests_running
        "complete" -> R.string.comparison_tests_complete
        else -> R.string.comparison_tests_unknown
    }
    ComparisonCaption(stringResource(title))
    ComparisonCaption(stringResource(R.string.comparison_results, v.passCount, v.checkCount, v.elapsedMs?.toString() ?: "—"))
    ComparisonCaption(stringResource(R.string.comparison_usage, v.usage?.totalTokens?.toString() ?: "—"))
    v.results.forEach { result ->
        ComparisonCaption(stringResource(R.string.comparison_check_result, result.label, result.exitCode?.toString() ?: "—", result.elapsedMs?.toString() ?: "—"))
        if (result.head.isNotBlank()) ComparisonCaption(result.head)
        result.error?.let { DsHintBanner(text = it, tone = DsStatusTone.WARNING) }
        if (result.output.isNotBlank()) {
            var showOutput by remember(v.requestId, result.label) { mutableStateOf(false) }
            val outputTitle = stringResource(R.string.comparison_output)
            DsSettingsRow(
                title = outputTitle,
                trailingText = result.label,
                showChevron = true,
                onClick = { showOutput = true },
            )
            if (showOutput) {
                val closeOutput = { showOutput = false }
                DsFullScreenDialog(onDismissRequest = closeOutput) {
                    DsPageFrame(
                        overlayHeader = true,
                        containerColor = dsGroupedCanvasColor(),
                        header = {
                            DsTopBar(
                                title = outputTitle,
                                navigationIcon = DsRoundedIcons.Back,
                                navigationDescription = stringResource(R.string.agent_approval_panel_back),
                                onNavigateBack = closeOutput,
                            )
                        },
                    ) {
                        DsSettingsSubPage {
                            DsSectionHeader(title = result.label)
                            if (result.outputTruncated) ComparisonCaption(stringResource(R.string.comparison_truncated))
                            SelectionContainer {
                                Text(
                                    result.output,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComparisonCaption(text: String) {
    Text(text, style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
