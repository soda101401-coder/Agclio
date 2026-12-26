package ai.antigem.ui.onboarding

import ai.antigem.core.resources.R
import ai.antigem.data.automation.LocalAutomationPermissions
import ai.antigem.data.local.AppStoragePermissionManager
import ai.antigem.data.local.DshLocalRuntime
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxExecutorPreference
import ai.antigem.data.local.LinuxImageSourcePreference
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.LocalCliJobs
import ai.antigem.data.local.OnboardingBootstrapCoordinator
import ai.antigem.data.local.OnboardingBootstrapStage
import ai.antigem.data.local.OnboardingBootstrapState
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.local.SharedTool
import ai.antigem.data.local.SharedTools
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.AgentKind
import ai.antigem.theme.AgclioDesign
import ai.antigem.theme.AppColors
import ai.antigem.ui.components.AgentBrandLogo
import ai.antigem.ui.components.BrandLogo
import ai.antigem.ui.components.BrandLogoSizes
import ai.antigem.ui.components.BrandLogoTone
import ai.antigem.ui.components.BrandMarks
import ai.antigem.ui.components.PermissionUtils
import ai.antigem.ui.designsystem.DsBottomSheet
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsButtonKind
import ai.antigem.ui.designsystem.DsButtonSize
import ai.antigem.ui.designsystem.DsCheckbox
import ai.antigem.ui.designsystem.DsChoiceRow
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSheetHeader
import ai.antigem.ui.designsystem.DsSheetScrollColumn
import ai.antigem.ui.designsystem.DsSlidingSelector
import ai.antigem.ui.designsystem.DsSwitch
import ai.antigem.ui.designsystem.DsTextField
import ai.antigem.ui.designsystem.DsTopBarIconButton
import ai.antigem.ui.designsystem.dsGroupedCardColor
import ai.antigem.ui.settings.linuxImageSourceLabel
import android.Manifest
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.selection.selectableGroup

private enum class OnboardingMode { LOCAL, REMOTE }

/**
 * 3-step parallel zero-wait onboarding flow matching Agclio's native monochrome design system:
 * 1. Set Up Runtime (Local executor + Linux mirror/archive + required Node/Git & optional Python, or Remote Server)
 * 2. Permissions & Keepalive (Notifications, Storage, Battery Optimization, OEM Auto-Start)
 * 3. Download & Enable Models (all 6 built-in agents with brand logos; queueing while Linux finishes)
 */
@Composable
fun OnboardingFlowScreen(
    authPreferences: AuthPreferences,
    enabledAgents: Set<AgentKind>,
    onApplyAgents: (Set<AgentKind>) -> Unit,
    onCompleted: () -> Unit,
    paseo: ai.antigem.data.agent.paseo.PaseoV2Controller? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val distro = LinuxTerminalRuntime.UBUNTU
    val bootstrapState by OnboardingBootstrapCoordinator.state.collectAsStateWithLifecycle()

    var step by rememberSaveable { mutableIntStateOf(1) }
    var mode by rememberSaveable { mutableStateOf(OnboardingMode.LOCAL) }

    val rootAvailable = remember(context) {
        LinuxEnvironmentManager.canExecute(context, LinuxExecutorPreference.ROOT)
    }
    var selectedExecutor by rememberSaveable(rootAvailable) {
        mutableStateOf(if (rootAvailable) LinuxExecutorPreference.ROOT else LinuxExecutorPreference.CREST)
    }
    var selectedMirror by rememberSaveable {
        mutableStateOf(LinuxEnvironmentManager.imageSourcePreference(context))
    }
    var showMirrorSheet by rememberSaveable { mutableStateOf(false) }
    var localArchiveUri by rememberSaveable { mutableStateOf<String?>(null) }
    var localArchiveName by rememberSaveable { mutableStateOf<String?>(null) }
    var includePython by rememberSaveable { mutableStateOf(true) }

    var remoteUrl by rememberSaveable { mutableStateOf("") }
    var remoteToken by rememberSaveable { mutableStateOf("") }

    var hasNotification by remember { mutableStateOf(PermissionUtils.hasNotificationPermission(context)) }
    var hasStorage by remember { mutableStateOf(PermissionUtils.hasStoragePermission(context)) }
    var hasBattery by remember { mutableStateOf(isIgnoringBatteryOpt(context)) }
    var autoStartVisited by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasNotification = PermissionUtils.hasNotificationPermission(context)
                hasStorage = PermissionUtils.hasStoragePermission(context)
                hasBattery = isIgnoringBatteryOpt(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotification = granted || PermissionUtils.hasNotificationPermission(context)
    }

    val storageLegacyLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasStorage = PermissionUtils.hasStoragePermission(context)
    }

    val archivePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            localArchiveUri = uri.toString()
            localArchiveName = queryDisplayName(context, uri)
        }
    }

    BackHandler(enabled = step > 1) {
        step = (step - 1).coerceAtLeast(1)
    }

    val runtimeReady = mode == OnboardingMode.REMOTE ||
        bootstrapState.stage == OnboardingBootstrapStage.READY ||
        LinuxEnvironmentManager.installed(context, distro)

    val cliJobs by remember(context) { LocalCliJobs.observe(context) }
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val dshStatus by DshLocalRuntime.status.collectAsStateWithLifecycle()
    val installedCliMap by produceState<Map<String, Boolean>>(
        initialValue = emptyMap(),
        runtimeReady,
        cliJobs,
        dshStatus.phase,
    ) {
        if (!runtimeReady || mode == OnboardingMode.REMOTE) {
            value = emptyMap()
            return@produceState
        }
        value = withContext(Dispatchers.IO) {
            val runtime = RuntimeEnvironments.current(context)
            val target = SharedTools.installedEnvironment(context, runtime.id) ?: return@withContext emptyMap()
            runCatching {
                SharedTools.inspectEnvironment(context, target)
                    .associate { it.toolId to (it.installed && it.compatible) }
            }.getOrDefault(emptyMap())
        }
    }

    val anyCliReadyAndEnabled = mode == OnboardingMode.REMOTE ||
        (runtimeReady && enabledAgents.any { kind ->
            val id = agentToolId(kind)
            id != null && installedCliMap[id] == true
        })

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
        ) {
            OnboardingTopBar(
                step = step,
                onBack = { step = (step - 1).coerceAtLeast(1) },
            )

            if (step > 1 && mode == OnboardingMode.LOCAL && bootstrapState.stage != OnboardingBootstrapStage.IDLE) {
                OnboardingBootstrapPill(
                    state = bootstrapState,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                when (step) {
                    1 -> OnboardingStep1Runtime(
                        mode = mode,
                        onModeChange = { mode = it },
                        rootAvailable = rootAvailable,
                        selectedExecutor = selectedExecutor,
                        onSelectExecutor = { selectedExecutor = it },
                        selectedMirror = selectedMirror,
                        onOpenMirrorSheet = { showMirrorSheet = true },
                        localArchiveName = localArchiveName,
                        onPickArchive = { archivePicker.launch(arrayOf("*/*")) },
                        includePython = includePython,
                        onTogglePython = { includePython = !includePython },
                        remoteUrl = remoteUrl,
                        onRemoteUrlChange = { remoteUrl = it },
                        remoteToken = remoteToken,
                        onRemoteTokenChange = { remoteToken = it },
                    )
                    2 -> OnboardingStep2Permissions(
                        hasNotification = hasNotification,
                        hasStorage = hasStorage,
                        hasBattery = hasBattery,
                        autoStartVisited = autoStartVisited,
                        onRequestNotification = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                LocalAutomationPermissions.openNotificationSettings(context)
                            }
                        },
                        onRequestStorage = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                AppStoragePermissionManager.requestStoragePermission(context)
                            } else {
                                storageLegacyLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.READ_EXTERNAL_STORAGE,
                                        Manifest.permission.WRITE_EXTERNAL_STORAGE,
                                    )
                                )
                            }
                        },
                        onRequestBattery = { LocalAutomationPermissions.openBatteryOptimizationSettings(context) },
                        onRequestAutoStart = {
                            autoStartVisited = true
                            LocalAutomationPermissions.openAutoStartSettings(context)
                        },
                    )
                    else -> OnboardingStep3Models(
                        isRemote = mode == OnboardingMode.REMOTE,
                        runtimeReady = runtimeReady,
                        enabledAgents = enabledAgents,
                        installedCliMap = installedCliMap,
                        cliJobs = cliJobs,
                        dshInstalling = dshStatus.phase == DshLocalRuntime.Phase.INSTALLING,
                        queuedClis = bootstrapState.queuedClis,
                        paseo = paseo,
                        onDownloadCli = { cliId ->
                            if (mode == OnboardingMode.LOCAL && !runtimeReady) {
                                OnboardingBootstrapCoordinator.toggleQueuedCli(context, cliId)
                                if (bootstrapState.stage == OnboardingBootstrapStage.IDLE) {
                                    OnboardingBootstrapCoordinator.start(
                                        context = context,
                                        distro = distro,
                                        executor = selectedExecutor,
                                        imageSource = selectedMirror,
                                        includePython = includePython,
                                        localArchiveUri = localArchiveUri?.let(Uri::parse),
                                    )
                                }
                            } else {
                                OnboardingBootstrapCoordinator.installCli(context, cliId)
                            }
                        },
                        onToggleAgent = { kind, enable ->
                            val next = if (enable) enabledAgents + kind else enabledAgents - kind
                            onApplyAgents(next)
                        },
                    )
                }
                Spacer(Modifier.height(16.dp))
            }

            // Full-width symmetrical bottom primary CTA across all 3 steps
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            ) {
                when (step) {
                    1 -> DsButton(
                        text = stringResource(R.string.onboarding_step_continue),
                        onClick = {
                            if (mode == OnboardingMode.LOCAL) {
                                OnboardingBootstrapCoordinator.start(
                                    context = context,
                                    distro = distro,
                                    executor = selectedExecutor,
                                    imageSource = selectedMirror,
                                    includePython = includePython,
                                    localArchiveUri = localArchiveUri?.let(Uri::parse),
                                )
                            } else {
                                val trimmedUrl = remoteUrl.trim()
                                if (trimmedUrl.isNotEmpty()) {
                                    scope.launch {
                                        authPreferences.saveRemoteModeSync(true)
                                        authPreferences.saveAgyBridgeHttpUrl(trimmedUrl)
                                        if (remoteToken.isNotBlank()) {
                                            authPreferences.saveSecurityToken(remoteToken.trim())
                                        }
                                    }
                                }
                            }
                            step = 2
                        },
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    2 -> DsButton(
                        text = stringResource(R.string.onboarding_step_continue),
                        onClick = { step = 3 },
                        kind = DsButtonKind.PRIMARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    else -> DsButton(
                        text = stringResource(
                            if (anyCliReadyAndEnabled) R.string.onboarding_step_start
                            else R.string.onboarding_step_skip
                        ),
                        onClick = onCompleted,
                        kind = if (anyCliReadyAndEnabled) DsButtonKind.PRIMARY else DsButtonKind.SECONDARY,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    if (showMirrorSheet) {
        val options = remember(distro) { LinuxEnvironmentManager.availableImageSources(distro) }
        DsBottomSheet(onDismiss = { showMirrorSheet = false }) {
            DsSheetHeader(
                title = stringResource(R.string.onboarding_mirror_sheet_title),
                actions = {
                    DsTopBarIconButton(
                        icon = DsRoundedIcons.Close,
                        contentDescription = stringResource(R.string.onboarding_mirror_sheet_close),
                        onClick = { showMirrorSheet = false },
                    )
                },
            )
            DsSheetScrollColumn {
                DsGroupedCard(modifier = Modifier.selectableGroup(), contentPadding = PaddingValues(10.dp)) {
                    options.forEach { option ->
                        DsChoiceRow(
                            title = linuxImageSourceLabel(option),
                            selected = option == selectedMirror,
                            onClick = {
                                selectedMirror = option
                                LinuxEnvironmentManager.setImageSourcePreference(context, option)
                                showMirrorSheet = false
                            },
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun OnboardingTopBar(step: Int, onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        if (step > 1) {
            DsTopBarIconButton(
                icon = DsRoundedIcons.Back,
                contentDescription = stringResource(R.string.onboarding_step_back),
                onClick = onBack,
            )
        } else {
            Spacer(Modifier.size(36.dp))
        }

        Row(
            modifier = Modifier.width(156.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (n in 1..3) {
                val active = n == step
                val done = n < step
                Box(
                    modifier = Modifier
                        .weight(if (active) 1.7f else 1f)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                active -> MaterialTheme.colorScheme.onSurface
                                done -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                                else -> MaterialTheme.colorScheme.outlineVariant
                            }
                        ),
                )
            }
        }

        Box(modifier = Modifier.width(36.dp), contentAlignment = Alignment.CenterEnd) {
            Text(
                text = stringResource(R.string.onboarding_step_counter, step, 3),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun OnboardingBootstrapPill(state: OnboardingBootstrapState, modifier: Modifier = Modifier) {
    val isReady = state.stage == OnboardingBootstrapStage.READY
    val isFailed = state.stage == OnboardingBootstrapStage.FAILED
    val title = when (state.stage) {
        OnboardingBootstrapStage.READY -> stringResource(R.string.onboarding_progress_ready)
        OnboardingBootstrapStage.FAILED -> state.error ?: stringResource(R.string.onboarding_progress_failed)
        OnboardingBootstrapStage.BASE_TOOLS -> state.message.ifBlank { stringResource(R.string.onboarding_progress_tools) }
        else -> state.message.ifBlank { stringResource(R.string.onboarding_progress_linux) }
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = dsGroupedCardColor(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isFailed) AppColors.danger else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (isReady) stringResource(R.string.onboarding_progress_done) else "${state.percent}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isReady) AppColors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { (if (isReady) 100 else state.percent).coerceIn(0, 100) / 100f },
                modifier = Modifier.fillMaxWidth().height(3.dp).clip(CircleShape),
                color = if (isReady) AppColors.success else MaterialTheme.colorScheme.onSurface,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            )
        }
    }
}

@Composable
private fun OnboardingStep1Runtime(
    mode: OnboardingMode,
    onModeChange: (OnboardingMode) -> Unit,
    rootAvailable: Boolean,
    selectedExecutor: LinuxExecutorPreference,
    onSelectExecutor: (LinuxExecutorPreference) -> Unit,
    selectedMirror: LinuxImageSourcePreference,
    onOpenMirrorSheet: () -> Unit,
    localArchiveName: String?,
    onPickArchive: () -> Unit,
    includePython: Boolean,
    onTogglePython: () -> Unit,
    remoteUrl: String,
    onRemoteUrlChange: (String) -> Unit,
    remoteToken: String,
    onRemoteTokenChange: (String) -> Unit,
) {
    val cardBg = dsGroupedCardColor()
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.onboarding_brand_eyebrow),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.onboarding_step1_title),
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.onboarding_step1_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(14.dp))

        DsSlidingSelector(
            options = listOf(
                DsSegmentOption(OnboardingMode.LOCAL, stringResource(R.string.onboarding_mode_local)),
                DsSegmentOption(OnboardingMode.REMOTE, stringResource(R.string.onboarding_mode_remote)),
            ),
            selected = mode,
            onSelect = onModeChange,
            equalWidth = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(16.dp))

        if (mode == OnboardingMode.LOCAL) {
            DsSectionHeader(stringResource(R.string.onboarding_executor_section))
            Spacer(Modifier.height(6.dp))
            DsGroupedCard(
                modifier = Modifier.selectableGroup(),
                containerColor = cardBg,
                contentPadding = PaddingValues(10.dp)
            ) {
                val execChoices = buildList {
                    if (rootAvailable) {
                        add(Triple(LinuxExecutorPreference.ROOT, "Root", R.string.onboarding_executor_root_desc))
                    }
                    add(Triple(LinuxExecutorPreference.CREST, "Crest", R.string.onboarding_executor_crest_desc))
                    add(Triple(LinuxExecutorPreference.BURROW, "Burrow", R.string.onboarding_executor_burrow_desc))
                    add(Triple(LinuxExecutorPreference.AUTO, stringResource(R.string.settings_terminal_shell_auto), R.string.onboarding_executor_auto_desc))
                }
                execChoices.forEach { (pref, title, descRes) ->
                    val recommended = (rootAvailable && pref == LinuxExecutorPreference.ROOT) ||
                        (!rootAvailable && pref == LinuxExecutorPreference.CREST)
                    DsChoiceRow(
                        title = title,
                        subtitle = stringResource(descRes),
                        subtitleMaxLines = 1,
                        badge = if (recommended) stringResource(R.string.onboarding_executor_recommended) else null,
                        selected = selectedExecutor == pref,
                        onClick = { onSelectExecutor(pref) },
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            DsSectionHeader(stringResource(R.string.onboarding_mirror_section))
            Spacer(Modifier.height(6.dp))
            DsGroupedCard(containerColor = cardBg) {
                DsSettingsRow(
                    title = stringResource(R.string.onboarding_mirror_row_title),
                    subtitle = stringResource(R.string.onboarding_mirror_row_subtitle),
                    trailingText = linuxImageSourceLabel(selectedMirror),
                    showChevron = true,
                    onClick = onOpenMirrorSheet,
                )
                DsInsetDivider()
                DsSettingsRow(
                    title = stringResource(R.string.onboarding_import_archive_title),
                    subtitle = localArchiveName?.let {
                        stringResource(R.string.onboarding_import_archive_selected, it)
                    } ?: stringResource(R.string.onboarding_import_archive_subtitle),
                    trailing = {
                        DsButton(
                            text = stringResource(
                                if (localArchiveName != null) R.string.onboarding_import_archive_repick
                                else R.string.onboarding_import_archive_pick
                            ),
                            onClick = onPickArchive,
                            kind = DsButtonKind.SECONDARY,
                            size = DsButtonSize.COMPACT,
                        )
                    },
                    onClick = onPickArchive,
                )
            }

            Spacer(Modifier.height(14.dp))
            DsSectionHeader(stringResource(R.string.onboarding_tools_section))
            Spacer(Modifier.height(6.dp))
            DsGroupedCard(containerColor = cardBg) {
                DsSettingsRow(
                    title = SharedTool.NODE.title,
                    subtitle = stringResource(R.string.onboarding_tool_node_desc),
                    trailingText = stringResource(R.string.onboarding_tools_required_badge),
                    trailing = { DsCheckbox(checked = true, onCheckedChange = null, enabled = false) },
                )
                DsInsetDivider()
                DsSettingsRow(
                    title = SharedTool.GIT.title,
                    subtitle = stringResource(R.string.onboarding_tool_git_desc),
                    trailingText = stringResource(R.string.onboarding_tools_required_badge),
                    trailing = { DsCheckbox(checked = true, onCheckedChange = null, enabled = false) },
                )
                DsInsetDivider()
                DsSettingsRow(
                    title = SharedTool.PYTHON.title,
                    subtitle = stringResource(R.string.onboarding_tool_python_desc),
                    trailing = { DsCheckbox(checked = includePython, onCheckedChange = { onTogglePython() }) },
                    onClick = onTogglePython,
                )
            }
        } else {
            DsGroupedCard(containerColor = cardBg, contentPadding = PaddingValues(16.dp)) {
                DsTextField(
                    value = remoteUrl,
                    onValueChange = onRemoteUrlChange,
                    label = stringResource(R.string.onboarding_remote_url_label),
                    placeholder = stringResource(R.string.onboarding_remote_url_placeholder),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                DsTextField(
                    value = remoteToken,
                    onValueChange = onRemoteTokenChange,
                    label = stringResource(R.string.onboarding_remote_token_label),
                    placeholder = stringResource(R.string.onboarding_remote_token_placeholder),
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.onboarding_remote_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun OnboardingStep2Permissions(
    hasNotification: Boolean,
    hasStorage: Boolean,
    hasBattery: Boolean,
    autoStartVisited: Boolean,
    onRequestNotification: () -> Unit,
    onRequestStorage: () -> Unit,
    onRequestBattery: () -> Unit,
    onRequestAutoStart: () -> Unit,
) {
    val cardBg = dsGroupedCardColor()
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.onboarding_step2_title),
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.onboarding_step2_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(16.dp))

        DsSectionHeader(stringResource(R.string.onboarding_perms_basic_section))
        Spacer(Modifier.height(6.dp))
        DsGroupedCard(containerColor = cardBg) {
            PermissionActionRow(
                title = stringResource(R.string.onboarding_perm_notification_title),
                subtitle = stringResource(R.string.onboarding_perm_notification_desc),
                granted = hasNotification,
                actionLabel = stringResource(R.string.onboarding_perm_grant),
                onAction = onRequestNotification,
            )
            DsInsetDivider()
            PermissionActionRow(
                title = stringResource(R.string.onboarding_perm_storage_title),
                subtitle = stringResource(R.string.onboarding_perm_storage_desc),
                granted = hasStorage,
                actionLabel = stringResource(R.string.onboarding_perm_grant),
                onAction = onRequestStorage,
            )
        }

        Spacer(Modifier.height(16.dp))
        DsSectionHeader(stringResource(R.string.onboarding_perms_keepalive_section))
        Spacer(Modifier.height(6.dp))
        DsGroupedCard(containerColor = cardBg) {
            PermissionActionRow(
                title = stringResource(R.string.onboarding_perm_battery_title),
                subtitle = stringResource(R.string.onboarding_perm_battery_desc),
                granted = hasBattery,
                actionLabel = stringResource(R.string.onboarding_perm_grant),
                onAction = onRequestBattery,
            )
            DsInsetDivider()
            PermissionActionRow(
                title = stringResource(R.string.onboarding_perm_autostart_title),
                subtitle = stringResource(R.string.onboarding_perm_autostart_desc),
                granted = autoStartVisited,
                actionLabel = stringResource(R.string.onboarding_perm_open_settings),
                onAction = onRequestAutoStart,
            )
        }
    }
}

@Composable
private fun PermissionActionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    DsSettingsRow(
        title = title,
        subtitle = subtitle,
        trailing = {
            if (granted) {
                Text(
                    text = stringResource(R.string.onboarding_perm_granted),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.success,
                )
            } else {
                DsButton(
                    text = actionLabel,
                    onClick = onAction,
                    kind = DsButtonKind.SECONDARY,
                    size = DsButtonSize.COMPACT,
                )
            }
        },
        onClick = if (!granted) onAction else null,
    )
}

@Composable
private fun OnboardingStep3Models(
    isRemote: Boolean,
    runtimeReady: Boolean,
    enabledAgents: Set<AgentKind>,
    installedCliMap: Map<String, Boolean>,
    cliJobs: Map<String, LocalCliJobs.JobState>,
    dshInstalling: Boolean,
    queuedClis: Set<String>,
    paseo: ai.antigem.data.agent.paseo.PaseoV2Controller?,
    onDownloadCli: (String) -> Unit,
    onToggleAgent: (AgentKind, Boolean) -> Unit,
) {
    val cardBg = dsGroupedCardColor()
    val paseoState = paseo?.connectionConfig?.collectAsStateWithLifecycle()
    val paseoEnabled = paseoState?.value?.enabled == true

    val rows = listOf(
        Triple(AgentKind.AGY, "Antigravity", R.string.onboarding_cli_agy_desc),
        Triple(AgentKind.CLAUDE, "Claude Code", R.string.onboarding_cli_claude_desc),
        Triple(AgentKind.CODEX, "Codex", R.string.onboarding_cli_codex_desc),
        Triple(AgentKind.OPENCODE, "OpenCode", R.string.onboarding_cli_opencode_desc),
        Triple(AgentKind.DSH, "DeepSeek Harness", R.string.onboarding_cli_dsh_desc),
    )

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.onboarding_step3_title),
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.onboarding_step3_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Spacer(Modifier.height(16.dp))

        DsGroupedCard(containerColor = cardBg) {
            rows.forEachIndexed { idx, (kind, title, descRes) ->
                if (idx > 0) DsInsetDivider()
                val toolId = agentToolId(kind) ?: return@forEachIndexed
                val installed = isRemote || installedCliMap[toolId] == true
                val installing = (toolId == "dsh" && dshInstalling) || cliJobs[toolId]?.running == true
                val queued = !isRemote && !runtimeReady && toolId in queuedClis

                DsSettingsRow(
                    title = title,
                    subtitle = stringResource(descRes),
                    subtitleMaxLines = 1,
                    leading = {
                        AgentBrandLogo(
                            agent = kind,
                            size = BrandLogoSizes.Settings,
                            tone = BrandLogoTone.BrandColor,
                        )
                    },
                    trailing = {
                        when {
                            installing -> Text(
                                text = stringResource(R.string.onboarding_cli_installing),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            queued -> DsButton(
                                text = stringResource(R.string.onboarding_cli_queued),
                                onClick = { onDownloadCli(toolId) },
                                kind = DsButtonKind.SECONDARY,
                                size = DsButtonSize.COMPACT,
                            )
                            !installed -> DsButton(
                                text = stringResource(R.string.onboarding_cli_download),
                                onClick = { onDownloadCli(toolId) },
                                kind = DsButtonKind.PRIMARY,
                                size = DsButtonSize.COMPACT,
                            )
                            else -> DsSwitch(
                                checked = kind in enabledAgents,
                                onCheckedChange = { onToggleAgent(kind, it) },
                            )
                        }
                    },
                )
            }
            if (paseo != null) {
                DsInsetDivider()
                DsSettingsRow(
                    title = "Paseo",
                    subtitle = stringResource(R.string.onboarding_cli_paseo_desc),
                    subtitleMaxLines = 1,
                    leading = { BrandLogo(BrandMarks.PASEO, size = 24.dp) },
                    trailing = {
                        DsSwitch(
                            checked = paseoEnabled,
                            onCheckedChange = { paseo.setEnabled(it) },
                            enabled = runtimeReady,
                        )
                    },
                )
            }
        }
    }
}

private fun agentToolId(kind: AgentKind): String? = when (kind) {
    AgentKind.AGY -> "agy"
    AgentKind.CLAUDE -> "claude"
    AgentKind.CODEX -> "codex"
    AgentKind.OPENCODE -> "opencode"
    AgentKind.DSH -> "dsh"
    else -> null
}

private fun queryDisplayName(context: android.content.Context, uri: Uri): String {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull().orEmpty().ifBlank { uri.lastPathSegment ?: "archive.tar.xz" }
}

private fun isIgnoringBatteryOpt(context: android.content.Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
    val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as? PowerManager
    return pm?.isIgnoringBatteryOptimizations(context.packageName) == true
}
