package com.agclio

import com.agclio.core.resources.R
import com.agclio.data.local.RuntimeEnvironments
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.agclio.ui.designsystem.LocalMaterialPageActive
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.agclio.theme.GeminiTheme
import com.agclio.theme.applyAgclioWindowEdgeToEdge
import com.agclio.data.agent.ChatRunNotification
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import com.agclio.ui.chat.ChatScreen
import com.agclio.ui.chat.ChatViewModel
import com.agclio.ui.chat.ChatViewModelHolder
import com.agclio.navigation.AppRoute
import com.agclio.navigation.rememberAppPredictiveBackProgress
import com.agclio.navigation.toViewModeOrNull
import com.agclio.theme.AppMotion
import com.agclio.theme.ThemeManager
import com.agclio.theme.rememberReducedMotion
import androidx.compose.runtime.saveable.rememberSaveable
import com.agclio.ui.ide.IdeScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {

    companion object {
        private var instanceRef: java.lang.ref.WeakReference<MainActivity>? = null

        val currentInstance: MainActivity?
            get() = instanceRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

        fun showToast(message: String) {
            com.agclio.ui.components.AppToastHelper.showToast(message)
        }
    }

    private val chatViewModel: ChatViewModel by lazy { ChatViewModelHolder.get(application) }
    private val appAuthPrefs: com.agclio.data.preferences.AuthPreferences by lazy {
        com.agclio.data.preferences.AuthPreferences.getInstance(applicationContext)
    }

    private inline fun runStartupStep(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "Non-critical startup step '$name' failed", t)
        }
    }

    private var serviceStartupJob: kotlinx.coroutines.Job? = null
    private var skipInitialResumeRefresh = false
    private val updateCheckRequests = com.agclio.data.updater.UpdateLaunchRequests()

    private fun openUpdateIntent(intent: Intent?): Boolean {
        val extra = com.agclio.data.updater.UpdateLaunchRequests.EXTRA_REQUEST_TOKEN
        if (!updateCheckRequests.open(intent?.action, intent?.getStringExtra(extra))) return false
        // Consume only our own action, so Activity recreation cannot interpret
        // the original launch Intent as another click.
        intent?.action = null
        intent?.removeExtra(extra)
        return true
    }

    private fun requestHighRefreshRate() {
        runCatching {
            val activeDisplay = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay
            } ?: return
            val currentMode = activeDisplay.mode
            val bestMode = activeDisplay.supportedModes
                .filter { it.physicalWidth == currentMode.physicalWidth && it.physicalHeight == currentMode.physicalHeight }
                .maxByOrNull { it.refreshRate }
                ?: return
            if (bestMode.refreshRate > currentMode.refreshRate || window.attributes.preferredDisplayModeId != bestMode.modeId) {
                window.attributes = window.attributes.apply {
                    preferredDisplayModeId = bestMode.modeId
                }
            }
        }
    }

    private fun startLocalServices() {
        // Keep the foreground-service request on the activity lifecycle.
        if (!com.agclio.data.service.AgclioService.isRunning) {
            runStartupStep("AgclioService") { com.agclio.data.service.AgclioService.start(this) }
        }
        if (serviceStartupJob?.isActive == true) return
        serviceStartupJob = lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runStartupStep("LocalServerManager") {
                com.agclio.data.local.LocalServerManager.autoStartOnAppLaunch(applicationContext)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val createStartMs = android.os.SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            ),
            navigationBarStyle = SystemBarStyle.auto(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            )
        )
        applyAgclioWindowEdgeToEdge(window)
        requestHighRefreshRate()
        instanceRef = java.lang.ref.WeakReference(this)
        skipInitialResumeRefresh = true
        startLocalServices()
        lifecycleScope.launch(Dispatchers.IO) {
            val appCtx = applicationContext
            runStartupStep("GlobalContext") { com.agclio.data.context.GlobalContext.init(appCtx) }
            // Saved prompt commands must be available on a cold start, not only after opening Settings.
            runStartupStep("CustomSlashCommands") { com.agclio.data.remote.CustomSlashCommands.init(appCtx) }
            runStartupStep("AgentMemory") { com.agclio.data.memory.AgentMemory.init(appCtx) }
            runStartupStep("IdeDaemonManager") { com.agclio.data.daemon.IdeDaemonManager.init(appCtx) }
            runStartupStep("LocalTerminalBridge") { com.agclio.data.local.LocalTerminalBridge.instance.init(appCtx) }
            runStartupStep("AndroidLocalBridgeServer") { com.agclio.data.remote.AndroidLocalBridgeServer.instance.start(appCtx) }
        }
        // ExplorerPrefs initializes on demand in FileExplorer.
        // Temporary-file maintenance does not compete with first-frame or CLI startup I/O.
        window.decorView.doOnPreDraw { view ->
            val firstPreDrawMs = android.os.SystemClock.elapsedRealtime() - createStartMs
            if (BuildConfig.DEBUG) android.util.Log.d("MainActivity", "[AppStartupTiming] firstPreDrawMs=$firstPreDrawMs")
            runCatching { reportFullyDrawn() }
            view.post {
                runStartupStep("ChatCompletionMonitor") { com.agclio.data.agent.ChatCompletionMonitor.start(application, chatViewModel) }
                runStartupStep("MemorySync") { com.agclio.data.agent.MemorySync.start(chatViewModel) }
                runStartupStep("UnifiedHistorySync") { com.agclio.data.agent.UnifiedHistorySync.start(chatViewModel) }
                lifecycleScope.launch(Dispatchers.IO) {
                    delay(5_000L)
                    runStartupStep("CacheJanitor") { com.agclio.data.files.CacheJanitor.trimAll(applicationContext) }
                }
            }
        }
        // An Activity recreation restores navigation; the original launch intent is not a new request.
        updateCheckRequests.restore(savedInstanceState?.getString("update-handled-token"),
            savedInstanceState?.getString("update-pending-token"))
        savedInstanceState?.getString("dot-pending-room")?.let { room ->
            if (com.agclio.ui.team.DotMessageNotifications.pendingRoom.value == null) {
                com.agclio.ui.team.DotMessageNotifications.requestOpen(room)
                chatViewModel.requestViewMode("CHAT")
            }
        }
        if (!openUpdateIntent(intent) && !openDotRoomIntent(intent) && savedInstanceState == null) {
            updateCheckRequests.normalLaunch()
            if (!openChatRunIntent(intent)) handleIncomingFileIntent(intent)
        }
        if (BuildConfig.DEBUG) android.util.Log.d("MainActivity", "[AppStartupTiming] onCreateBeforeSetContentMs=${android.os.SystemClock.elapsedRealtime() - createStartMs}")

        setContent {
            val initialThemeMode = remember { appAuthPrefs.getThemeModeSync() }
            val persistedThemeMode by appAuthPrefs.themeMode.collectAsStateWithLifecycle(initialValue = initialThemeMode)
            val optimisticThemeMode = ThemeManager.optimisticThemeMode
            LaunchedEffect(persistedThemeMode) {
                if (ThemeManager.optimisticThemeMode == persistedThemeMode) {
                    ThemeManager.updateOptimisticThemeMode(null)
                }
            }
            val themeMode = optimisticThemeMode ?: persistedThemeMode
            val useDarkTheme = com.agclio.theme.resolveAppDarkTheme(themeMode)
            // The startup splash follows the app's own light / dark mode.
            LaunchedEffect(themeMode, useDarkTheme) { ThemeManager.syncSystemNightMode(themeMode) }

            val rootView = LocalView.current
            val reducedMotion = rememberReducedMotion()
            var displayedDarkTheme by remember { mutableStateOf(useDarkTheme) }
            var themeSnapshot by remember { mutableStateOf<ImageBitmap?>(null) }
            var themeSnapshotGeneration by remember { mutableIntStateOf(0) }
            val themeSnapshotAlpha = remember { Animatable(0f) }

            // Coordinated window-level snapshot crossfade when Light <-> Dark flips.
            LaunchedEffect(useDarkTheme) {
                val generation = ++themeSnapshotGeneration
                if (useDarkTheme == displayedDarkTheme) {
                    themeSnapshot = null
                    themeSnapshotAlpha.snapTo(0f)
                    return@LaunchedEffect
                }
                if (ThemeManager.themeCrossFadeEnabled || reducedMotion || !rootView.isLaidOut || rootView.width <= 0 || rootView.height <= 0) {
                    themeSnapshot = null
                    themeSnapshotAlpha.snapTo(0f)
                    displayedDarkTheme = useDarkTheme
                    return@LaunchedEffect
                }
                val captured = captureWindowSnapshotAsync(window, rootView)
                if (generation != themeSnapshotGeneration) {
                    return@LaunchedEffect
                }
                if (captured == null) {
                    themeSnapshot = null
                    themeSnapshotAlpha.snapTo(0f)
                    displayedDarkTheme = useDarkTheme
                    return@LaunchedEffect
                }
                try {
                    themeSnapshot = captured.asImageBitmap()
                    themeSnapshotAlpha.snapTo(1f)
                    displayedDarkTheme = useDarkTheme
                    withFrameNanos { }
                    themeSnapshotAlpha.animateTo(
                        targetValue = 0f,
                        animationSpec = AppMotion.Optical.themeCrossFade(reducedMotion)
                    )
                } finally {
                    if (generation == themeSnapshotGeneration) {
                        themeSnapshot = null
                        withContext(NonCancellable) {
                            themeSnapshotAlpha.snapTo(0f)
                        }
                    }
                }
            }

            val initialViewMode = remember {
                when (chatViewModel.requestedViewMode.value) {
                    "IDE" -> AppViewMode.IDE
                    "TERMINAL" -> AppViewMode.TERMINAL
                    "FILES" -> AppViewMode.FILES
                    "RUN" -> AppViewMode.RUN
                    "VIDEO" -> AppViewMode.VIDEO
                    else -> AppViewMode.CHAT
                }
            }
            var activeMode by rememberSaveable { mutableStateOf(initialViewMode) }
            var previousViewMode by rememberSaveable { mutableStateOf(AppViewMode.CHAT) }
            val currentViewMode = activeMode
            val terminalDraftBinding = remember { com.agclio.ui.chat.ChatTerminalDraftBinding() }
            var terminalDraftAction by remember { mutableStateOf<((String) -> Boolean)?>(null) }

            fun navigateToRoute(route: AppRoute) {
                val target = route.toViewModeOrNull() ?: return
                if (activeMode != target) {
                    terminalDraftAction = if (activeMode == AppViewMode.CHAT && target == AppViewMode.TERMINAL)
                        terminalDraftBinding.capture() else null
                    previousViewMode = activeMode
                    activeMode = target
                }
            }

            fun goBack(): Boolean {
                if (activeMode == AppViewMode.CHAT) return false
                terminalDraftAction = null
                activeMode = previousViewMode.takeUnless {
                    it == activeMode
                } ?: AppViewMode.CHAT
                return true
            }

            RequestedViewModeEffect(
                chatViewModel = chatViewModel,
                onNavigate = ::navigateToRoute
            )

            // In-app background Agent completion / approval notices when viewing another screen or chat.
            ChatCompletionNoticeEffects(
                activity = this@MainActivity,
                chatViewModel = chatViewModel,
                currentModeProvider = { activeMode },
                onOpenChatConversation = { conversationId ->
                    activeMode = AppViewMode.CHAT
                    chatViewModel.selectConversation(conversationId)
                }
            )

            var pendingUpdateInfo by remember { mutableStateOf<com.agclio.data.updater.AppUpdateInfo?>(null) }
            val updateManager = remember { com.agclio.data.updater.AppUpdateManager(this@MainActivity) }

            LaunchedEffect(Unit) {
                // The notification click and normal startup use the same update
                // check and dialog. Explicit taps also work with auto-check disabled.
                for (request in updateCheckRequests.requests) {
                    if (!com.agclio.data.updater.UpdateLaunchRequests.shouldCheck(request.explicit,
                        com.agclio.data.updater.UpdateCheckWorker.intervalHours(this@MainActivity))) continue
                    updateManager.checkForUpdates(forceCheck = request.explicit).onSuccess { info ->
                        pendingUpdateInfo = info
                        if (request.explicit && info == null) showToast(getString(R.string.settings_up_to_date))
                    }.onFailure {
                        if (request.explicit) showToast(getString(R.string.cli_panel_check_failed))
                    }
                    updateCheckRequests.complete(request)
                }
            }

            val context = androidx.compose.ui.platform.LocalContext.current
            val permissionOnboarding = remember { getPreferences(android.content.Context.MODE_PRIVATE) }

            val isInstalledState by chatViewModel.isLocalToolsInstalled
                .collectAsStateWithLifecycle(initialValue = remember(context) { RuntimeEnvironments.current(context).isInstalled })
            val remoteMode by remember { appAuthPrefs.observeRemoteMode() }
                .collectAsStateWithLifecycle(initialValue = com.agclio.data.preferences.AuthPreferences.currentRemoteMode)
            val currentRuntimeId = RuntimeEnvironments.current(context).id
            var previousRuntimeId by remember { mutableStateOf(currentRuntimeId) }
            var previouslyInstalled by remember { mutableStateOf(isInstalledState) }
            LaunchedEffect(currentRuntimeId, isInstalledState, remoteMode) {
                if (!remoteMode && !previouslyInstalled && isInstalledState && previousRuntimeId == currentRuntimeId) {
                    com.agclio.data.local.LocalServerManager.onLocalEnvironmentReady(context)
                }
                previousRuntimeId = currentRuntimeId
                previouslyInstalled = isInstalledState
            }

            var openRuntimeSettings by rememberSaveable { mutableStateOf(false) }
            val appNavigator = remember {
                object : com.agclio.navigation.AppNavigator {
                    override fun navigateTo(route: AppRoute) = navigateToRoute(route)
                    override fun navigateBack(): Boolean = goBack()
                    override fun openRuntimeSetup() {
                        if (!com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() &&
                            !RuntimeEnvironments.current(context).isInstalled) {
                            openRuntimeSettings = true
                            navigateToRoute(AppRoute.Chat)
                        }
                    }
                }
            }

            val canSetUpLocalRuntime = !remoteMode &&
                !com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint()
            val installRuntime = if (!isInstalledState && canSetUpLocalRuntime) appNavigator::openRuntimeSetup else null

            DisposableEffect(Unit) {
                com.agclio.data.local.OnboardingBootstrapCoordinator.onKeepAliveRequested = { ctx ->
                    com.agclio.data.service.AgclioService.start(ctx)
                }
                onDispose {}
            }
            // Evaluated once at launch so finishing Linux in background during Step 2/3 never kicks the user out mid-flow.
            var showOnboardingNow by rememberSaveable {
                val needsRuntime = !permissionOnboarding.getBoolean("runtime_setup_intro_completed", false) &&
                    canSetUpLocalRuntime && !RuntimeEnvironments.current(context).isInstalled
                val needsPermission = !permissionOnboarding.getBoolean("permission_onboarding_completed", false) &&
                    !com.agclio.ui.components.PermissionUtils.hasNotificationPermission(context)
                mutableStateOf(needsRuntime || needsPermission)
            }
            val onboardingEnabledAgents by chatViewModel.enabledAgents.collectAsStateWithLifecycle()
            // The route fade reveals this canvas. Use the destination's existing palette, not the app background.
            val workspaceSurface = if (showOnboardingNow) null else when (currentViewMode) {
                AppViewMode.IDE -> ThemeManager.colorsOf(ThemeManager.themeFor(true)).editorBg
                AppViewMode.TERMINAL -> ThemeManager.colorsOf(ThemeManager.themeFor(displayedDarkTheme)).terminalBg
                else -> null
            }
            Box(modifier = Modifier.fillMaxSize()) {
                GeminiTheme(
                    darkTheme = displayedDarkTheme,
                    workspaceSurface = workspaceSurface,
                    groupedSystemBars = currentViewMode == AppViewMode.RUN
                ) {
                    com.agclio.ui.components.AppNotificationHost {
                    CompositionLocalProvider(com.agclio.navigation.LocalAppNavigator provides appNavigator) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(workspaceSurface ?: MaterialTheme.colorScheme.background)
                    ) {
                        if (showOnboardingNow) {
                            com.agclio.ui.onboarding.OnboardingFlowScreen(
                                authPreferences = appAuthPrefs,
                                enabledAgents = onboardingEnabledAgents,
                                onApplyAgents = { chatViewModel.applyAgents(it) },
                                onCompleted = {
                                    permissionOnboarding.edit()
                                        .putBoolean("permission_onboarding_completed", true)
                                        .putBoolean("runtime_setup_intro_completed", true)
                                        .apply()
                                    showOnboardingNow = false
                                },
                            )
                        } else {
                            var skipNextRouteFade by remember { mutableStateOf(false) }
                            val backProgress = rememberAppPredictiveBackProgress(
                                enabled = currentViewMode != AppViewMode.CHAT,
                                holdOffscreenAfterCommit = false,
                                routeKey = currentViewMode
                            ) {
                                skipNextRouteFade = true
                                if (!goBack()) skipNextRouteFade = false
                            }
                            val isBackPreview = backProgress.isPreviewActive
                            val backDestination = previousViewMode.takeIf { it != currentViewMode } ?: AppViewMode.CHAT
                            val previewMode = backDestination.takeIf { isBackPreview }

                            val routeEnterAlpha = rememberAppRouteEnterAlpha(currentViewMode, reducedMotion, skipNextRouteFade) {
                                skipNextRouteFade = false
                            }
                            fun Modifier.routeEnterFade(isCurrent: Boolean): Modifier =
                                if (!isCurrent || isBackPreview || reducedMotion) this
                                else graphicsLayer { alpha = routeEnterAlpha() }

                            var isRouteEntering by remember { mutableStateOf(false) }
                            var lastObservedMode by remember { mutableStateOf(currentViewMode) }
                            LaunchedEffect(currentViewMode, reducedMotion, skipNextRouteFade) {
                                val routeChanged = lastObservedMode != currentViewMode
                                lastObservedMode = currentViewMode
                                if (!routeChanged || reducedMotion || skipNextRouteFade) {
                                    isRouteEntering = false
                                } else {
                                    isRouteEntering = true
                                    delay(AppMotion.Durations.FAST.toLong())
                                    isRouteEntering = false
                                }
                            }
                            val isRouteMotionActive = isBackPreview || isRouteEntering

                            var hasEverOpenedTerminal by remember { mutableStateOf(false) }
                            if (currentViewMode == AppViewMode.TERMINAL && !hasEverOpenedTerminal) {
                                hasEverOpenedTerminal = true
                            }

                            val focusCoordinator = remember { com.agclio.ui.components.AppFocusCoordinator() }
                            val density = androidx.compose.ui.platform.LocalDensity.current
                            val imeInsets = WindowInsets.ime

                            var previousModeForFocus by remember { mutableStateOf(currentViewMode) }

                            LaunchedEffect(currentViewMode, reducedMotion, skipNextRouteFade) {
                                val modeChanged = previousModeForFocus != currentViewMode
                                if (modeChanged && !reducedMotion && !skipNextRouteFade) {
                                    delay(AppMotion.Durations.FAST.toLong())
                                }
                                chatViewModel.setNativeTerminalOpen(currentViewMode == AppViewMode.TERMINAL)
                                com.agclio.data.run.RunPanel.setVisible(currentViewMode == AppViewMode.RUN)
                                if (modeChanged) {
                                    val isKeyboardOpen = imeInsets.getBottom(density) > 0
                                    focusCoordinator.transition(previousModeForFocus, currentViewMode, isKeyboardOpen)
                                    previousModeForFocus = currentViewMode
                                }
                            }

                            CompositionLocalProvider(
                                com.agclio.ui.components.LocalAppFocusCoordinator provides focusCoordinator
                            ) {
                                com.agclio.ui.designsystem.DsFluidPopupOverlayHost(modifier = Modifier.fillMaxSize()) {
                                Box(modifier = Modifier.fillMaxSize()) {
                                    // Persistent Chat Screen (Never destroyed on toggle)
                                    val isChatVisible = currentViewMode == AppViewMode.CHAT
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .placeRouteContent(
                                                visible = currentViewMode == AppViewMode.CHAT,
                                                preview = previewMode == AppViewMode.CHAT,
                                                keepMeasured = isBackPreview && backDestination == AppViewMode.CHAT,
                                                backProgress = backProgress
                                            )
                                            .routeEnterFade(isChatVisible)
                                    ) {
                                        com.agclio.ui.designsystem.DsRouteMotionHold(
                                            isMoving = isRouteMotionActive
                                        ) {
                                            com.agclio.ui.designsystem.DsKeyboardInsetHold(
                                                isActive = isChatVisible,
                                                modifier = Modifier.fillMaxSize(),
                                            ) {
                                                CompositionLocalProvider(LocalMaterialPageActive provides (isChatVisible || previewMode == AppViewMode.CHAT)) {
                                                    ChatScreen(
                                                        viewModel = chatViewModel,
                                                        terminalDraftBinding = terminalDraftBinding,
                                                        openRuntimeSettings = openRuntimeSettings,
                                                        onRuntimeSettingsOpened = { openRuntimeSettings = false },
                                                        isVisible = isChatVisible,
                                                        isTopBarVisible = isChatVisible || previewMode == AppViewMode.CHAT,
                                                        onNavigateToIde = {
                                                            navigateToRoute(AppRoute.Ide)
                                                        },
                                                        onNavigateToTerminal = {
                                                            navigateToRoute(AppRoute.Terminal)
                                                        },
                                                        onNavigateToFiles = {
                                                            navigateToRoute(AppRoute.Files)
                                                        },
                                                        onNavigateToVideo = {
                                                            navigateToRoute(AppRoute.Video)
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    // Persistent IDE Screen (Mounted on first visit; retains open tabs, daemon connection & state)
                                    var hasEverOpenedIde by remember { mutableStateOf(false) }
                                    val isIdeVisible = currentViewMode == AppViewMode.IDE
                                    if (isIdeVisible && !hasEverOpenedIde) hasEverOpenedIde = true
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .placeRouteContent(
                                                visible = currentViewMode == AppViewMode.IDE,
                                                preview = previewMode == AppViewMode.IDE,
                                                keepMeasured = isBackPreview && backDestination == AppViewMode.IDE,
                                                backProgress = backProgress
                                            )
                                            .routeEnterFade(isIdeVisible)
                                    ) {
                                        if (hasEverOpenedIde) {
                                            com.agclio.ui.designsystem.DsRouteMotionHold(
                                                isMoving = isRouteMotionActive
                                            ) {
                                                CompositionLocalProvider(LocalMaterialPageActive provides (isIdeVisible || previewMode == AppViewMode.IDE)) {
                                                    IdeScreen(
                                                        conversations = chatViewModel.conversations,
                                                        onProjectChanged = chatViewModel::onProjectChanged,
                                                        isVisible = currentViewMode == AppViewMode.IDE,
                                                        onNavigateToChat = {
                                                            navigateToRoute(AppRoute.Chat)
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    // Persistent Terminal Screen (Retains terminal tmux sessions & state)
                                    val isTerminalVisible = currentViewMode == AppViewMode.TERMINAL
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .placeRouteContent(
                                                visible = currentViewMode == AppViewMode.TERMINAL,
                                                preview = previewMode == AppViewMode.TERMINAL,
                                                keepMeasured = isBackPreview && backDestination == AppViewMode.TERMINAL,
                                                backProgress = backProgress
                                            )
                                            .routeEnterFade(isTerminalVisible)
                                    ) {
                                        com.agclio.ui.designsystem.DsRouteMotionHold(
                                            isMoving = isRouteMotionActive
                                        ) {
                                            RetainedTerminalRouteHost(
                                                hasEverOpenedTerminal = hasEverOpenedTerminal,
                                                isTerminalVisible = isTerminalVisible,
                                                isPreview = previewMode == AppViewMode.TERMINAL,
                                                isBackDestination = backDestination == AppViewMode.TERMINAL,
                                                installRuntime = installRuntime,
                                                prepareSelectionDraft = {
                                                    val captured = terminalDraftAction
                                                    if (activeMode != AppViewMode.TERMINAL || captured == null) null
                                                    else { text ->
                                                        if (activeMode != AppViewMode.TERMINAL || terminalDraftAction !== captured || !captured(text)) false
                                                        else { navigateToRoute(AppRoute.Chat); true }
                                                    }
                                                },
                                                onClose = {
                                                    if (activeMode == AppViewMode.TERMINAL) goBack()
                                                }
                                            )
                                        }
                                    }

                                    // Persistent Files Screen (file explorer: folder, history and clipboard survive switching away)
                                    var hasEverOpenedFiles by remember { mutableStateOf(false) }
                                    val isFilesVisible = currentViewMode == AppViewMode.FILES
                                    if (isFilesVisible && !hasEverOpenedFiles) hasEverOpenedFiles = true
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .placeRouteContent(
                                                visible = currentViewMode == AppViewMode.FILES,
                                                preview = previewMode == AppViewMode.FILES,
                                                keepMeasured = isBackPreview && backDestination == AppViewMode.FILES,
                                                backProgress = backProgress
                                            )
                                            .routeEnterFade(isFilesVisible)
                                    ) {
                                        if (hasEverOpenedFiles) {
                                            com.agclio.ui.designsystem.DsRouteMotionHold(
                                                isMoving = isRouteMotionActive
                                            ) {
                                                CompositionLocalProvider(LocalMaterialPageActive provides (isFilesVisible || previewMode == AppViewMode.FILES)) {
                                                    com.agclio.ui.files.FileExplorer(
                                                        stateKey = "screen",
                                                        // server / PC: a "This phone" tab too, to copy and move files between them
                                                        allowPhoneTab = true,
                                                        isVisible = currentViewMode == AppViewMode.FILES,
                                                        onClose = {
                                                            goBack()
                                                        },
                                                        onOpenedInIde = {
                                                            navigateToRoute(AppRoute.Ide)
                                                        },
                                                        onOpenFolderInIde = { folder ->
                                                            com.agclio.data.files.IdeFileLauncher.openFolderAsProject(folder)
                                                            chatViewModel.onProjectChanged(folder)
                                                            navigateToRoute(AppRoute.Ide)
                                                        },
                                                        onProjectCreated = { proj ->
                                                            com.agclio.data.daemon.IdeDaemonManager.setActiveProject(proj)
                                                            chatViewModel.onProjectChanged(proj.path)
                                                            navigateToRoute(AppRoute.Ide)
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    // Persistent Run Screen (a folder's commands and their live output; runs keep going on other screens)
                                    var hasEverOpenedRun by remember { mutableStateOf(false) }
                                    if (currentViewMode == AppViewMode.RUN && !hasEverOpenedRun) hasEverOpenedRun = true
                                    // the chat header's Run icon, the IDE's "Open Run panel" and the bubble ask for it
                                    LaunchedEffect(Unit) {
                                        com.agclio.data.run.RunPanel.openRequests.collect {
                                            navigateToRoute(AppRoute.Run)
                                        }
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .placeRouteContent(
                                                visible = currentViewMode == AppViewMode.RUN,
                                                preview = previewMode == AppViewMode.RUN,
                                                keepMeasured = isBackPreview && backDestination == AppViewMode.RUN,
                                                backProgress = backProgress
                                            )
                                            .routeEnterFade(currentViewMode == AppViewMode.RUN)
                                    ) {
                                        if (hasEverOpenedRun) {
                                            com.agclio.ui.designsystem.DsRouteMotionHold(
                                                isMoving = isRouteMotionActive
                                            ) {
                                                CompositionLocalProvider(LocalMaterialPageActive provides (currentViewMode == AppViewMode.RUN || previewMode == AppViewMode.RUN)) {
                                                    com.agclio.ui.run.RunScreen(
                                                        designTarget = { chatViewModel.designTarget() },
                                                        designTargetStillSelected = chatViewModel::designTargetStillSelected,
                                                        onInstallRuntime = installRuntime,
                                                        isVisible = currentViewMode == AppViewMode.RUN,
                                                        onClose = {
                                                            goBack()
                                                        },
                                                        onSendToChat = {
                                                            navigateToRoute(AppRoute.Chat)
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    // Persistent Video Studio Screen (Mounted on first visit; retains active EditPlan & playback state)
                                    var hasEverOpenedVideo by remember { mutableStateOf(false) }
                                    val isVideoVisible = currentViewMode == AppViewMode.VIDEO
                                    if (isVideoVisible && !hasEverOpenedVideo) hasEverOpenedVideo = true
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .placeRouteContent(
                                                visible = isVideoVisible,
                                                preview = previewMode == AppViewMode.VIDEO,
                                                keepMeasured = isBackPreview && backDestination == AppViewMode.VIDEO,
                                                backProgress = backProgress
                                            )
                                            .routeEnterFade(isVideoVisible)
                                    ) {
                                        if (hasEverOpenedVideo) {
                                            com.agclio.ui.designsystem.DsRouteMotionHold(
                                                isMoving = isRouteMotionActive
                                            ) {
                                                CompositionLocalProvider(LocalMaterialPageActive provides (isVideoVisible || previewMode == AppViewMode.VIDEO)) {
                                                    com.agclio.ui.video.VideoStudioScreen(
                                                        isVisible = isVideoVisible,
                                                        onNavigateBack = {
                                                            goBack()
                                                        },
                                                        onAskAiToEdit = { prompt, project ->
                                                            com.agclio.ui.team.TeamDotVideoHandoff.requestEdit(prompt, project)
                                                            navigateToRoute(AppRoute.Chat)
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    // Commands running: the screen stays on, and on other screens a bubble shows them (tap → Run)
                                    com.agclio.ui.run.RunBubbleHost(isRunScreen = currentViewMode == AppViewMode.RUN)

                                    // the built-in video player, full screen (from chat videos, tapped paths and Files)
                                    com.agclio.ui.components.FullscreenVideoHost()

                                    // Unified background controllable browser host & top-level takeover sheet
                                    com.agclio.ui.components.AgentBrowserHostBridge()

                                    // Files shared or opened from other apps: ask what to do (open in the editor, save to a folder)
                                    IncomingShareHost(
                                        context = context,
                                        chatViewModel = chatViewModel,
                                        onOpenInEditor = { item -> openIncomingInEditor(item, chatViewModel) },
                                        onNavigateToRoute = ::navigateToRoute
                                    )

                                    // Floating Video Player Overlay for active background/in-app playback controls
                                    com.agclio.ui.components.FloatingVideoPlayerOverlay()

                                    // Centralized In-App Update Dialog
                                    pendingUpdateInfo?.let { updateInfo ->
                                        com.agclio.ui.updater.AppUpdateDialog(
                                            updateInfo = updateInfo,
                                            onDismiss = { pendingUpdateInfo = null }
                                        )
                                    }
                                }
                                }
                            }
                        }
                    }
                    }
                    }
                }

                val overlay = themeSnapshot
                if (overlay != null) {
                    Image(
                        bitmap = overlay,
                        contentDescription = null,
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = themeSnapshotAlpha.value }
                    )
                }
            }
        }
    }


    override fun onResume() {
        super.onResume()
        instanceRef = java.lang.ref.WeakReference(this)
        if (skipInitialResumeRefresh) {
            skipInitialResumeRefresh = false
            return
        }
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.agclio.data.local.AppStoragePermissionManager.refreshStorageMappings(applicationContext)
        }
        if (!com.agclio.data.service.AgclioService.isRunning) {
            runStartupStep("AgclioService") { com.agclio.data.service.AgclioService.start(this) }
        }
        com.agclio.data.local.LocalServerManager.onAppForegrounded(applicationContext)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("update-handled-token", updateCheckRequests.handledToken)
        outState.putString("update-pending-token", updateCheckRequests.pendingToken)
        outState.putString("dot-pending-room", com.agclio.ui.team.DotMessageNotifications.pendingRoom.value)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!openUpdateIntent(intent) && !openDotRoomIntent(intent) && !openChatRunIntent(intent)) handleIncomingFileIntent(intent)
    }

    private fun openDotRoomIntent(intent: Intent?): Boolean {
        if (intent?.action != ChatRunNotification.OPEN_DOT_ROOM_ACTION) return false
        val room = ChatRunNotification.dotRoomTarget(intent)
        // Consume this navigation only once, including Activity recreation.
        intent.action = null
        intent.data = null
        intent.removeExtra(ChatRunNotification.EXTRA_DOT_ROOM)
        if (room != null) {
            com.agclio.ui.team.DotMessageNotifications.requestOpen(room)
            chatViewModel.requestViewMode("CHAT")
        }
        return true
    }

    private fun openChatRunIntent(intent: Intent?): Boolean {
        if (intent?.action != ChatRunNotification.OPEN_ACTION) return false
        val id = intent.getStringExtra(ChatRunNotification.EXTRA_CONVERSATION).orEmpty()
        if (id.isNotBlank()) {
            chatViewModel.requestViewMode("CHAT")
            lifecycleScope.launch {
                val available = withTimeoutOrNull(8_000L) {
                    chatViewModel.allConversations.first { list -> list.any { it.id == id } }
                }
                if (available != null || chatViewModel.currentConversation.value?.id == id) {
                    if (chatViewModel.currentConversation.value?.id != id) chatViewModel.selectConversation(id)
                }
            }
        }
        return true
    }

    private fun handleIncomingFileIntent(intent: Intent?) {
        val app = application
        com.agclio.data.files.IncomingShare.receive(app, intent) { uri ->
            ChatViewModelHolder.get(app).loadSharedConversationFromUri(app, uri)
        }
    }

}
