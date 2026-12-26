package ai.antigem.ui.settings

import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import ai.antigem.core.resources.R
import ai.antigem.data.local.LinuxEnvironmentBackups
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.designsystem.DsAnchoredChoiceRow
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsDangerRow
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsProgress
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionFooter
import ai.antigem.ui.designsystem.DsSelectionSheet
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import ai.antigem.ui.designsystem.DsLoadingRow
import androidx.compose.ui.unit.dp

private data class BackupConfirmation(val operation: String, val distro: LinuxTerminalRuntime,
    val backup: LinuxEnvironmentBackups.Info? = null, val identity: String? = null)

@Composable
internal fun LinuxEnvironmentBackupSettings(cardBg: Color, distro: LinuxTerminalRuntime,
    report: LinuxEnvironmentManager.EnvironmentReport?, maintenanceBusy: Boolean,
    onBusyChanged: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var backups by remember { mutableStateOf<List<LinuxEnvironmentBackups.Info>>(emptyList()) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingExport by rememberSaveable { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    // Worker callbacks can arrive from IO; only immutable values cross threads.
    val progressFlow = remember { kotlinx.coroutines.flow.MutableStateFlow(LinuxEnvironmentBackups.Progress("VERIFYING")) }
    val progress by progressFlow.collectAsStateWithLifecycle()
    var error by remember { mutableStateOf<String?>(null) }
    var outcome by remember { mutableStateOf<Int?>(null) }
    var revision by remember { mutableStateOf(0) }
    var confirmation by remember { mutableStateOf<BackupConfirmation?>(null) }
    var showBackupPicker by remember(distro) { mutableStateOf(false) }
    var detailsBackupId by remember(distro) { mutableStateOf<String?>(null) }

    fun perform(block: suspend ((LinuxEnvironmentBackups.Progress) -> Unit) -> Unit) {
        if (job != null) return
        error = null
        outcome = null
        progressFlow.value = LinuxEnvironmentBackups.Progress("VERIFYING")
        onBusyChanged(true)
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                block { progressFlow.value = it }
                outcome = R.string.linux_backup_done
            } catch (cancelled: CancellationException) {
                outcome = R.string.linux_backup_cancelled
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: failure.javaClass.simpleName
            } finally {
                job = null
                revision++
                onBusyChanged(false)
            }
        }.also { it.start() }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) perform { callback ->
            val info = LinuxEnvironmentBackups.importBackup(context, uri, callback)
            selectedId = info.id
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        val id = pendingExport
        pendingExport = null
        if (uri != null && id != null) perform { callback ->
            LinuxEnvironmentBackups.export(context, id, uri, callback)
        }
    }
    LaunchedEffect(revision) {
        try { backups = LinuxEnvironmentBackups.list(context) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: failure.javaClass.simpleName }
    }

    val visible = backups.filter { it.distro == distro }
    val selected = visible.firstOrNull { it.id == selectedId } ?: visible.firstOrNull()
    val busy = job != null
    val idle = report?.admission == "IDLE" && report.state != "INTERRUPTED" &&
        !maintenanceBusy && !busy
    val restoreAllowed = idle && LinuxEnvironmentManager.canInstall() &&
        (report?.identity != null || report?.state == "NOT_INSTALLED")

    DsHintBanner(text = stringResource(R.string.linux_backup_warning), tone = DsStatusTone.WARNING)

    fun backupLabel(item: LinuxEnvironmentBackups.Info): String =
        "${DateFormat.getDateTimeInstance().format(Date(item.createdAt))} · ${Formatter.formatFileSize(context, item.archiveBytes)}"

    when {
        selected == null -> Text(
            stringResource(R.string.linux_backup_empty),
            style = AgclioDesign.typography.rowSubtitle,
        )
        !busy && visible.size in 2..5 -> DsGroupedCard(containerColor = cardBg) {
            DsAnchoredChoiceRow(
                title = stringResource(R.string.linux_backup_selected),
                options = visible.map { DsSegmentOption(it.id, backupLabel(it)) },
                selected = selected.id,
                onSelect = { id -> selectedId = id },
            )
        }
        else -> DsSettingsGroup(1) {
            val canChoose = !busy && visible.size >= 6
            DsSettingsRow(
                title = stringResource(R.string.linux_backup_selected),
                subtitle = backupLabel(selected),
                showChevron = canChoose,
                onClick = if (canChoose) ({ showBackupPicker = true }) else null,
            )
        }
    }
    if (showBackupPicker && !busy && visible.size >= 6) {
        DsSelectionSheet(
            title = stringResource(R.string.linux_backup_selected),
            items = visible,
            selectedItem = selected,
            itemLabel = ::backupLabel,
            itemKey = { it.id },
            onSelect = { item ->
                selectedId = item.id
                showBackupPicker = false
            },
            onDismiss = { showBackupPicker = false },
            searchPlaceholder = stringResource(R.string.agclio_settings_picker_search),
            clearSearchDescription = stringResource(R.string.team_dot_models_search_clear_cd),
            emptyTitle = stringResource(R.string.agclio_settings_picker_empty),
        )
    }
    selected?.let { item ->
        DsSettingsGroup(1) {
            DsSettingsRow(
                title = stringResource(R.string.linux_settings_diagnostics),
                showChevron = true,
                onClick = { detailsBackupId = item.id },
            )
        }
    }
    visible.firstOrNull { it.id == detailsBackupId }?.let { item ->
        SettingsSheet(
            title = stringResource(R.string.linux_settings_diagnostics),
            onDismiss = { detailsBackupId = null },
        ) {
            Text(
                stringResource(
                    R.string.linux_backup_details,
                    item.distro.title, item.entries.toString(), Formatter.formatFileSize(context, item.bytes),
                    item.image, item.sha256, item.source,
                ),
                style = AgclioDesign.typography.rowSubtitle,
            )
            DsSectionFooter(text = stringResource(R.string.linux_backup_unknown))
        }
    }
    val actions = mutableListOf<Pair<String, () -> Unit>>()
    if (busy) {
        if (progress.cancellable) actions.add(stringResource(R.string.linux_maintenance_cancel) to {
            if (progressFlow.value.cancellable) job?.cancel()
        })
    } else {
        actions.add(stringResource(R.string.linux_backup_import) to { importer.launch(arrayOf("*/*")) })
        if (idle && report?.installedImage != null) actions.add(stringResource(R.string.linux_backup_create) to {
            confirmation = BackupConfirmation("CREATE", distro)
        })
        if (selected != null) {
            actions.add(stringResource(R.string.linux_backup_export) to { confirmation = BackupConfirmation("EXPORT", distro, selected) })
        }
    }
    if (actions.isNotEmpty()) DsSettingsGroup(actions.size, containerColor = cardBg, dividerStartIndent = 54.dp) { index ->
        val action = actions[index]
        val icon = when (action.first) {
            stringResource(R.string.linux_backup_create) -> DsRoundedIcons.Add
            stringResource(R.string.linux_backup_export) -> DsRoundedIcons.Upload
            stringResource(R.string.linux_maintenance_cancel) -> DsRoundedIcons.Stop
            else -> DsRoundedIcons.Download
        }
        DsSettingsRow(title = action.first, icon = icon, showChevron = false, onClick = action.second)
    }
    if (!busy && selected != null) {
        DsSettingsGroup(if (restoreAllowed) 2 else 1, containerColor = cardBg) { index ->
            if (restoreAllowed && index == 0) {
                DsDangerRow(
                    label = stringResource(R.string.linux_backup_restore),
                    icon = DsRoundedIcons.History,
                    standalone = false,
                    onClick = { confirmation = BackupConfirmation("RESTORE", distro, selected, report?.identity) },
                )
            } else {
                DsDangerRow(
                    label = stringResource(R.string.linux_backup_delete),
                    icon = DsRoundedIcons.Delete,
                    standalone = false,
                    onClick = { confirmation = BackupConfirmation("DELETE", distro, selected) },
                )
            }
        }
    }
    if (busy) {
        val phase = stringResource(when (progress.phase) {
            "BACKING_UP" -> R.string.linux_backup_backing_up
            "IMPORTING" -> R.string.linux_backup_importing
            "EXPORTING" -> R.string.linux_backup_exporting
            "RESTORING" -> R.string.linux_backup_restoring
            "COMMITTING" -> R.string.linux_backup_committing
            else -> R.string.linux_backup_verifying
        })
        val bytes = Formatter.formatFileSize(context, progress.bytes)
        val total = progress.total?.let { " / " + Formatter.formatFileSize(context, it) }.orEmpty()
        val label = stringResource(R.string.linux_backup_working, phase, bytes + total)
        val totalBytes = progress.total?.takeIf { it > 0 }
        ComponentTransferProgress(
            label = label,
            progress = totalBytes?.let { (progress.bytes.toDouble() / it).toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth()
        )
    }
    error?.let { DsHintBanner(text = stringResource(R.string.linux_backup_failed, it), tone = DsStatusTone.WARNING) }
    outcome?.let { Text(stringResource(it), style = AgclioDesign.typography.rowSubtitle) }

    confirmation?.let { request ->
        val title = stringResource(when (request.operation) {
            "CREATE" -> R.string.linux_backup_create
            "EXPORT" -> R.string.linux_backup_export
            "RESTORE" -> R.string.linux_backup_restore
            else -> R.string.linux_backup_delete
        })
        val message = when (request.operation) {
            "CREATE" -> stringResource(R.string.linux_backup_warning)
            "EXPORT" -> stringResource(R.string.linux_backup_export_warning)
            "RESTORE" -> stringResource(R.string.linux_backup_restore_warning, request.distro.title)
            else -> stringResource(R.string.linux_backup_delete_warning)
        }
        DsConfirmDialog(title = title, message = message, confirmLabel = title,
            dismissLabel = stringResource(R.string.accounts_ui_cancel),
            destructive = request.operation in setOf("RESTORE", "DELETE"),
            onDismiss = { confirmation = null },
            onConfirm = {
                confirmation = null
                when (request.operation) {
                    "CREATE" -> perform { callback ->
                        selectedId = LinuxEnvironmentBackups.create(context, request.distro, callback).id
                    }
                    "EXPORT" -> {
                        val info = checkNotNull(request.backup)
                        pendingExport = info.id
                        exporter.launch(info.distro.container + "-" + info.createdAt + ".agclio-linux")
                    }
                    "RESTORE" -> perform { callback ->
                        LinuxEnvironmentBackups.restore(context, checkNotNull(request.backup).id,
                            request.distro, request.identity, callback)
                    }
                    "DELETE" -> perform { LinuxEnvironmentBackups.delete(context, checkNotNull(request.backup).id) }
                }
            })
    }
}
