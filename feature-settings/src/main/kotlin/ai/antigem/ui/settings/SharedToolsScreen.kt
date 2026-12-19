package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsDisclosureHeader
import ai.antigem.ui.designsystem.DsExpandableContent

import ai.antigem.ui.designsystem.DsLoadingRow

import ai.antigem.ui.designsystem.DsStatusTone

import ai.antigem.ui.designsystem.DsHintBanner

import ai.antigem.theme.AgclioDesign

import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalResources
import ai.antigem.data.local.SharedAndroidSdk
import ai.antigem.data.local.SharedTool
import ai.antigem.data.local.SharedToolInventory
import ai.antigem.data.local.SharedTools
import ai.antigem.ui.designsystem.DsActionPair
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsSubPage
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
import androidx.compose.material3.Icon
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalUriHandler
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
import androidx.compose.ui.unit.dp

@Composable
internal fun SharedToolsScreen(cardBg: Color, onOpenServers: () -> Unit = {}) {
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
    DsSettingsSubPage {
        if (inventoryResult == null) DsLoadingRow(stringResource(R.string.shared_tools_loading))
        inventoryResult?.exceptionOrNull()?.let { error ->
            DsGroupedCard(containerColor = cardBg) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(AgclioDesign.spacing.cardPadding),
                    verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)
                ) {
                    DsHintBanner(
                        text = stringResource(R.string.shared_tools_inventory_load_failed),
                        tone = DsStatusTone.DANGER
                    )
                    DsActionPair(
                        secondaryLabel = stringResource(R.string.shared_tools_retry),
                        primaryLabel = stringResource(R.string.shared_tools_open_runtime_settings_cta),
                        onSecondary = { inventoryRetry++ },
                        onPrimary = onOpenServers,
                        modifier = Modifier.fillMaxWidth()
                    )
                    val raw = error.message
                    if (!raw.isNullOrBlank()) {
                        var invErrExpanded by remember { mutableStateOf(false) }
                        DsDisclosureHeader(
                            title = stringResource(R.string.shared_tools_error_details_title),
                            expanded = invErrExpanded,
                            onToggle = { invErrExpanded = !invErrExpanded },
                            compact = true
                        )
                        DsExpandableContent(expanded = invErrExpanded) {
                            Mono(raw)
                        }
                    }
                }
            }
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
            Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(stringResource(label))
            if (label == R.string.shared_tools_android) {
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
                            sdk.error != null -> stringResource(R.string.shared_tools_sdk_status_failed)
                            missing.isNotEmpty() -> missing.joinToString(" · ") { it.title }
                            else -> null
                        },
                        trailingText = when {
                            sdk == null -> null
                            sdk.assembled -> stringResource(R.string.shared_tools_sdk_assembled)
                            else -> stringResource(R.string.shared_tools_sdk_pending)
                        })
                }
                sdk?.error?.let { rawSdkError ->
                    var sdkErrExpanded by remember { mutableStateOf(false) }
                    DsDisclosureHeader(
                        title = stringResource(R.string.shared_tools_error_details_title),
                        expanded = sdkErrExpanded,
                        onToggle = { sdkErrExpanded = !sdkErrExpanded },
                        compact = true
                    )
                    DsExpandableContent(expanded = sdkErrExpanded) {
                        Mono(rawSdkError)
                    }
                }
            }
            DsSettingsGroup(tools.size, containerColor = cardBg) { toolIndex ->
                val tool = tools[toolIndex]
                    val targetRuntime = runtime
                    val nativeGit = tool == SharedTool.GIT && SharedTools.canInstallNative(targetRuntime, tool)
                    fun installTool() {
                        when {
                            tool.sdkData -> licenseTool = tool
                            nativeGit -> SharedTools.installNative(context, tool, runtime = targetRuntime)
                            else -> SharedTools.install(context, tool)
                        }
                    }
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
                    val checkResult = check.result.takeUnless { nativeGit }
                    val latest = checkResult?.getOrNull()
                    val comparison = latest?.let { latestVer ->
                        installedVersion?.let { current ->
                            if (latestVer == current) 0 else SharedTools.compareCliVersions(latestVer, current)
                        }
                    }
                    val hasUpdate = latest != null && (comparison == null || comparison > 0)
                    val isChecking = !nativeGit && check.checking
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
                        nativeGit -> listOfNotNull(envTool?.version?.takeIf { readyInEnv },
                            resources.getString(R.string.agclio_shared_tool_ui_git_package_source)).joinToString(" · ")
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
                            .padding(horizontal = AgclioDesign.spacing.screenHorizontal, vertical = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = tool.title,
                                modifier = Modifier.weight(1f),
                                style = AgclioDesign.typography.rowTitle,
                                color = MaterialTheme.colorScheme.onSurface,
                            )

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
                                        installTool()
                                    }
                                )
                                nativeGit || !installedAny -> DsButton(
                                    text = stringResource(if (nativeGit && readyInEnv) R.string.agclio_shared_tool_ui_git_check_and_update
                                        else R.string.shared_tools_install),
                                    kind = if (nativeGit && readyInEnv) DsButtonKind.TEXT else DsButtonKind.PRIMARY,
                                    size = DsButtonSize.COMPACT,
                                    minHeight = 34.dp,
                                    enabled = SharedTools.supported(context),
                                    onClick = { installTool() }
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
                                            installTool()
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
                                        if (installedAny && !nativeGit) {
                                            DsActionItem(
                                                text = { Text(resources.getString(R.string.agclio_shared_tool_ui_reinstall_latest)) },
                                                leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                                enabled = SharedTools.supported(context),
                                                onClick = {
                                                    menuTool = null
                                                    check.clear()
                                                    installTool()
                                                }
                                            )
                                        }
                                        if (!nativeGit && info != null && info.releases.size > 1) {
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

                        if (!busy) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (readyInEnv || (version != null && !needsEnvImport)) {
                                    Box(Modifier.size(6.dp).clip(CircleShape).background(QuotaGreen))
                                }
                                Text(
                                    text = metaLine,
                                    modifier = Modifier.weight(1f),
                                    style = AgclioDesign.typography.rowSubtitle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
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
        var showSdkGuide by remember { mutableStateOf(false) }
        DsDisclosureHeader(
            title = stringResource(R.string.agclio_shared_tool_ui_sdk_note),
            expanded = showSdkGuide,
            onToggle = { showSdkGuide = !showSdkGuide },
            compact = true,
        )
        DsExpandableContent(expanded = showSdkGuide) {
            SettingsSectionFooter(text = stringResource(R.string.shared_tools_android_note))
        }
    }
}
