package com.agclio.ui.onboarding

import com.agclio.core.resources.R
import com.agclio.data.automation.LocalAutomationPermissions
import com.agclio.data.local.AppStoragePermissionManager
import com.agclio.data.local.DshLocalRuntime
import com.agclio.data.local.LinuxEnvironmentManager
import com.agclio.data.local.LinuxExecutorPreference
import com.agclio.data.local.LinuxImageSourcePreference
import com.agclio.data.local.LinuxTerminalRuntime
import com.agclio.data.local.LocalCliJobs
import com.agclio.data.local.OnboardingBootstrapCoordinator
import com.agclio.data.local.OnboardingBootstrapStage
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.local.SharedTools
import com.agclio.data.preferences.AppBuildConfig
import com.agclio.data.preferences.AuthPreferences
import com.agclio.theme.AppColors
import com.agclio.domain.model.AgentKind
import com.agclio.ui.components.PermissionUtils
import com.agclio.ui.designsystem.DsBottomSheet
import com.agclio.ui.designsystem.DsButton
import com.agclio.ui.designsystem.DsButtonKind
import com.agclio.ui.designsystem.DsButtonSize
import com.agclio.ui.designsystem.DsChoiceRow
import com.agclio.ui.designsystem.DsMorphSwapStyle
import com.agclio.ui.designsystem.DsMorphingContent
import com.agclio.ui.designsystem.DsRoundedIcons
import com.agclio.ui.designsystem.DsSheetScrollColumn
import com.agclio.ui.designsystem.DsTopBarIconButton
import com.agclio.ui.settings.linuxImageSourceLabel
import android.Manifest
import android.net.Uri
import android.os.Build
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.selection.selectableGroup

internal enum class OnboardingMode { LOCAL, REMOTE }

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
    var remoteUrlError by remember { mutableStateOf<String?>(null) }
    var savingRemote by remember { mutableStateOf(false) }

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
            val runtime = RuntimeEnvironments.byId(context, "app:linux:${distro.container}")
                ?: RuntimeEnvironments.current(context)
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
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
                if (bootstrapState.stage == OnboardingBootstrapStage.FAILED) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DsButton(
                            text = stringResource(R.string.agclio_chat_shell_retry),
                            onClick = {
                                OnboardingBootstrapCoordinator.start(
                                    context = context,
                                    distro = distro,
                                    executor = selectedExecutor,
                                    imageSource = selectedMirror,
                                    includePython = includePython,
                                    localArchiveUri = localArchiveUri?.let(Uri::parse),
                                )
                            },
                            kind = DsButtonKind.PRIMARY,
                            size = DsButtonSize.COMPACT,
                        )
                        if (selectedMirror != LinuxImageSourcePreference.AUTO) {
                            DsButton(
                                text = stringResource(R.string.linux_image_source_auto),
                                onClick = {
                                    selectedMirror = LinuxImageSourcePreference.AUTO
                                    LinuxEnvironmentManager.setImageSourcePreference(
                                        context,
                                        LinuxImageSourcePreference.AUTO,
                                    )
                                    OnboardingBootstrapCoordinator.start(
                                        context = context,
                                        distro = distro,
                                        executor = selectedExecutor,
                                        imageSource = LinuxImageSourcePreference.AUTO,
                                        includePython = includePython,
                                        localArchiveUri = localArchiveUri?.let(Uri::parse),
                                    )
                                },
                                kind = DsButtonKind.SECONDARY,
                                size = DsButtonSize.COMPACT,
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                DsMorphingContent(
                    targetState = step,
                    style = DsMorphSwapStyle.SCALE_MORPH,
                    modifier = Modifier.fillMaxWidth(),
                    label = "onboarding_step_content",
                ) { currentStep ->
                    Column(modifier = Modifier.fillMaxWidth()) {
                    when (currentStep) {
                    1 -> {
                        OnboardingStep1Runtime(
                            mode = mode,
                            onModeChange = {
                                mode = it
                                remoteUrlError = null
                            },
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
                            onRemoteUrlChange = {
                                remoteUrl = it
                                remoteUrlError = null
                            },
                            remoteToken = remoteToken,
                            onRemoteTokenChange = { remoteToken = it },
                        )
                        val urlError = remoteUrlError
                        if (mode == OnboardingMode.REMOTE && !urlError.isNullOrBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = urlError,
                                style = MaterialTheme.typography.bodySmall,
                                color = AppColors.danger,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                        }
                    }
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
                    }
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
                        enabled = !savingRemote,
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
                                step = 2
                            } else {
                                if (savingRemote) return@DsButton
                                val normalizedUrl = AuthPreferences.normalizeServerUrl(
                                    remoteUrl.trim(),
                                    AppBuildConfig.bridgePort,
                                )
                                if (normalizedUrl == null) {
                                    remoteUrlError = context.getString(R.string.agclio_dsh_models_invalid_url)
                                    return@DsButton
                                }
                                remoteUrlError = null
                                savingRemote = true
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            authPreferences.saveRemoteModeSync(true)
                                        }
                                        authPreferences.saveAgyBridgeHttpUrl(normalizedUrl)
                                        if (remoteToken.isNotBlank()) {
                                            authPreferences.saveSecurityToken(remoteToken.trim())
                                        }
                                        step = 2
                                    } finally {
                                        savingRemote = false
                                    }
                                }
                            }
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
        DsBottomSheet(
            onDismiss = { showMirrorSheet = false },
            title = stringResource(R.string.onboarding_mirror_sheet_title),
        ) {
            DsSheetScrollColumn {
                Column(modifier = Modifier.fillMaxWidth().selectableGroup()) {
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
