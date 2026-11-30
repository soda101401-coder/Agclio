package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexNativeCloudManager
import ai.antigem.data.agent.codex.NativeCodexCloudClient
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Same independent cloud-management pattern as AGY; native provider owns the catalog. */
@Composable
internal fun CodexCloudSettings(backend: CodexChatBackend) {
    val context = LocalContext.current
    val manager = remember(context) { CodexNativeCloudManager(context) }
    val account by backend.account.collectAsState()
    val prefs = remember(context) { context.getSharedPreferences("codex_native_cloud", android.content.Context.MODE_PRIVATE) }
    var enabled by remember { mutableStateOf(prefs.getBoolean("enabled", false)) }
    var refresh by remember { mutableIntStateOf(0) }
    var catalog by remember { mutableStateOf<CodexNativeCloudManager.Catalog?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var legacy by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<CodexNativeCloudManager.Session?>(null) }
    var startBusy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(enabled, account, refresh, legacy) {
        catalog = null
        selected = null
        error = null
        loading = false
        if (!enabled || legacy) return@LaunchedEffect
        if (account == null) {
            error = R.string.codex_native_cloud_signin
            return@LaunchedEffect
        }
        loading = true
        try {
            catalog = manager.catalog()
        } catch (_: TimeoutCancellationException) {
            error = R.string.codex_native_cloud_pending
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: CodexNativeCloudManager.Unavailable) {
            error = R.string.codex_native_cloud_unavailable
        } catch (_: CodexNativeCloudManager.RuntimeChanged) {
            error = R.string.codex_native_cloud_runtime_changed
        } catch (failure: NativeCodexCloudClient.CloudFailure) {
            error = if (failure.code in setOf("login_required", "chatgpt_login_required", "cloud_account_required"))
                R.string.codex_native_cloud_signin else R.string.codex_native_cloud_failed
        } catch (_: Exception) {
            error = R.string.codex_native_cloud_failed
        } finally { loading = false }
    }

    if (legacy) {
        SettingsSubPage(title = stringResource(R.string.codex_native_cloud_legacy),
            onBack = { legacy = false }, scrollContent = false) { LegacyCodexCloudSettings(backend) }
        return
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.codex_cloud_title), icon = DsRoundedIcons.Cloud,
                trailing = { DsSwitch(enabled, { next ->
                    prefs.edit().putBoolean("enabled", next).apply()
                    enabled = next
                }, enabled = !startBusy) })
        }
        DsHintBanner(text = stringResource(R.string.codex_native_cloud_scope))
        if (enabled) {
            DsSettingsGroup(2) { index ->
                if (index == 0) DsSettingsRow(title = stringResource(R.string.codex_native_cloud_account),
                    subtitle = account?.let { listOfNotNull(it.email, it.plan).joinToString(" · ") }
                        ?: stringResource(R.string.codex_native_cloud_signin),
                    trailingText = stringResource(if (catalog != null) R.string.codex_native_cloud_ready
                        else R.string.codex_native_cloud_pending))
                else DsSettingsRow(title = stringResource(R.string.codex_native_cloud_refresh),
                    icon = DsRoundedIcons.Refresh, enabled = !loading && !startBusy, onClick = { refresh++ })
            }
            if (loading || startBusy) DsLoadingRow(stringResource(R.string.shared_tools_working))
            error?.let { DsHintBanner(text = stringResource(it), tone = DsStatusTone.DANGER) }
            catalog?.let { data ->
                DsSectionHeader(stringResource(R.string.codex_native_cloud_environments))
                if (data.environments.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Cloud,
                    title = stringResource(R.string.codex_native_cloud_empty_env))
                else DsSettingsGroup(data.environments.size) { index ->
                    val env = data.environments[index]
                    DsSettingsRow(title = env.name, subtitle = env.id, icon = DsRoundedIcons.Cloud,
                        showChevron = true, enabled = !startBusy, onClick = {
                            if (!startBusy) {
                                startBusy = true
                                error = null
                                scope.launch {
                                    try {
                                        val session = manager.start(data, env.id)
                                        if (catalog === data && enabled && account != null) selected = session
                                    } catch (_: TimeoutCancellationException) { error = R.string.codex_native_cloud_start_unknown }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) { error = R.string.codex_native_cloud_start_unknown }
                                    finally { startBusy = false }
                                }
                            }
                        })
                }
                DsSectionHeader(stringResource(R.string.codex_native_cloud_threads))
                if (data.threads.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Cloud,
                    title = stringResource(R.string.codex_native_cloud_empty_threads))
                else DsSettingsGroup(data.threads.size) { index ->
                    val thread = data.threads[index]
                    DsSettingsRow(title = thread.title,
                        subtitle = listOfNotNull(thread.model, thread.status).joinToString(" · ").ifBlank { thread.id },
                        showChevron = true, enabled = !startBusy, onClick = { selected = manager.open(data, thread.id) })
                }
                DsHintBanner(text = stringResource(R.string.codex_native_cloud_readonly))
            }
        }
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.codex_native_cloud_legacy),
                showChevron = true, enabled = !startBusy, onClick = { legacy = true })
        }
    }

    val snapshot = catalog
    val thread = selected
    if (enabled && snapshot != null && thread != null) {
        CodexCloudConversation(manager, thread, onBack = { selected = null; refresh++ },
            onScopeChanged = { selected = null; refresh++ })
    }
}

/** Shared entry from the existing workspace picker; never creates a local Codex thread. */
@Composable
fun CodexCloudWorkspaceDialog(backend: CodexChatBackend, onDismiss: () -> Unit) {
    SettingsSubPage(title = stringResource(R.string.codex_cloud_title), onBack = onDismiss,
        scrollContent = false) { CodexCloudSettings(backend) }
}

@Composable
private fun CodexCloudConversation(
    manager: CodexNativeCloudManager,
    session: CodexNativeCloudManager.Session,
    onBack: () -> Unit,
    onScopeChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var items by remember(session) { mutableStateOf<List<CodexNativeCloudManager.HistoryItem>>(emptyList()) }
    var next by remember(session) { mutableStateOf<String?>(null) }
    var requested by remember(session) { mutableStateOf<String?>(null) }
    var revision by remember(session) { mutableIntStateOf(0) }
    var loading by remember(session) { mutableStateOf(false) }
    var failed by remember(session) { mutableStateOf(false) }
    var submitted by remember(session) { mutableStateOf(!session.prepared) }
    var draft by remember(session) { mutableStateOf("") }
    var sending by remember(session) { mutableStateOf(false) }
    var pending by remember(session) { mutableStateOf(manager.pendingId(session) != null) }
    var connected by remember(session) { mutableStateOf(false) }
    var attachRevision by remember(session) { mutableIntStateOf(0) }
    var activeTurn by remember(session) { mutableStateOf<String?>(null) }
    var stateKnown by remember(session) { mutableStateOf(session.prepared) }
    var eventRevision by remember(session) { mutableIntStateOf(0) }
    var awaitingQueued by remember(session) { mutableStateOf(false) }
    var liveText by remember(session) { mutableStateOf("") }
    var unsupported by remember(session) { mutableStateOf(false) }
    var interrupted by remember(session) { mutableStateOf(false) }

    fun refreshHistory() { requested = null; revision++ }
    fun reconcileScope(failure: Exception): Boolean {
        if (failure is CodexNativeCloudManager.RuntimeChanged ||
            (failure is NativeCodexCloudClient.CloudFailure && failure.code == "cloud_account_changed")) {
            onScopeChanged(); return true
        }
        return false
    }
    LaunchedEffect(session, submitted, revision) {
        if (!submitted) return@LaunchedEffect
        loading = true; failed = false
        try {
            val page = manager.history(session, requested)
            items = if (requested == null) page.items else items + page.items
            next = page.nextCursor?.takeUnless { it == requested }
            val wasPending = pending
            pending = manager.pendingId(session) != null
            if (wasPending && !pending) draft = ""
            if (requested == null) {
                val before = eventRevision
                val state = manager.turnState(session)
                if (before == eventRevision) {
                    activeTurn = state.activeTurnId
                    stateKnown = true
                    if (state.activeTurnId != null) awaitingQueued = false
                }
            }
        } catch (_: TimeoutCancellationException) { failed = true }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { if (!reconcileScope(failure)) failed = true }
        finally { loading = false }
    }
    LaunchedEffect(session, submitted, attachRevision) {
        if (!submitted) return@LaunchedEffect
        connected = false
        try {
            manager.live(session).collect { event ->
                when (event.kind) {
                    "attached" -> { connected = true; refreshHistory() }
                    "turn_started" -> { eventRevision++; activeTurn = event.turnId; stateKnown = true; awaitingQueued = false; liveText = ""; unsupported = false; interrupted = false }
                    "agent_message_delta" -> { liveText = (liveText + event.text.orEmpty()).takeLast(80_000) }
                    "turn_completed" -> {
                        eventRevision++
                        if (activeTurn == event.turnId || activeTurn == null) { activeTurn = null; stateKnown = true; awaitingQueued = false }
                        liveText = ""; refreshHistory()
                    }
                    "unsupported_server_request", "unmapped_notification" -> unsupported = true
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { if (!reconcileScope(failure)) failed = true }
        finally { connected = false; if (submitted) stateKnown = false }
    }

    SettingsSubPage(title = session.thread.title, onBack = onBack) {
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(if (connected) R.string.codex_native_cloud_live else R.string.codex_native_cloud_detached),
                subtitle = session.thread.model, icon = DsRoundedIcons.Cloud,
                trailing = {
                    DsButton(text = stringResource(R.string.codex_native_cloud_refresh), enabled = !sending,
                        onClick = { refreshHistory(); attachRevision++ }, kind = DsButtonKind.TEXT)
                })
        }
        if (unsupported) DsHintBanner(text = stringResource(R.string.codex_native_cloud_unsupported))
        if (awaitingQueued) DsHintBanner(text = stringResource(R.string.codex_native_cloud_queued))
        if (pending) DsHintBanner(text = stringResource(R.string.codex_native_cloud_unknown), tone = DsStatusTone.DANGER)
        if (interrupted) DsHintBanner(text = stringResource(R.string.codex_native_cloud_interrupt_ack))
        if (loading) DsLoadingRow(stringResource(R.string.shared_tools_working))
        if (failed) DsHintBanner(text = stringResource(R.string.codex_native_cloud_failed), tone = DsStatusTone.DANGER)
        if (next != null) DsButton(text = stringResource(R.string.codex_native_cloud_more_history),
            enabled = !loading, onClick = { requested = next; revision++ })
        for (item in items.asReversed()) {
            DsGroupedCard {
                Column(Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.md)) {
                    val label = when (item.kind) {
                        "user_message" -> R.string.codex_native_cloud_user
                        "agent_message" -> R.string.codex_native_cloud_assistant
                        "command_execution" -> R.string.codex_native_cloud_command
                        "file_change" -> R.string.codex_native_cloud_files
                        else -> R.string.codex_native_cloud_other_item
                    }
                    Text(stringResource(label), style = AntiGemDesign.typography.rowTitle)
                    if (item.text.isNotBlank()) SelectionContainer {
                        Text(item.text, style = AntiGemDesign.typography.rowSubtitle)
                    }
                }
            }
        }
        if (liveText.isNotBlank()) DsGroupedCard {
            SelectionContainer { Text(liveText, modifier = Modifier.padding(AntiGemDesign.spacing.md),
                style = AntiGemDesign.typography.rowSubtitle) }
        }
        DsTextField(value = draft, onValueChange = { draft = it }, label = stringResource(R.string.codex_cloud_prompt),
            enabled = !sending && !pending, singleLine = false, minLines = 3)
        DsButton(text = stringResource(R.string.codex_native_cloud_send),
            enabled = draft.isNotBlank() && !sending && !pending && stateKnown && !awaitingQueued && activeTurn == null,
            kind = DsButtonKind.PRIMARY, modifier = Modifier.fillMaxWidth(), onClick = {
                if (!sending && !pending && stateKnown && !awaitingQueued && activeTurn == null && draft.isNotBlank()) {
                    sending = true; failed = false; interrupted = false
                    val message = draft
                    val before = eventRevision
                    scope.launch {
                        try {
                            val receipt = manager.send(session, message)
                            draft = ""
                            if (before == eventRevision) {
                                activeTurn = receipt.turnId
                                stateKnown = receipt.turnId != null
                                awaitingQueued = receipt.kind == "queued"
                            }
                            submitted = true
                            refreshHistory()
                            if (!connected) attachRevision++
                        } catch (_: TimeoutCancellationException) {
                            failed = true
                            pending = manager.pendingId(session) != null
                            if (pending) { submitted = true; stateKnown = false; refreshHistory() }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            if (!reconcileScope(failure)) {
                                failed = true
                                pending = manager.pendingId(session) != null
                                if (pending) { submitted = true; stateKnown = false; refreshHistory() }
                            }
                        } finally { sending = false }
                    }
                }
            })
        val turn = activeTurn
        if (turn != null) DsButton(text = stringResource(R.string.codex_native_cloud_interrupt),
            enabled = !sending && !interrupted, onClick = {
                if (!sending) {
                    sending = true
                    scope.launch {
                        try { manager.interrupt(session, turn); interrupted = true; refreshHistory() }
                        catch (_: TimeoutCancellationException) { failed = true; refreshHistory() }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { if (!reconcileScope(failure)) { failed = true; refreshHistory() } }
                        finally { sending = false }
                    }
                }
            })
    }
}
