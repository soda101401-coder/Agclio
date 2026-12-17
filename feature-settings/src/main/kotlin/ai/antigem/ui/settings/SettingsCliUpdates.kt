package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsExpandableContent
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsMorphingContent
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSelectionCheck
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTextLogPanel
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared explicit read-only check followed by a separate, user-initiated update. */
@Composable
internal fun ComponentUpdateActions(
    owner: Any,
    installedVersion: String?,
    enabled: Boolean,
    busy: Boolean,
    revision: Any?,
    isCurrent: () -> Boolean = { true },
    queryLatest: suspend () -> String,
    onUpdate: () -> Unit,
) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // Keep each query's result in its original component/environment, independent of recomposition.
    val check = rememberComponentUpdateCheck(owner, installedVersion, revision, busy)
    AgentSettingAction(stringResource(R.string.bridge_ui_check_for_updates), DsRoundedIcons.Download,
        enabled = enabled && !busy && !check.checking, busy = check.checking) {
        if (isCurrent()) check.start(scope, queryLatest) else check.targetChanged()
    }
    val updateResult = check.result
    DsExpandableContent(expanded = updateResult != null) {
        DsMorphingContent(
            targetState = updateResult,
            modifier = Modifier.fillMaxWidth(),
            contentKey = { r ->
                when {
                    r == null -> 0
                    r.isFailure -> 1
                    else -> 2
                }
            },
            label = "component_update_result"
        ) { res ->
            Column(Modifier.fillMaxWidth()) {
                res?.exceptionOrNull()?.let {
                    if (it is ComponentTargetChangedException) {
                        DsHintBanner(text = stringResource(R.string.agclio_settings_component_target_changed), tone = DsStatusTone.DANGER)
                    } else CliIssueSummary(stringResource(R.string.cli_panel_check_failed), it.message)
                }
                res?.getOrNull()?.let { latest ->
                    val comparison = installedVersion?.let {
                        if (it == latest) 0 else ai.antigem.data.local.SharedTools.compareCliVersions(latest, it)
                    }
                    val message = when {
                        comparison == 0 -> stringResource(R.string.agclio_component_up_to_date, latest)
                        comparison != null && comparison < 0 -> stringResource(R.string.agclio_component_current_newer, latest)
                        comparison != null -> stringResource(R.string.plugin_repositories_tab_update_available, installedVersion.orEmpty(), latest)
                        else -> stringResource(R.string.agclio_component_version_unknown, latest)
                    }
                    Text(message, style = AgclioDesign.typography.rowSubtitle,
                        modifier = Modifier.padding(horizontal = AgclioDesign.spacing.md, vertical = AgclioDesign.spacing.xxs),
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (comparison == null || comparison > 0) {
                        AgentSettingAction(stringResource(R.string.agclio_cli_update), DsRoundedIcons.Download,
                            enabled = enabled && !busy && !check.checking) {
                            if (isCurrent()) {
                                check.clear()
                                onUpdate()
                            } else check.targetChanged()
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberComponentUpdateCheck(owner: Any, installedVersion: String?, revision: Any?, busy: Boolean): ComponentUpdateCheck {
    val check = remember(owner, installedVersion, revision, busy) { ComponentUpdateCheck() }
    androidx.compose.runtime.DisposableEffect(check) {
        onDispose { check.cancel() }
    }
    return check
}

private class ComponentTargetChangedException : IllegalStateException()

internal class ComponentUpdateCheck {
    private var activeJob: kotlinx.coroutines.Job? = null
    var checking by mutableStateOf(false)
        private set
    var result by mutableStateOf<Result<String>?>(null)
        private set

    fun clear() { result = null }

    fun targetChanged() {
        result = Result.failure(ComponentTargetChangedException())
    }

    fun cancel() {
        val job = activeJob
        activeJob = null
        job?.cancel()
        checking = false
    }

    fun start(scope: kotlinx.coroutines.CoroutineScope, queryLatest: suspend () -> String) {
        if (checking) return
        checking = true
        clear()
        lateinit var job: kotlinx.coroutines.Job
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val latest = queryLatest()
                if (activeJob === job) result = Result.success(latest)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (activeJob === job) result = Result.failure(failure)
            } finally {
                if (activeJob === job) {
                    activeJob = null
                    checking = false
                }
            }
        }
        activeJob = job
        job.start()
    }
}

@Composable
internal fun AgentCliUpdateAction(
    agent: String,
    runtime: ai.antigem.data.local.RuntimeEnvironment,
    installedVersion: String?,
    enabled: Boolean,
    busy: Boolean,
    revision: Any?,
    onUpdate: () -> Unit,
) {
    val context = LocalContext.current
    val auth = remember(context) { ai.antigem.data.preferences.AuthPreferences.getInstance(context) }
    val remoteMode by remember(auth) { auth.observeRemoteMode() }.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
    val endpoint by auth.agyBridgeHttpUrl.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl)
    val hub by auth.agyHubUrl.collectAsState(initial = ai.antigem.data.preferences.AuthPreferences.currentHubUrl)
    val remote = remember(remoteMode, endpoint, hub) { ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() }
    val headers by remember(auth) { auth.observeRemoteRequestHeaders() }.collectAsState(
        initial = ai.antigem.data.preferences.AuthPreferences.currentFramedHeader to
            ai.antigem.data.preferences.AuthPreferences.edgeHeader())
    val (header, edge) = headers
    val identity = runtime.identity
    val owner = if (remote) listOf(agent, endpoint.trimEnd('/'), header, edge) else listOf(agent, identity)
    fun isCurrent(): Boolean {
        val currentRemote = ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
        return currentRemote == remote && if (remote) {
            endpoint.trimEnd('/') == ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl.trimEnd('/') &&
                header == ai.antigem.data.preferences.AuthPreferences.currentFramedHeader &&
                edge == ai.antigem.data.preferences.AuthPreferences.edgeHeader()
        } else ai.antigem.data.local.RuntimeEnvironments.current(context).identity == identity
    }
    ComponentUpdateActions(owner, installedVersion, enabled, busy, revision,
        isCurrent = ::isCurrent,
        queryLatest = {
            if (!isCurrent()) throw ComponentTargetChangedException()
            if (remote) ai.antigem.data.agent.remoteLatestCliVersion(agent)
            else ai.antigem.data.local.SharedTools.latestCliVersion(context, agent, runtime.id)
        }, onUpdate = onUpdate)
}

/** Keep technical output off the action path without discarding the original detail. */
@Composable
internal fun CliIssueSummary(summary: String, detail: String?) {
    val title = stringResource(R.string.cli_panel_details)
    val hasDetail = !detail.isNullOrBlank() && detail != summary
    var open by remember(summary, detail) { mutableStateOf(false) }
    DsHintBanner(
        text = summary, tone = DsStatusTone.DANGER,
        actionLabel = title.takeIf { hasDetail }, onAction = { open = true }
    )
    if (open && hasDetail) SettingsFormDialog(title = title, onDismiss = { open = false }) {
        DsTextLogPanel(text = detail.orEmpty())
    }
}

/** CLI presentation only; native jobs own execution and log state. */
@Composable
internal fun managedCliVersion(agent: String, runtimeId: String, inventoryRevision: Long): String? {
    val context = LocalContext.current
    val version by produceState<String?>(null, context, agent, runtimeId, inventoryRevision) {
        value = null
        value = withContext(Dispatchers.IO) { LocalCliJobs.installedVersion(context, agent, runtimeId) }
    }
    return version
}

@Composable
internal fun AgentCliJobFeedback(kind: String?, running: Boolean, exitCode: Int?, log: String,
    agent: String? = null, local: LocalCliJobs.JobState? = null) {
    val active = local?.running ?: running
    val action = local?.kind ?: kind ?: if (active) "install" else return
    val result = if (local != null) local.exitCode else exitCode
    val output = local?.log ?: log
    val title = stringResource(if (action == "update") R.string.agclio_cli_update else R.string.agclio_cli_install)
    Column(Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.sm)) {
        DsMorphingContent(
            targetState = active,
            modifier = Modifier.fillMaxWidth(),
            label = "agent_cli_job_feedback"
        ) { isActive ->
            Column(Modifier.fillMaxWidth()) {
                if (isActive) {
                    ComponentTransferProgress(
                        label = stringResource(R.string.agclio_cli_running, title),
                        downloaded = local?.downloadedBytes,
                        total = local?.totalBytes,
                        processingLabel = if (local?.extracting == true) stringResource(R.string.component_transfer_unpacking) else null
                    )
                    if (local != null && agent != null) {
                        DsButton(text = stringResource(R.string.accounts_ui_cancel), kind = DsButtonKind.TEXT,
                            onClick = { local.runtimeId?.let { LocalCliJobs.cancel(it, agent) } })
                    }
                } else {
                    val status = when (result) {
                        0 -> stringResource(R.string.agclio_cli_complete, title)
                        null -> stringResource(R.string.agclio_cli_finished, title)
                        130 -> if (local != null) stringResource(R.string.agclio_settings_cli_cancelled) else stringResource(R.string.cli_panel_job_failed, title)
                        else -> stringResource(R.string.cli_panel_job_failed, title)
                    }
                    if (result != null && result != 0 && !(local != null && result == 130)) DsHintBanner(text = status, tone = DsStatusTone.DANGER)
                    else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        if (result == 0) DsSelectionCheck()
                        Text(status, style = AgclioDesign.typography.rowSubtitle)
                    }
                }
            }
        }
        val failed = !active && result != null && result != 0 && !(local != null && result == 130)
        if (output.isNotBlank() || failed) {
            AgentSettingsDetails(stringResource(R.string.cli_panel_job_details), DsRoundedIcons.Terminal, standalone = false) {
                if (failed) Text(stringResource(R.string.main_ui_finished_exit, result.toString()))
                if (output.isNotBlank()) DsTextLogPanel(text = output)
            }
        }
    }
}
