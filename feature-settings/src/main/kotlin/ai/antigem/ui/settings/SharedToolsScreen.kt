package ai.antigem.ui.settings





import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.dsJellyPopupRebound
import ai.antigem.theme.rememberDsPopupTriggerState

import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalResources
import ai.antigem.data.local.SharedAndroidSdk
import ai.antigem.data.local.SharedTool
import ai.antigem.data.local.SharedTools
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.ui.designsystem.rememberRouteMotionSettled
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
import ai.antigem.ui.designsystem.dsPopupAnchorCarry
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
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
    val states by SharedTools.states.collectAsStateWithLifecycle()
    LaunchedEffect(context) { SharedTools.restoreRepositoryJobs(context) }
    val runtimeFlow = remember(context) { ai.antigem.data.local.RuntimeEnvironments.observeCurrent(context) }
    val runtime by runtimeFlow.collectAsStateWithLifecycle(initialValue = ai.antigem.data.local.RuntimeEnvironments.current(context))
    // A route entry and a mounted page share the same verified read projection.
    val revisions = states.mapValues { it.value.inventoryRevision }
    val cliJobs by remember(context) { LocalCliJobs.observe(context) }.collectAsStateWithLifecycle(initialValue = emptyMap())
    val cliRevisions = cliJobs.mapValues { it.value.inventoryRevision }
    val dshProgress by DshLocalRuntime.installProgress.collectAsStateWithLifecycle()
    val dshCompletion = dshProgress?.takeIf { it.finished && it.runtimeId == runtime.id }
    val executor by LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
    val environmentStates by LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val environmentPhases = environmentStates.mapValues { it.value.phase }
    val owner = remember(context, runtime, executor, environmentPhases) {
        SharedToolsRouteProjection.owner(context, runtime)
    }
    var inventoryRetry by remember(owner) { mutableStateOf(0) }
    var appliedRetry by remember(owner) { mutableStateOf(0) }
    LaunchedEffect(owner, revisions, cliRevisions, dshCompletion, environmentPhases, inventoryRetry) {
        val retry = inventoryRetry != appliedRetry
        appliedRetry = inventoryRetry
        SharedToolsRouteProjection.refresh(context, owner, always = retry)
    }
    val settled by rememberRouteMotionSettled()
    var appliedSdkRetry by remember(owner) { mutableStateOf(0) }
    LaunchedEffect(owner, revisions, inventoryRetry, settled) {
        if (settled) {
            val retry = inventoryRetry != appliedSdkRetry
            appliedSdkRetry = inventoryRetry
            SharedToolsRouteProjection.refreshSdk(context, owner, always = retry)
        }
    }
    val inventoryRead = sharedToolsRouteState(SharedToolsRouteProjection.inventory, owner)
    val inventory = inventoryRead.snapshot?.value
    val environmentRead = sharedToolsRouteState(SharedToolsRouteProjection.environment, owner)
    val environment = environmentRead.snapshot?.value
    val currentEnvDevTools = environment?.selected.orEmpty().associateBy { it.toolId }.let { statuses ->
        SharedTool.entries.filterNot { it.sdkData }.mapNotNull { tool -> statuses[tool.id]?.let { tool to it } }.toMap()
    }
    val sdkRead = sharedToolsRouteState(SharedToolsRouteProjection.sdk, owner)
    val sdkStatus = sdkRead.snapshot?.value
    val inventoryError = inventoryRead.error
    val inventoryReady = inventory != null && environment != null
    val toolMenu = remember(owner) { SharedToolMenuState<SharedTool>() }
    var licenseTool by remember { mutableStateOf<SharedTool?>(null) }
    var confirmRemoveTool by remember(owner) { mutableStateOf<SharedTool?>(null) }
    confirmRemoveTool?.let { tool ->
        val confirmOwner = owner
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
                if (SharedToolsRouteProjection.owner(context, ai.antigem.data.local.RuntimeEnvironments.current(context)) == confirmOwner) {
                    SharedTools.remove(context, tool)
                }
            }
        )
    }
    val uriHandler = LocalUriHandler.current
    licenseTool?.let { tool ->
        DsConfirmDialog(
            title = stringResource(R.string.shared_tools_sdk_license),
            message = stringResource(R.string.shared_tools_sdk_license_note),
            confirmLabel = stringResource(R.string.shared_tools_sdk_accept),
            dismissLabel = stringResource(R.string.shared_tools_sdk_cancel),
            onConfirm = {
                licenseTool = null
                SharedTools.install(context, tool, acceptedSdkLicense = true)
            },
            onDismiss = { licenseTool = null },
        )
    }
    DsSettingsSubPage {
        (inventoryError ?: environmentRead.error)?.let { error ->
            CliIssueSummary(
                summary = stringResource(R.string.shared_tools_inventory_load_failed),
                detail = error.message
            )
            DsSettingsGroup(2, containerColor = cardBg) { index ->
                if (index == 0) {
                    DsSettingsRow(
                        title = stringResource(R.string.shared_tools_retry),
                        icon = DsRoundedIcons.Refresh,
                        onClick = { inventoryRetry++ }
                    )
                } else {
                    DsSettingsRow(
                        title = stringResource(R.string.shared_tools_open_runtime_settings_cta),
                        showChevron = true,
                        onClick = onOpenServers
                    )
                }
            }
        }
        key(owner) {
            CliRepositoryImportSection(cardBg = cardBg, runtime = runtime, owner = owner, refreshRevision = inventoryRetry,
                onInventoryChanged = { inventoryRetry++ })
        }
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
                    enabled = inventoryReady && !anyImportBusy,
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
                DsSettingsGroup(
                    count = if (canImportSdk) 3 else 2,
                    containerColor = cardBg,
                    itemKey = { index ->
                        when {
                            index == 0 -> "sdk-status"
                            canImportSdk && index == 1 -> "sdk-import"
                            else -> "sdk-terms"
                        }
                    },
                ) { index ->
                    when {
                        index == 0 -> DsSettingsRow(
                            title = stringResource(R.string.shared_tools_sdk_view),
                            subtitle = when {
                                sdk == null -> stringResource(R.string.shared_tools_loading)
                                sdk.error != null -> null
                                missing.isNotEmpty() -> missing.joinToString(" · ") { it.title }
                                else -> null
                            },
                            trailingText = when {
                                sdk == null || sdk.error != null -> null
                                sdk.assembled -> stringResource(R.string.shared_tools_sdk_assembled)
                                else -> stringResource(R.string.shared_tools_sdk_pending)
                            }
                        )
                        canImportSdk && index == 1 -> DsSettingsRow(
                            title = resources.getString(R.string.agclio_shared_tool_ui_sdk_import),
                            subtitle = resources.getString(R.string.agclio_shared_tool_ui_sdk_import_detail),
                            enabled = !importingSdk && sdk != null && missing.isEmpty(),
                            onClick = { SharedTools.importAndroidSdk(context, runtime.id) }
                        )
                        else -> DsSettingsRow(
                            title = stringResource(R.string.shared_tools_sdk_terms),
                            icon = DsRoundedIcons.External,
                            showChevron = true,
                            onClick = { uriHandler.openUri("https://developer.android.com/studio#terms-and-conditions") }
                        )
                    }
                }
                (sdkRead.error?.message ?: sdk?.error)?.let { rawSdkError ->
                    CliIssueSummary(
                        summary = stringResource(R.string.shared_tools_sdk_status_failed),
                        detail = rawSdkError
                    )
                }
            }
            DsSettingsGroup(tools.size, containerColor = cardBg) { toolIndex ->
                val tool = tools[toolIndex]
                val rowInventoryReady = inventory != null && (tool.sdkData || environment != null)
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
                    val batchFraction = componentBatchFraction(
                        state?.part ?: 0, state?.parts ?: 0, componentTransferFraction(downloadedBytes, totalBytes)
                    )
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
                            tool.compareReleaseVersions(latestVer, current)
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
                        inventoryError != null || (!tool.sdkData && environmentRead.error != null) -> resources.getString(R.string.agclio_shared_tool_ui_read_failed)
                        !rowInventoryReady -> stringResource(R.string.shared_tools_loading)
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
                    val hasReinstallAction = installedAny && !nativeGit
                    val hasVersionActions = !nativeGit && info != null && info.releases.size > 1
                    val hasCacheAction = cacheBytes > 0L
                    val hasPreviousAction = sharedToolMenuHasEarlierRows(
                        hasReinstallAction, hasVersionActions, canSwitchToNative, hasCacheAction,
                    )
                    val hasMenuItems = installedAny || hasPreviousAction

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
                            val showPrimaryAction = busy || retry || nativeGit || !installedAny || needsEnvImport || (version == null && hasReleases) || activeInstalled
                            if (showPrimaryAction) {
                                val actionText = when {
                                    !rowInventoryReady && !busy && !retry -> stringResource(R.string.shared_tools_loading)
                                    busy -> stringResource(R.string.shared_tools_working)
                                    retry -> stringResource(R.string.shared_tools_retry)
                                    nativeGit || !installedAny -> stringResource(
                                        if (nativeGit && readyInEnv) R.string.agclio_shared_tool_ui_git_check_and_update
                                        else R.string.shared_tools_install
                                    )
                                    needsEnvImport -> resources.getString(R.string.agclio_shared_tool_ui_import_current)
                                    version == null && hasReleases -> resources.getString(R.string.agclio_shared_tool_ui_restore_mount)
                                    else -> if (hasUpdate) resources.getString(R.string.agclio_shared_tool_ui_update)
                                        else resources.getString(R.string.agclio_shared_tool_ui_check_updates)
                                }
                                val actionKind = when {
                                    busy -> DsButtonKind.SECONDARY
                                    retry -> DsButtonKind.PRIMARY
                                    nativeGit || !installedAny -> if (nativeGit && readyInEnv) DsButtonKind.TEXT else DsButtonKind.PRIMARY
                                    needsEnvImport -> DsButtonKind.PRIMARY
                                    version == null && hasReleases -> DsButtonKind.SECONDARY
                                    else -> if (hasUpdate) DsButtonKind.PRIMARY else DsButtonKind.TEXT
                                }
                                val actionLoading = !busy && !retry && !(nativeGit || !installedAny) && !needsEnvImport && !(version == null && hasReleases) && activeInstalled && isChecking
                                val actionEnabled = when {
                                    busy -> false
                                    !rowInventoryReady && !retry -> false
                                    needsEnvImport || (version == null && hasReleases) -> true
                                    retry || nativeGit || !installedAny -> SharedTools.supported(context)
                                    else -> SharedTools.supported(context) && !isChecking
                                }
                                DsButton(
                                    text = actionText,
                                    kind = actionKind,
                                    size = DsButtonSize.COMPACT,
                                    minHeight = 34.dp,
                                    loading = actionLoading,
                                    enabled = actionEnabled,
                                    onClick = {
                                        when {
                                            busy -> Unit
                                            retry -> {
                                                check.clear()
                                                installTool()
                                            }
                                            nativeGit || !installedAny -> installTool()
                                            needsEnvImport -> SharedTools.importPortableTool(context, tool)
                                            version == null && hasReleases -> {
                                                info?.releases?.firstOrNull()?.version?.let { v ->
                                                    SharedTools.select(context, tool, v)
                                                }
                                            }
                                            activeInstalled -> {
                                                if (hasUpdate) {
                                                    check.clear()
                                                    installTool()
                                                } else {
                                                    check.start(scope) { SharedTools.latestComponentVersion(context, tool) }
                                                }
                                            }
                                        }
                                    },
                                )
                            }

                            val canOpenMenu = hasMenuItems && !busy
                            if (canOpenMenu || toolMenu.hasOwner(tool)) {
                                Box {
                                    val popupTrigger = rememberDsPopupTriggerState()
                                    val carry = popupTrigger.dragSelection
                                    val expanded = toolMenu.isExpanded(tool)
                                    DisposableEffect(toolMenu, tool) {
                                        onDispose { toolMenu.abandon(tool) }
                                    }
                                    LaunchedEffect(canOpenMenu) {
                                        if (!canOpenMenu) toolMenu.invalidate(tool)
                                    }
                                    DsIconButton(
                                        icon = DsRoundedIcons.More,
                                        label = resources.getString(R.string.agclio_shared_tool_ui_more_actions, tool.title),
                                        onClick = { toolMenu.open(tool) },
                                        modifier = Modifier.width(32.dp).height(40.dp)
                                            .dsPopupAnchorCarry(
                                                state = carry,
                                                enabled = canOpenMenu,
                                                openImmediately = true,
                                                onOpen = { toolMenu.open(tool) },
                                            )
                                            .dsJellyPopupRebound(expanded = expanded, trigger = popupTrigger),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        enabled = canOpenMenu,
                                    )
                                    DsAnchoredPopup(
                                        expanded = expanded,
                                        onDismissRequest = { toolMenu.dismiss(tool) },
                                        onClosed = {
                                            val action = toolMenu.closed(tool)
                                            if (action != null && canOpenMenu &&
                                                ai.antigem.data.local.RuntimeEnvironments.current(context).identity == targetRuntime.identity
                                            ) action()
                                        },
                                        focusable = !carry.pointerHeld,
                                        fitContent = true,
                                        carryState = carry,
                                        trigger = popupTrigger,
                                    ) {
                                        if (hasReinstallAction) {
                                            DsActionItem(
                                                text = { Text(resources.getString(R.string.agclio_shared_tool_ui_reinstall_latest)) },
                                                leadingIcon = { Icon(DsRoundedIcons.Refresh, null) },
                                                enabled = SharedTools.supported(context),
                                                onClick = {
                                                    toolMenu.select(tool) {
                                                        check.clear()
                                                        installTool()
                                                    }
                                                }
                                            )
                                        }
                                        if (hasVersionActions && info != null) {
                                            info.releases.forEach { release ->
                                                DsActionItem(
                                                    text = { Text(resources.getString(R.string.agclio_shared_tool_ui_switch_version, release.version)) },
                                                    leadingIcon = {
                                                        if (version == release.version) Icon(DsRoundedIcons.Check, null)
                                                        else Icon(DsRoundedIcons.Download, null)
                                                    },
                                                    selected = version == release.version,
                                                    onClick = {
                                                        if (version != release.version) {
                                                            toolMenu.select(tool) {
                                                                SharedTools.select(context, tool, release.version)
                                                            }
                                                        } else toolMenu.dismiss(tool)
                                                    }
                                                )
                                            }
                                        }
                                        if (canSwitchToNative) {
                                            DsActionItem(
                                                text = { Text(resources.getString(R.string.agclio_shared_tool_ui_native_package)) },
                                                leadingIcon = { Icon(DsRoundedIcons.Download, null) },
                                                onClick = {
                                                    toolMenu.select(tool) { SharedTools.installNative(context, tool) }
                                                }
                                            )
                                        }
                                        if (hasCacheAction) {
                                            DsActionItem(
                                                text = { Text(resources.getString(R.string.agclio_shared_tool_ui_clear_cache, Formatter.formatFileSize(context, cacheBytes))) },
                                                leadingIcon = { Icon(DsRoundedIcons.Delete, null) },
                                                enabled = SharedTools.supported(context),
                                                onClick = {
                                                    toolMenu.select(tool) { SharedTools.clearDownloadCache(context, tool) }
                                                }
                                            )
                                        }
                                        if (installedAny) {
                                            if (hasPreviousAction) DsHairlineDivider()
                                            DsActionItem(
                                                text = { Text(resources.getString(R.string.agclio_shared_tool_ui_uninstall), color = AppColors.danger) },
                                                leadingIcon = { Icon(DsRoundedIcons.Delete, null, tint = AppColors.danger) },
                                                onClick = {
                                                    toolMenu.select(tool) { confirmRemoveTool = tool }
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                            }
                        }

                        val installFailed = state?.failed == true
                        val checkFailed = !isChecking && checkResult?.isFailure == true
                        if (!busy && (installFailed || checkFailed)) {
                            CliIssueSummary(
                                summary = if (installFailed)
                                    stringResource(R.string.agclio_shared_tool_ui_install_failed)
                                else metaLine,
                                detail = if (installFailed) state?.message
                                    else checkResult?.exceptionOrNull()?.message
                            )
                        } else if (!busy) {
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
                            val processing = if (extracting)
                                state?.message?.takeIf { it.isNotBlank() } ?: stringResource(R.string.component_transfer_unpacking)
                            else null
                            if (batchFraction != null && state != null) {
                                val stage = processing ?: downloadedBytes?.let {
                                    stringResource(R.string.shared_tools_downloaded, Formatter.formatFileSize(context, it))
                                } ?: status
                                ComponentTransferProgress(
                                    label = stringResource(R.string.shared_tools_file_stage, state.part, state.parts, stage),
                                    modifier = barModifier,
                                    progress = batchFraction,
                                )
                            } else {
                                ComponentTransferProgress(
                                    label = status,
                                    modifier = barModifier,
                                    downloaded = downloadedBytes,
                                    total = totalBytes,
                                    processingLabel = processing,
                                )
                            }
                        }

                        if (!installFailed && !busy && !state?.message.isNullOrBlank()) {
                            Text(
                                text = state?.message.orEmpty(),
                                modifier = Modifier.padding(top = AgclioDesign.spacing.xs),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = AgclioDesign.typography.rowSubtitle,
                            )
                        }
                    }
            }
            }
        }
        SettingsSectionFooter(text = stringResource(R.string.shared_tools_android_note))
    }
}
