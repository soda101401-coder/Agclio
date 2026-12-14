package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsEmptyState
import ai.antigem.ui.designsystem.DsGroupedCard
import androidx.compose.foundation.layout.navigationBarsPadding
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent

import ai.antigem.ui.designsystem.DsLoadingRow

import ai.antigem.ui.designsystem.DsStatusTone

import ai.antigem.ui.designsystem.DsHintBanner

import ai.antigem.theme.AgclioDesign

import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalResources
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.SharedAndroidSdk
import ai.antigem.data.local.SharedTool
import ai.antigem.data.local.SharedToolInventory
import ai.antigem.data.local.SharedTools
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsActionItem
import ai.antigem.theme.AppColors
import ai.antigem.theme.QuotaGreen
import ai.antigem.ui.designsystem.DsAnchoredPopup
import ai.antigem.ui.designsystem.DsConfirmDialog
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsIconButton
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.Icon
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalUriHandler
import ai.antigem.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import android.text.format.Formatter
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun SharedToolsScreen(cardBg: Color) {
    val resources = LocalResources.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val states by SharedTools.states.collectAsState()
    val runtimeFlow = remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
    val runtime by runtimeFlow.collectAsState(initial = ai.antigem.data.local.RuntimeEnvironments.current(context))
    // Completion revisions survive StateFlow conflation for very short version changes.
    val revisions = states.mapValues { it.value.inventoryRevision }
    var inventoryRetry by remember { mutableStateOf(0) }
    val inventoryResult by produceState<Result<Map<SharedTool, ai.antigem.data.local.SharedToolInventory>>?>(null, revisions, inventoryRetry) {
        value = null
        try {
            value = Result.success(SharedTools.inventory(context))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            value = Result.failure(failure)
        }
    }
    val inventory = inventoryResult?.getOrNull()
    val sdkStatus by produceState<SharedAndroidSdk.SdkStatus?>(null, revisions, runtime.id) {
        value = SharedAndroidSdk.prepare(context, runtime.id)
    }
    val currentEnvDevTools by produceState<Map<SharedTool, SharedTools.EnvToolStatus>>(emptyMap(), revisions, inventoryRetry, runtime.id) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val currentId = runtime.id
            val env = SharedTools.installedEnvironment(context, currentId)
                ?: return@withContext emptyMap()
            SharedTool.entries.filterNot { it.sdkData }.associateWith { tool ->
                SharedTools.inspectEnvironmentDevTool(context, env, tool)
            }
        }
    }
    var menuTool by remember { mutableStateOf<SharedTool?>(null) }
    var licenseTool by remember { mutableStateOf<SharedTool?>(null) }
    var confirmRemoveTool by remember { mutableStateOf<SharedTool?>(null) }
    confirmRemoveTool?.let { tool ->
        val sizeText = inventory?.get(tool)?.takeIf { it.bytes > 0L }?.let { Formatter.formatFileSize(context, it.bytes) }
        val envTool = currentEnvDevTools[tool]
        val hasEnvInstall = envTool?.installed == true && envTool.compatible
        val hasStoreInstall = inventory?.get(tool)?.let { it.active != null || it.releases.isNotEmpty() } == true
        DsConfirmDialog(
            title = resources.getString(R.string.agclio_shared_tool_ui_uninstall_title, tool.title),
            message = when {
                hasStoreInstall && hasEnvInstall -> resources.getString(
                    R.string.agclio_shared_tool_ui_remove_both, tool.title, sizeText?.let { resources.getString(R.string.agclio_shared_tool_ui_remove_size, it) }.orEmpty()
                )
                hasEnvInstall -> resources.getString(R.string.agclio_shared_tool_ui_remove_environment, tool.title)
                else -> resources.getString(
                    R.string.agclio_shared_tool_ui_remove_store, tool.title, sizeText?.let { resources.getString(R.string.agclio_shared_tool_ui_remove_size, it) }.orEmpty()
                )
            },
            confirmLabel = resources.getString(R.string.agclio_shared_tool_ui_uninstall),
            dismissLabel = resources.getString(R.string.accounts_ui_cancel),
            destructive = true,
            onDismiss = { confirmRemoveTool = null },
            onConfirm = {
                confirmRemoveTool = null
                SharedTools.remove(context, tool)
            }
        )
    }
    val uriHandler = LocalUriHandler.current
    licenseTool?.let { tool ->
        SettingsSheet(
            title = stringResource(R.string.shared_tools_sdk_license),
            onDismiss = { licenseTool = null }
        ) {
            Text(
                stringResource(R.string.shared_tools_sdk_license_note),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            DsGroupedCard {
                Column(Modifier.fillMaxWidth()) {
                    DsActionItem(
                        text = { Text(stringResource(R.string.shared_tools_sdk_terms)) },
                        onClick = { uriHandler.openUri("https://developer.android.com/studio#terms-and-conditions") }
                    )
                    DsActionItem(
                        text = { Text(stringResource(R.string.shared_tools_sdk_accept)) },
                        onClick = { licenseTool = null; SharedTools.install(context, tool, acceptedSdkLicense = true) }
                    )
                    DsActionItem(
                        text = { Text(stringResource(R.string.shared_tools_sdk_cancel)) },
                        onClick = { licenseTool = null }
                    )
                }
            }
        }
    }
    SettingsPageBody {
        if (inventoryResult == null) DsLoadingRow(stringResource(R.string.shared_tools_loading))
        inventoryResult?.exceptionOrNull()?.let { error ->
            DsHintBanner(text = error.message.orEmpty(), tone = DsStatusTone.DANGER)
        }
        inventory?.let { data ->
            Text(stringResource(R.string.shared_tools_storage,
                Formatter.formatFileSize(context, data.values.sumOf { it.bytes })),
                style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val cacheBytes = data.values.sumOf { it.cacheBytes }
            if (cacheBytes > 0L) Text(stringResource(R.string.shared_tools_cached_downloads,
                Formatter.formatFileSize(context, cacheBytes)),
                style = AgclioDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        CliRepositoryImportSection(cardBg = cardBg, runtime = runtime, refreshRevision = inventoryRetry)
        val pendingImportTools = remember(inventory, currentEnvDevTools, runtime.id) {
            SharedTool.entries.filter { tool ->
                !tool.sdkData &&
                    tool != SharedTool.ANDROID_BUILD_TOOLS &&
                    tool != SharedTool.GIT &&
                    inventory?.get(tool)?.active != null &&
                    currentEnvDevTools[tool]?.let { it.installed && it.compatible } != true &&
                    SharedTools.canImportPortableTool(context, tool)
            }
        }
        val anyImportBusy = pendingImportTools.any { states[it]?.running == true }
        if (pendingImportTools.isNotEmpty()) {
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(
                    title = resources.getString(R.string.agclio_shared_tool_ui_offline_import_into, ai.antigem.data.local.RuntimeEnvironments.independentDistro(runtime)?.title ?: runtime.id),
                    subtitle = resources.getString(R.string.agclio_shared_tool_ui_offline_import_detail, pendingImportTools.size),
                    enabled = !anyImportBusy,
                    onClick = { SharedTools.importAllStoreToolsToCurrentEnvironment(context) }
                )
            }
        }
        val groups = listOf(
            R.string.shared_tools_languages to listOf(SharedTool.NODE, SharedTool.PYTHON, SharedTool.BUN, SharedTool.GO, SharedTool.RUST, SharedTool.JAVA, SharedTool.UV),
            R.string.shared_tools_commands to listOf(SharedTool.GIT, SharedTool.RIPGREP, SharedTool.JQ, SharedTool.FD),
            R.string.shared_tools_build to listOf(SharedTool.GRADLE, SharedTool.CMAKE, SharedTool.NINJA),
            R.string.shared_tools_android to listOf(SharedTool.ANDROID_BUILD_TOOLS, SharedTool.ANDROID_PLATFORM_36,
                SharedTool.ANDROID_PLATFORM_37_1, SharedTool.ANDROID_JAVA_TOOLS, SharedTool.ANDROID_NDK_28)
        )
        groups.forEach { (label, tools) ->
            DsSectionHeader(stringResource(label))
            if (label == R.string.shared_tools_android) {
                var showSdkNote by remember { mutableStateOf(false) }
                DsDisclosureHeader(title = resources.getString(R.string.agclio_shared_tool_ui_sdk_note), expanded = showSdkNote, onToggle = { showSdkNote = !showSdkNote }, compact = true)
                DsExpandableContent(expanded = showSdkNote) {
                    Text(stringResource(R.string.shared_tools_android_note), style = AgclioDesign.typography.rowSubtitle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val sdk = sdkStatus
                val missing = sdk?.missing.orEmpty()
                val canImportSdk = SharedTools.canImportAndroidSdk(context, runtime.id)
                val importingSdk = states[SharedTool.ANDROID_BUILD_TOOLS]?.running == true
                DsSettingsGroup(if (canImportSdk) 2 else 1, containerColor = cardBg) { index ->
                    if (index == 1) {
                        DsSettingsRow(title = resources.getString(R.string.agclio_shared_tool_ui_sdk_import),
                            subtitle = resources.getString(R.string.agclio_shared_tool_ui_sdk_import_detail),
                            enabled = !importingSdk && sdk != null && missing.isEmpty(),
                            onClick = { SharedTools.importAndroidSdk(context, runtime.id) })
                    } else DsSettingsRow(title = stringResource(R.string.shared_tools_sdk_view),
                        subtitle = when {
                            sdk == null -> stringResource(R.string.shared_tools_loading)
                            sdk.error != null -> sdk.error
                            missing.isNotEmpty() -> missing.joinToString(" · ") { it.title }
                            else -> if (sdk.assembled) resources.getString(R.string.agclio_shared_tool_ui_sdk_installed) else resources.getString(R.string.agclio_shared_tool_ui_sdk_prepared)
                        },
                        trailingText = when {
                            sdk == null -> null
                            sdk.assembled -> stringResource(R.string.shared_tools_sdk_assembled)
                            else -> stringResource(R.string.shared_tools_sdk_pending)
                        })
                }
            }
            DsSettingsGroup(tools.size, containerColor = cardBg) { toolIndex ->
                val tool = tools[toolIndex]
                    val state = states[tool]
                    val info = inventory?.get(tool)
                    val version = info?.active
                    val hasReleases = info?.releases?.isNotEmpty() == true
                    val busy = state?.running == true
                    val retry = state?.retryInstall == true
                    val downloadedBytes = state?.downloadedBytes
                    val totalBytes = state?.totalBytes
                    val extracting = state?.extracting == true
                    val downloadFraction = if (extracting) null else componentTransferFraction(downloadedBytes, totalBytes)
                    val envTool = currentEnvDevTools[tool]
                    val readyInEnv = envTool?.installed == true && envTool.compatible
                    val needsEnvImport = !tool.sdkData && tool != SharedTool.ANDROID_BUILD_TOOLS &&
                        version != null && !readyInEnv && SharedTools.canImportPortableTool(context, tool)
                    val installedAny = version != null || readyInEnv || hasReleases
                    val activeInstalled = readyInEnv || (version != null && !needsEnvImport)
                    val installedVersion = if (readyInEnv) envTool?.version ?: version else version
                    val check = rememberComponentUpdateCheck(
                        runtime.identity to tool.id,
                        installedVersion,
                        Triple(state?.inventoryRevision, inventoryRetry, version),
                        busy
                    )
                    val checkResult = check.result
                    val latest = checkResult?.getOrNull()
                    val comparison = latest?.let { latestVer ->
                        installedVersion?.let { current ->
                            if (latestVer == current) 0 else SharedTools.compareCliVersions(latestVer, current)
                        }
                    }
                    val hasUpdate = latest != null && (comparison == null || comparison > 0)
                    val isChecking = check.checking
                    val baseVersionLabel = when {
                        readyInEnv -> envTool?.version ?: version ?: resources.getString(R.string.agclio_shared_tool_ui_installed)
                        needsEnvImport -> resources.getString(R.string.agclio_shared_tool_ui_store_not_imported, version.orEmpty())
                        version != null -> version
                        else -> resources.getString(R.string.agclio_shared_tool_ui_installed)
                    }
                    val status = when {
                        busy && extracting -> resources.getString(R.string.agclio_shared_tool_ui_extracting)
                        busy && downloadFraction != null -> "${(downloadFraction * 100).toInt()}%"
                        busy && downloadedBytes != null -> stringResource(R.string.shared_tools_downloaded,
                            Formatter.formatFileSize(context, downloadedBytes))
                        busy -> stringResource(R.string.shared_tools_working)
                        activeInstalled && isChecking -> resources.getString(R.string.agclio_shared_tool_ui_checking_version, baseVersionLabel)
                        activeInstalled && checkResult?.isFailure == true -> resources.getString(R.string.agclio_shared_tool_ui_failed_version, baseVersionLabel)
                        activeInstalled && hasUpdate ->
                            if (installedVersion != null) "$installedVersion → $latest" else resources.getString(R.string.agclio_shared_tool_ui_available_version, latest.orEmpty())
                        activeInstalled && comparison == 0 -> resources.getString(R.string.agclio_shared_tool_ui_latest_version, baseVersionLabel)
                        activeInstalled && comparison != null && comparison < 0 -> resources.getString(R.string.agclio_shared_tool_ui_newer_version, baseVersionLabel)
                        readyInEnv -> envTool?.version ?: version ?: resources.getString(R.string.agclio_shared_tool_ui_installed)
                        version != null -> version
                        hasReleases -> resources.getString(R.string.agclio_shared_tool_ui_mount_paused)
                        inventoryResult?.isFailure == true -> resources.getString(R.string.agclio_shared_tool_ui_read_failed)
                        inventory == null -> stringResource(R.string.shared_tools_loading)
                        else -> tool.source
                    }
                    val sizeLabel = info?.takeIf { it.bytes > 0L }?.let { Formatter.formatFileSize(context, it.bytes) }
                    val showSize = sizeLabel != null && installedAny && !busy && !isChecking && !hasUpdate && checkResult?.isFailure != true
                    val metaLine = buildList {
                        add(status)
                        if (showSize) add(sizeLabel!!)
                    }.joinToString(" · ")
                    val canSwitchToNative = tool != SharedTool.GIT && SharedTools.canInstallNative(context, tool)
                    val cacheBytes = info?.cacheBytes ?: 0L
                    val hasMenuItems = installedAny || canSwitchToNative || cacheBytes > 0L

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = SettingsDesign.PageGutter, vertical = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = tool.title,
                                    style = AgclioDesign.typography.rowTitle,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (readyInEnv || (version != null && !needsEnvImport)) {
                                        Box(
                                            Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(QuotaGreen)
                                        )
                                    }
                                    Text(
                                        text = metaLine,
                                        style = AgclioDesign.typography.rowSubtitle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                            when {
                                busy -> DsButton(
                                    text = stringResource(R.string.shared_tools_cancel),
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT,
                                    minHeight = 34.dp,
                                    onClick = { SharedTools.cancel(tool) }
                                )
                                retry -> DsButton(
                                    text = stringResource(R.string.shared_tools_retry),
                                    kind = DsButtonKind.PRIMARY,
                                    size = DsButtonSize.COMPACT,
                                    minHeight = 34.dp,
                                    enabled = SharedTools.supported(context),
                                    onClick = {
                                        check.clear()
                                        if (tool.sdkData) licenseTool = tool
                                        else SharedTools.install(context, tool)
                                    }
                                )
                                !installedAny -> DsButton(
                                    text = stringResource(R.string.shared_tools_install),
                                    kind = DsButtonKind.PRIMARY,
                                    size = DsButtonSize.COMPACT,
                                    minHeight = 34.dp,
                                    enabled = SharedTools.supported(context),
                                    onClick = {
                                        if (tool.sdkData) licenseTool = tool
                                        else SharedTools.install(context, tool)
                                    }
                                )
                                needsEnvImport -> DsButton(
                                    text = resources.getString(R.string.agclio_shared_tool_ui_import_current),
                                    kind = DsButtonKind.PRIMARY,
                                    size = DsButtonSize.COMPACT,
                                    minHeight = 34.dp,
                                    onClick = { SharedTools.importPortableTool(context, tool) }
                                )
                                version == null && hasReleases -> DsButton(
                                    text = resources.getString(R.string.agclio_shared_tool_ui_restore_mount),
                                    kind = DsButtonKind.SECONDARY,
                                    size = DsButtonSize.COMPACT,
                                    minHeight = 34.dp,
                                    onClick = {
                                        info?.releases?.firstOrNull()?.version?.let { v ->
                                            SharedTools.select(context, tool, v)
                                        }
                                    }
                                )
                                activeInstalled -> DsButton(
                                    text = if (hasUpdate) resources.getString(R.string.agclio_shared_tool_ui_update) else resources.getString(R.string.agclio_shared_tool_ui_check_updates),
                                    kind = if (hasUpdate) DsButtonKind.PRIMARY else DsButtonKind.TEXT,
                                    size = DsButtonSize.COMPACT,
                                    minHeight = 34.dp,
                                    loading = isChecking,
                                    enabled = SharedTools.supported(context) && !isChecking,
                                    onClick = {
                                        if (hasUpdate) {
                                            check.clear()
                                            if (tool.sdkData) licenseTool = tool
                                            else SharedTools.install(context, tool)
                                        } else {
                                            check.start(scope) { SharedTools.latestComponentVersion(context, tool) }
                                        }
                                    }
                                )
                            }

                            if (hasMenuItems && !busy) {
                                Box {
                                    DsIconButton(
                                        icon = DsRoundedIcons.More,
                                        label = resources.getString(R.string.agclio_shared_tool_ui_more_actions, tool.title),
                                        onClick = { menuTool = tool },
                                        modifier = Modifier.width(32.dp).height(40.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    DsAnchoredPopup(
                                        expanded = menuTool == tool,
                                        onDismissRequest = { if (menuTool == tool) menuTool = null },
                                        fitContent = true
                                    ) {
                                        if (installedAny) {
                                            DsActionItem(
                                                text = { Text(resources.getString(R.string.agclio_shared_tool_ui_reinstall_latest)) },
                                                leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                                enabled = SharedTools.supported(context),
                                                onClick = {
                                                    menuTool = null
                                                    check.clear()
                                                    if (tool.sdkData) licenseTool = tool
                                                    else SharedTools.install(context, tool)
                                                }
                                            )
                                        }
                                        if (info != null && info.releases.size > 1) {
                                            info.releases.forEach { release ->
                                                DsActionItem(
                                                    text = { Text(resources.getString(R.string.agclio_shared_tool_ui_switch_version, release.version)) },
                                                    leadingIcon = {
                                                        if (version == release.version) Icon(DsRoundedIcons.Check, null)
                                                        else Icon(DsRoundedIcons.Download, null)
                                                    },
                                                    selected = version == release.version,
                                                    onClick = {
                                                        menuTool = null
                                                        if (version != release.version) {
                                                            SharedTools.select(context, tool, release.version)
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                        if (canSwitchToNative) {
                                            DsActionItem(
                                                text = { Text(resources.getString(R.string.agclio_shared_tool_ui_native_package)) },
                                                leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                                                onClick = { menuTool = null; SharedTools.installNative(context, tool) }
                                            )
                                        }
                                        if (cacheBytes > 0L) {
                                            DsActionItem(
                                                text = { Text(resources.getString(R.string.agclio_shared_tool_ui_clear_cache, Formatter.formatFileSize(context, cacheBytes))) },
                                                leadingIcon = { Icon(DsRoundedIcons.Delete, null) },
                                                enabled = SharedTools.supported(context),
                                                onClick = { menuTool = null; SharedTools.clearDownloadCache(context, tool) }
                                            )
                                        }
                                        if (installedAny) {
                                            DsHairlineDivider()
                                            DsActionItem(
                                                text = { Text(resources.getString(R.string.agclio_shared_tool_ui_uninstall), color = AppColors.danger) },
                                                leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                                onClick = { menuTool = null; confirmRemoveTool = tool }
                                            )
                                        }
                                    }
                                }
                            }
                            }
                        }

                        if (busy) {
                            val barModifier = Modifier.fillMaxWidth().padding(top = AgclioDesign.spacing.sm)
                            ComponentTransferProgress(
                                label = status,
                                modifier = barModifier,
                                downloaded = downloadedBytes,
                                total = totalBytes,
                                processingLabel = if (extracting)
                                    state?.message?.takeIf { it.isNotBlank() } ?: stringResource(R.string.component_transfer_unpacking)
                                else null
                            )
                        }

                        val checkError = checkResult?.exceptionOrNull()?.message
                        if (!busy && !checkError.isNullOrBlank()) {
                            DsHintBanner(
                                text = resources.getString(R.string.agclio_shared_tool_ui_update_check_failed, checkError),
                                tone = DsStatusTone.DANGER,
                                modifier = Modifier.padding(top = AgclioDesign.spacing.sm)
                            )
                        }

                        if (!state?.message.isNullOrBlank()) {
                            if (state?.failed == true) {
                                DsHintBanner(
                                    text = state?.message.orEmpty(),
                                    tone = DsStatusTone.DANGER,
                                    modifier = Modifier.padding(top = AgclioDesign.spacing.sm)
                                )
                            } else {
                                Text(
                                    text = state?.message.orEmpty(),
                                    modifier = Modifier.padding(top = AgclioDesign.spacing.xs),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = AgclioDesign.typography.rowSubtitle
                                )
                            }
                        }
                    }
            }
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun CliRepositoryImportSection(
    cardBg: Color,
    runtime: ai.antigem.data.local.RuntimeEnvironment,
    refreshRevision: Int,
) {
    val resources = LocalResources.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cliJobs by remember(context) { LocalCliJobs.observe(context) }.collectAsState(initial = emptyMap())
    val dshStatus by DshLocalRuntime.status.collectAsState()
    var dshInstallError by remember { mutableStateOf<String?>(null) }
    var refreshTick by remember { mutableStateOf(0) }
    val revisions = cliJobs.mapValues { it.value.inventoryRevision }
    val environments by produceState<List<SharedTools.EnvironmentTarget>>(emptyList(), refreshTick, refreshRevision, runtime) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            SharedTools.installedEnvironments(context)
        }
    }
    val envStatuses by produceState<Map<String, List<SharedTools.EnvToolStatus>>?>(null, environments, runtime, refreshTick, refreshRevision, revisions) {
        val inspected = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            environments.associate { env -> env.id to SharedTools.cliTools.map { tool ->
                SharedTools.inspectEnvironmentCli(context, env, tool.id)
            } }
        }
        value = inspected
        // Only the selected environment needs live PATH/version fallback; known releases are immediate.
        var current = inspected[runtime.id].orEmpty()
        val missingIds = current.filter { !it.installed }.map { it.toolId }
        if (missingIds.isNotEmpty() && runtime.isInstalled && runtime.supportsStdio) {
            val liveFound = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { runtime.resolveExecutables(missingIds, runtime.homePath) }.getOrDefault(emptyMap())
            }
            if (liveFound.isNotEmpty()) {
                current = current.map { status ->
                    val foundPath = liveFound[status.toolId]
                    if (!status.installed && !foundPath.isNullOrBlank()) {
                        status.copy(installed = true, path = foundPath, compatible = true)
                    } else status
                }
                value = inspected + (runtime.id to current)
            }
        }
        if (current.any { it.installed && it.compatible && it.version == null }) {
            val resolved = current.map { SharedTools.readCliVersionForDisplay(runtime, it) }
            value = inspected + (runtime.id to resolved)
        }
    }
    val cliInventoryResult by produceState<Result<Map<String, SharedToolInventory>>?>(null, refreshTick, refreshRevision, revisions) {
        value = null
        try {
            value = Result.success(SharedTools.cliInventories(context))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            value = Result.failure(failure)
        }
    }
    val cliInventories = cliInventoryResult?.getOrNull().orEmpty()
    val currentStatuses = envStatuses?.get(runtime.id).orEmpty().associateBy { it.toolId }
    val jobBusy = cliJobs.values.any { it.running }
    var showImportSheet by remember { mutableStateOf(false) }
    var showCaptureSheet by remember { mutableStateOf(false) }
    var selectedTools by remember { mutableStateOf(setOf("agy", "codex")) }
    var selectedEnvs by remember { mutableStateOf<Set<String>>(emptySet()) }
    var importBusy by remember { mutableStateOf(false) }
    var importFeedback by remember { mutableStateOf<List<SharedTools.ImportOutcome>>(emptyList()) }

    DsSectionHeader("Agent CLI · ${environments.firstOrNull { it.id == runtime.id }?.title ?: runtime.id}")
    cliInventoryResult?.exceptionOrNull()?.let {
        DsHintBanner(text = it.message ?: resources.getString(R.string.agclio_shared_tool_ui_cli_read_failed), tone = DsStatusTone.DANGER)
    }

    DsSettingsGroup(SharedTools.cliTools.size, containerColor = cardBg) { index ->
        val tool = SharedTools.cliTools[index]
        val isDsh = tool.id == "dsh"
        val job = cliJobs[tool.id]
        val dshInstalling = isDsh && dshStatus.phase == DshLocalRuntime.Phase.INSTALLING
        val running = (job?.running == true) || dshInstalling
        val downloaded = job?.downloadedBytes
        val total = job?.totalBytes
        val extracting = job?.extracting == true
        val cliFraction = if (extracting) null else componentTransferFraction(downloaded, total)
        val installed = currentStatuses[tool.id]
        val check = rememberComponentUpdateCheck(runtime.identity to tool.id, installed?.version,
            Triple(job?.inventoryRevision, refreshTick, refreshRevision), running)
        val checkResult = check.result
        val latest = checkResult?.getOrNull()
        val comparison = latest?.let { version ->
            installed?.version?.let { if (version == it) 0 else SharedTools.compareCliVersions(version, it) }
        }
        val hasUpdate = latest != null && (comparison == null || comparison > 0)
        val isChecking = check.checking
        val installedLabel = when {
            installed?.installed == true -> installed.version ?: resources.getString(R.string.agclio_shared_tool_ui_version_unknown)
            envStatuses == null -> resources.getString(R.string.agclio_shared_tool_ui_reading)
            installed == null -> resources.getString(R.string.agclio_shared_tool_ui_environment_not_ready)
            else -> resources.getString(R.string.agclio_shared_tool_ui_not_installed)
        }
        val subtitle = when {
            running && extracting -> resources.getString(R.string.agclio_shared_tool_ui_verifying_extracting)
            running && cliFraction != null && downloaded != null && total != null ->
                resources.getString(R.string.agclio_shared_tool_ui_download_fraction, (cliFraction * 100).toInt(), Formatter.formatFileSize(context, downloaded), Formatter.formatFileSize(context, total))
            running && downloaded != null ->
                resources.getString(R.string.agclio_shared_tool_ui_downloaded, Formatter.formatFileSize(context, downloaded))
            dshInstalling -> dshStatus.recentLogs.lastOrNull()?.take(60) ?: resources.getString(R.string.agclio_shared_tool_ui_npm_installing)
            running -> if (job?.kind == "install") resources.getString(R.string.agclio_shared_tool_ui_installing) else resources.getString(R.string.agclio_shared_tool_ui_updating)
            isDsh && !dshInstallError.isNullOrBlank() -> resources.getString(R.string.agclio_shared_tool_ui_install_failed_detail, dshInstallError.orEmpty())
            installed?.installed == true && !installed.compatible -> resources.getString(R.string.agclio_shared_tool_ui_version_incompatible, installedLabel)
            isChecking -> resources.getString(R.string.agclio_shared_tool_ui_checking_version, installedLabel)
            checkResult?.isFailure == true -> resources.getString(R.string.agclio_shared_tool_ui_failed_version_detail, installedLabel, checkResult.exceptionOrNull()?.message.orEmpty())
            comparison == null && latest != null -> stringResource(R.string.agclio_component_version_unknown, latest)
            hasUpdate -> "$installedLabel → $latest"
            comparison == 0 -> resources.getString(R.string.agclio_shared_tool_ui_latest_version, installedLabel)
            comparison != null && comparison < 0 -> resources.getString(R.string.agclio_shared_tool_ui_newer_version, installedLabel)
            else -> installedLabel
        }
        val actionLabel = when {
            running -> resources.getString(R.string.agclio_shared_tool_ui_working)
            installed == null -> resources.getString(R.string.agclio_shared_tool_ui_reading)
            !installed.installed -> resources.getString(R.string.agclio_shared_tool_ui_install)
            !installed.compatible -> resources.getString(R.string.agclio_shared_tool_ui_reinstall)
            hasUpdate -> resources.getString(R.string.agclio_shared_tool_ui_update)
            else -> resources.getString(R.string.agclio_shared_tool_ui_check_updates)
        }
        val mark = ai.antigem.ui.components.BrandMarks.forProvider(tool.id, tool.title)
        Column {
            DsSettingsRow(
                title = tool.title,
                subtitle = subtitle,
                leading = {
                    if (mark != null) ai.antigem.ui.components.BrandLogo(mark, size = 24.dp)
                    else androidx.compose.material3.Icon(DsRoundedIcons.Terminal, contentDescription = null,
                        modifier = Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                },
                trailing = {
                    DsButton(
                        text = actionLabel,
                        kind = if (hasUpdate || installed?.installed == false) DsButtonKind.PRIMARY else DsButtonKind.TEXT,
                        size = DsButtonSize.COMPACT,
                        minHeight = 34.dp,
                        loading = isChecking || running,
                        enabled = installed != null && runtime.isInstalled &&
                            (isDsh || LocalCliJobs.available(context)) &&
                            !jobBusy && !dshInstalling && !isChecking,
                        onClick = {
                            if (installed == null || ai.antigem.data.local.RuntimeEnvironments.current(context).identity != runtime.identity)
                                return@DsButton
                            if (!installed.installed || !installed.compatible || hasUpdate) {
                                if (isDsh) {
                                    dshInstallError = null
                                    check.clear()
                                    val forceUpdate = installed.installed
                                    scope.launch {
                                        DshLocalRuntime.install(context, forceUpdate = forceUpdate)
                                            .onSuccess { refreshTick++ }
                                            .onFailure { err -> dshInstallError = err.message ?: resources.getString(R.string.agclio_shared_tool_ui_install_failed) }
                                    }
                                } else if (LocalCliJobs.start(context, tool.id, if (installed.installed) "update" else "install", runtime.identity) != null) {
                                    check.clear()
                                }
                            } else {
                                check.start(scope) { SharedTools.latestCliVersion(context, tool.id, runtime.id) }
                            }
                        }
                    )
                },
            )
            if (running) {
                val barModifier = Modifier.fillMaxWidth()
                    .padding(horizontal = SettingsDesign.PageGutter)
                    .padding(bottom = AgclioDesign.spacing.sm)
                ComponentTransferProgress(
                    label = subtitle,
                    modifier = barModifier,
                    downloaded = downloaded,
                    total = total,
                    processingLabel = if (extracting) stringResource(R.string.component_transfer_unpacking) else null
                )
            }
        }
    }

    if (environments.size > 1) {
        DsSettingsGroup(2, containerColor = cardBg) { index ->
            if (index == 0) {
                DsSettingsRow(
                    title = stringResource(R.string.cli_import_title),
                    subtitle = stringResource(R.string.cli_import_entry_detail),
                    icon = DsRoundedIcons.Download,
                    onClick = {
                        selectedEnvs = environments.map { it.id }.toSet()
                        showImportSheet = true
                    },
                    enabled = !importBusy,
                    showChevron = true
                )
            } else {
                DsSettingsRow(
                    title = stringResource(R.string.cli_import_capture_title),
                    subtitle = stringResource(R.string.cli_import_capture_detail),
                    icon = DsRoundedIcons.Terminal,
                    onClick = { showCaptureSheet = true },
                    enabled = !importBusy,
                    showChevron = true
                )
            }
        }
    }

    if (importBusy) {
        ComponentTransferProgress(label = stringResource(R.string.component_transfer_batch))
    }
    if (importFeedback.isNotEmpty()) {
        val failed = importFeedback.filterNot { it.success }
        val text = importFeedback.joinToString("\n") {
            val status = if (it.success) resources.getString(R.string.agclio_shared_tool_ui_success) else resources.getString(R.string.agclio_shared_tool_ui_failure)
            "[$status] [${it.environmentTitle}] ${it.toolId}: ${it.message}"
        }
        DsHintBanner(
            text = text,
            tone = if (failed.isEmpty()) DsStatusTone.SUCCESS else DsStatusTone.WARNING,
        )
    }

    if (showImportSheet) {
        val tools = SharedTools.cliTools
        val toolIds = tools.map { it.id }.toSet()
        val envIds = environments.map { it.id }.toSet()
        val pickedTools = selectedTools.intersect(toolIds)
        val pickedEnvs = selectedEnvs.intersect(envIds)
        val canImport = pickedTools.isNotEmpty() && pickedEnvs.isNotEmpty() && !importBusy
        val allEnvState = when {
            pickedEnvs.isEmpty() -> ToggleableState.Off
            pickedEnvs.size == envIds.size -> ToggleableState.On
            else -> ToggleableState.Indeterminate
        }
        DsBottomSheet(onDismiss = { showImportSheet = false }, skipPartiallyExpanded = true) {
            Column(
                modifier = Modifier.fillMaxWidth().fillMaxHeight(0.88f)
                    .padding(horizontal = AgclioDesign.spacing.screenHorizontal)
            ) {
                Text(
                    text = stringResource(R.string.cli_import_title),
                    modifier = Modifier.padding(bottom = AgclioDesign.spacing.md),
                    style = AgclioDesign.typography.pageTitle
                )
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(bottom = AgclioDesign.spacing.md),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.lg)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsSectionHeader(stringResource(R.string.cli_import_tools))
                        DsSettingsGroup(tools.size, containerColor = cardBg) { index ->
                            val tool = tools[index]
                            val cached = cliInventories[tool.id]?.releases?.firstOrNull()?.version
                            val status = when {
                                cliInventoryResult == null -> stringResource(R.string.cli_import_checking)
                                cliInventoryResult?.isFailure == true -> stringResource(R.string.cli_import_cache_unknown)
                                else -> cached ?: stringResource(R.string.cli_import_needs_download)
                            }
                            CliImportChoiceRow(
                                title = tool.title,
                                subtitle = status,
                                state = ToggleableState(tool.id in pickedTools),
                                onClick = {
                                    selectedTools = if (tool.id in pickedTools) pickedTools - tool.id else pickedTools + tool.id
                                }
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
                        DsSectionHeader(stringResource(R.string.cli_import_destinations))
                        DsSettingsGroup(environments.size + 1, containerColor = cardBg) { index ->
                            if (index == 0) {
                                CliImportChoiceRow(
                                    title = stringResource(R.string.cli_import_select_all),
                                    enabled = envIds.isNotEmpty(),
                                    state = allEnvState,
                                    onClick = { selectedEnvs = if (allEnvState == ToggleableState.On) emptySet() else envIds }
                                )
                            } else {
                                val env = environments[index - 1]
                                CliImportChoiceRow(
                                    title = env.title,
                                    subtitle = env.libc.name.lowercase(),
                                    state = ToggleableState(env.id in pickedEnvs),
                                    onClick = {
                                        selectedEnvs = if (env.id in pickedEnvs) pickedEnvs - env.id else pickedEnvs + env.id
                                    }
                                )
                            }
                        }
                    }
                }
                DsHairlineDivider()
                Column(
                    modifier = Modifier.fillMaxWidth().padding(vertical = AgclioDesign.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    DsSectionHeader(
                        title = stringResource(R.string.cli_import_summary, pickedTools.size, pickedEnvs.size),
                        subtitle = stringResource(R.string.cli_import_no_account)
                    )
                    DsButton(
                        text = stringResource(R.string.cli_import_start),
                        modifier = Modifier.fillMaxWidth(),
                        kind = DsButtonKind.PRIMARY,
                        enabled = canImport,
                        onClick = {
                            if (!canImport || importBusy) return@DsButton
                            showImportSheet = false
                            importBusy = true
                            importFeedback = emptyList()
                            scope.launch {
                                try {
                                    importFeedback = SharedTools.importCliBatch(context, pickedTools.toList(), pickedEnvs.toList())
                                    refreshTick++
                                } finally {
                                    importBusy = false
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    if (showCaptureSheet) {
        val candidates = environments.flatMap { env ->
            envStatuses?.get(env.id).orEmpty()
                .filter { it.installed && it.compatible }
                .map { item -> env to item }
        }
        SettingsSubPage(
            title = stringResource(R.string.cli_import_capture_title),
            onBack = { showCaptureSheet = false }
        ) {
            Text(
                stringResource(R.string.cli_import_capture_detail),
                style = AgclioDesign.typography.rowSubtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (candidates.isEmpty()) {
                DsEmptyState(icon = DsRoundedIcons.Download, title = stringResource(R.string.cli_import_capture_empty))
            } else {
                DsGroupedCard {
                    Column(Modifier.fillMaxWidth()) {
                        candidates.forEach { (env, item) ->
                            DsActionItem(
                                text = {
                                    Column {
                                        Text("${env.title} · ${item.toolId}")
                                        Text(item.path.orEmpty(), style = AgclioDesign.typography.rowSubtitle)
                                    }
                                },
                                onClick = {
                                    showCaptureSheet = false
                                    importBusy = true
                                    scope.launch {
                                        try {
                                            importFeedback = listOf(
                                                SharedTools.importCliFromEnvironmentToStore(context, item.toolId, env)
                                            )
                                            refreshTick++
                                        } finally {
                                            importBusy = false
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The row is the single accessible checkbox target. */
@Composable
private fun CliImportChoiceRow(
    title: String,
    state: ToggleableState,
    onClick: () -> Unit,
    subtitle: String? = null,
    enabled: Boolean = true,
) {
    DsSettingsRow(
        title = title,
        subtitle = subtitle,
        modifier = Modifier.semantics {
            role = Role.Checkbox
            toggleableState = state
        },
        enabled = enabled,
        trailing = {
            if (state == ToggleableState.Indeterminate) {
                Icon(
                    DsRoundedIcons.Remove,
                    contentDescription = null,
                    modifier = Modifier.size(AgclioDesign.iconSizes.md),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                DsCheckbox(checked = state == ToggleableState.On, onCheckedChange = null, enabled = enabled)
            }
        },
        onClick = onClick
    )
}
