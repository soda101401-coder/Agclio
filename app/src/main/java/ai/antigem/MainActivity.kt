package ai.antigem

import ai.antigem.core.resources.R
import ai.antigem.data.local.RuntimeEnvironments
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import ai.antigem.ui.designsystem.LocalMaterialPageActive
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
import ai.antigem.theme.GeminiTheme
import ai.antigem.theme.applyAgclioWindowEdgeToEdge
import ai.antigem.data.agent.ChatRunNotification
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import ai.antigem.ui.chat.ChatScreen
import ai.antigem.ui.chat.ChatViewModel
import ai.antigem.ui.chat.ChatViewModelHolder
import ai.antigem.navigation.AppRoute
import ai.antigem.navigation.rememberAppPredictiveBackProgress
import ai.antigem.navigation.toViewModeOrNull
import ai.antigem.theme.AppMotion
import ai.antigem.theme.ThemeManager
import ai.antigem.theme.rememberReducedMotion
import androidx.compose.runtime.saveable.rememberSaveable
import ai.antigem.ui.ide.IdeScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {

    companion object {
        private var instanceRef: java.lang.ref.WeakReference<MainActivity>? = null

        val currentInstance: MainActivity?
            get() = instanceRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

        fun showToast(message: String) {
            ai.antigem.ui.components.AppToastHelper.showToast(message)
        }
    }

    private val chatViewModel: ChatViewModel by lazy { ChatViewModelHolder.get(application) }
    private val appAuthPrefs: ai.antigem.data.preferences.AuthPreferences by lazy {
        ai.antigem.data.preferences.AuthPreferences.getInstance(applicationContext)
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
        if (!ai.antigem.data.service.AgclioService.isRunning) {
            runStartupStep("AgclioService") { ai.antigem.data.service.AgclioService.start(this) }
        }
        if (serviceStartupJob?.isActive == true) return
        serviceStartupJob = lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runStartupStep("LocalServerManager") {
                ai.antigem.data.local.LocalServerManager.autoStartOnAppLaunch(applicationContext)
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
            runStartupStep("GlobalContext") { ai.antigem.data.context.GlobalContext.init(appCtx) }
            // Saved prompt commands must be available on a cold start, not only after opening Settings.
            runStartupStep("CustomSlashCommands") { ai.antigem.data.remote.CustomSlashCommands.init(appCtx) }
            runStartupStep("AgentMemory") { ai.antigem.data.memory.AgentMemory.init(appCtx) }
            runStartupStep("IdeDaemonManager") { ai.antigem.data.daemon.IdeDaemonManager.init(appCtx) }
            runStartupStep("LocalTerminalBridge") { ai.antigem.data.local.LocalTerminalBridge.instance.init(appCtx) }
            runStartupStep("AndroidLocalBridgeServer") { ai.antigem.data.remote.AndroidLocalBridgeServer.instance.start(appCtx) }
        }
        // ExplorerPrefs initializes on demand in FileExplorer.
        // Temporary-file maintenance does not compete with first-frame or CLI startup I/O.
        window.decorView.doOnPreDraw { view ->
            val firstPreDrawMs = android.os.SystemClock.elapsedRealtime() - createStartMs
            if (BuildConfig.DEBUG) android.util.Log.d("MainActivity", "[AppStartupTiming] firstPreDrawMs=$firstPreDrawMs")
            runCatching { reportFullyDrawn() }
            view.post {
                runStartupStep("ChatCompletionMonitor") { ai.antigem.data.agent.ChatCompletionMonitor.start(application, chatViewModel) }
                runStartupStep("MemorySync") { ai.antigem.data.agent.MemorySync.start(chatViewModel) }
                runStartupStep("UnifiedHistorySync") { ai.antigem.data.agent.UnifiedHistorySync.start(chatViewModel) }
                lifecycleScope.launch(Dispatchers.IO) {
                    delay(5_000L)
                    runStartupStep("CacheJanitor") { ai.antigem.data.files.CacheJanitor.trimAll(applicationContext) }
                }
            }
        }
        // An Activity recreation restores navigation; the original launch intent is not a new request.
        if (savedInstanceState == null && !openChatRunIntent(intent)) handleIncomingFileIntent(intent)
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
            val useDarkTheme = ai.antigem.theme.resolveAppDarkTheme(themeMode)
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

            fun navigateToRoute(route: AppRoute) {
                val target = route.toViewModeOrNull() ?: return
                if (activeMode != target) {
                    previousViewMode = activeMode
                    activeMode = target
                }
            }

            fun goBack(): Boolean {
                if (activeMode == AppViewMode.CHAT) return false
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

            var pendingUpdateInfo by remember { mutableStateOf<ai.antigem.data.updater.AppUpdateInfo?>(null) }
            val updateManager = remember { ai.antigem.data.updater.AppUpdateManager(this@MainActivity) }

            LaunchedEffect(Unit) {
                val update = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    if (ai.antigem.data.updater.UpdateCheckWorker.intervalHours(this@MainActivity) > 0) {
                        updateManager.checkForUpdates()
                    } else null
                }
                update?.onSuccess { info ->
                    pendingUpdateInfo = info
                }
            }

            val context = androidx.compose.ui.platform.LocalContext.current
            val permissionOnboarding = remember { getPreferences(android.content.Context.MODE_PRIVATE) }

            val isInstalledState by chatViewModel.isLocalToolsInstalled
                .collectAsStateWithLifecycle(initialValue = remember(context) { RuntimeEnvironments.current(context).isInstalled })
            val remoteMode by remember { appAuthPrefs.observeRemoteMode() }
                .collectAsStateWithLifecycle(initialValue = ai.antigem.data.preferences.AuthPreferences.currentRemoteMode)
            val currentRuntimeId = RuntimeEnvironments.current(context).id
            var previousRuntimeId by remember { mutableStateOf(currentRuntimeId) }
            var previouslyInstalled by remember { mutableStateOf(isInstalledState) }
            LaunchedEffect(currentRuntimeId, isInstalledState, remoteMode) {
                if (!remoteMode && !previouslyInstalled && isInstalledState && previousRuntimeId == currentRuntimeId) {
                    ai.antigem.data.local.LocalServerManager.onLocalEnvironmentReady(context)
                }
                previousRuntimeId = currentRuntimeId
                previouslyInstalled = isInstalledState
            }

            var openRuntimeSettings by rememberSaveable { mutableStateOf(false) }
            val appNavigator = remember {
                object : ai.antigem.navigation.AppNavigator {
                    override fun navigateTo(route: AppRoute) = navigateToRoute(route)
                    override fun navigateBack(): Boolean = goBack()
                    override fun openRuntimeSetup() {
                        if (!ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint() &&
                            !RuntimeEnvironments.current(context).isInstalled) {
                            openRuntimeSettings = true
                            navigateToRoute(AppRoute.Chat)
                        }
                    }
                }
            }

            val canSetUpLocalRuntime = !remoteMode &&
                !ai.antigem.data.preferences.AuthPreferences.isRemoteEndpoint()
            val installRuntime = if (!isInstalledState && canSetUpLocalRuntime) appNavigator::openRuntimeSetup else null

            DisposableEffect(Unit) {
                ai.antigem.data.local.OnboardingBootstrapCoordinator.onKeepAliveRequested = { ctx ->
                    ai.antigem.data.service.AgclioService.start(ctx)
                }
                onDispose {}
            }
            // Evaluated once at launch so finishing Linux in background during Step 2/3 never kicks the user out mid-flow.
            var showOnboardingNow by rememberSaveable {
                val needsRuntime = !permissionOnboarding.getBoolean("runtime_setup_intro_completed", false) &&
                    canSetUpLocalRuntime && !RuntimeEnvironments.current(context).isInstalled
                val needsPermission = !permissionOnboarding.getBoolean("permission_onboarding_completed", false) &&
                    !ai.antigem.ui.components.PermissionUtils.hasNotificationPermission(context)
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
                    ai.antigem.ui.components.AppNotificationHost {
                    CompositionLocalProvider(ai.antigem.navigation.LocalAppNavigator provides appNavigator) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = workspaceSurface ?: MaterialTheme.colorScheme.background
                    ) {
                        if (showOnboardingNow) {
                            ai.antigem.ui.onboarding.OnboardingFlowScreen(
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

                            val focusCoordinator = remember { ai.antigem.ui.components.AppFocusCoordinator() }
                            val density = androidx.compose.ui.platform.LocalDensity.current
                            val imeInsets = WindowInsets.ime

                            var previousModeForFocus by remember { mutableStateOf(currentViewMode) }

                            LaunchedEffect(currentViewMode, reducedMotion, skipNextRouteFade) {
                                val modeChanged = previousModeForFocus != currentViewMode
                                if (modeChanged && !reducedMotion && !skipNextRouteFade) {
                                    delay(AppMotion.Durations.FAST.toLong())
                                }
                                chatViewModel.setNativeTerminalOpen(currentViewMode == AppViewMode.TERMINAL)
                                ai.antigem.data.run.RunPanel.setVisible(currentViewMode == AppViewMode.RUN)
                                if (modeChanged) {
                                    val isKeyboardOpen = imeInsets.getBottom(density) > 0
                                    focusCoordinator.transition(previousModeForFocus, currentViewMode, isKeyboardOpen)
                                    previousModeForFocus = currentViewMode
                                }
                            }

                            CompositionLocalProvider(
                                ai.antigem.ui.components.LocalAppFocusCoordinator provides focusCoordinator
                            ) {
                                ai.antigem.ui.designsystem.DsFluidPopupOverlayHost(modifier = Modifier.fillMaxSize()) {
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
                                        ai.antigem.ui.designsystem.DsRouteMotionHold(
                                            isMoving = isRouteMotionActive
                                        ) {
                                            ai.antigem.ui.designsystem.DsKeyboardInsetHold(
                                                isActive = isChatVisible,
                                                modifier = Modifier.fillMaxSize(),
                                            ) {
                                                CompositionLocalProvider(LocalMaterialPageActive provides (isChatVisible || previewMode == AppViewMode.CHAT)) {
                                                    ChatScreen(
                                                        viewModel = chatViewModel,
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
                                            ai.antigem.ui.designsystem.DsRouteMotionHold(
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
                                        ai.antigem.ui.designsystem.DsRouteMotionHold(
                                            isMoving = isRouteMotionActive
                                        ) {
                                            RetainedTerminalRouteHost(
                                                hasEverOpenedTerminal = hasEverOpenedTerminal,
                                                isTerminalVisible = isTerminalVisible,
                                                isPreview = previewMode == AppViewMode.TERMINAL,
                                                isBackDestination = backDestination == AppViewMode.TERMINAL,
                                                installRuntime = installRuntime,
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
                                            ai.antigem.ui.designsystem.DsRouteMotionHold(
                                                isMoving = isRouteMotionActive
                                            ) {
                                                CompositionLocalProvider(LocalMaterialPageActive provides (isFilesVisible || previewMode == AppViewMode.FILES)) {
                                                    ai.antigem.ui.files.FileExplorer(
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
                                                            ai.antigem.data.files.IdeFileLauncher.openFolderAsProject(folder)
                                                            chatViewModel.onProjectChanged(folder)
                                                            navigateToRoute(AppRoute.Ide)
                                                        },
                                                        onProjectCreated = { proj ->
                                                            ai.antigem.data.daemon.IdeDaemonManager.setActiveProject(proj)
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
                                        ai.antigem.data.run.RunPanel.openRequests.collect {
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
                                            ai.antigem.ui.designsystem.DsRouteMotionHold(
                                                isMoving = isRouteMotionActive
                                            ) {
                                                CompositionLocalProvider(LocalMaterialPageActive provides (currentViewMode == AppViewMode.RUN || previewMode == AppViewMode.RUN)) {
                                                    ai.antigem.ui.run.RunScreen(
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
                                            ai.antigem.ui.designsystem.DsRouteMotionHold(
                                                isMoving = isRouteMotionActive
                                            ) {
                                                CompositionLocalProvider(LocalMaterialPageActive provides (isVideoVisible || previewMode == AppViewMode.VIDEO)) {
                                                    ai.antigem.ui.video.VideoStudioScreen(
                                                        isVisible = isVideoVisible,
                                                        onNavigateBack = {
                                                            goBack()
                                                        },
                                                        onAskAiToEdit = { prompt ->
                                                            navigateToRoute(AppViewMode.CHAT)
                                                            chatViewModel.sendMessage(prompt)
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    // Commands running: the screen stays on, and on other screens a bubble shows them (tap → Run)
                                    ai.antigem.ui.run.RunBubbleHost(isRunScreen = currentViewMode == AppViewMode.RUN)

                                    // the built-in video player, full screen (from chat videos, tapped paths and Files)
                                    ai.antigem.ui.components.FullscreenVideoHost()

                                    // Files shared or opened from other apps: ask what to do (open in the editor, save to a folder)
                                    IncomingShareHost(
                                        context = context,
                                        chatViewModel = chatViewModel,
                                        onOpenInEditor = { item -> openIncomingInEditor(item) },
                                        onNavigateToRoute = ::navigateToRoute
                                    )

                                    // Floating Video Player Overlay for active background/in-app playback controls
                                    ai.antigem.ui.components.FloatingVideoPlayerOverlay()

                                    // Centralized In-App Update Dialog
                                    pendingUpdateInfo?.let { updateInfo ->
                                        ai.antigem.ui.updater.AppUpdateDialog(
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
            ai.antigem.data.local.AppStoragePermissionManager.refreshStorageMappings(applicationContext)
        }
        if (!ai.antigem.data.service.AgclioService.isRunning) {
            runStartupStep("AgclioService") { ai.antigem.data.service.AgclioService.start(this) }
        }
        ai.antigem.data.local.LocalServerManager.onAppForegrounded(applicationContext)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!openChatRunIntent(intent)) handleIncomingFileIntent(intent)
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
        ai.antigem.data.files.IncomingShare.receive(app, intent) { uri ->
            ChatViewModelHolder.get(app).loadSharedConversationFromUri(app, uri)
        }
    }

    /** "Open in code editor" from the share dialog. */
    private fun openIncomingInEditor(item: ai.antigem.data.files.IncomingItem) {
        val uri = item.uri
        val incomingText = item.text
        when {
            incomingText != null -> {
                ai.antigem.data.daemon.IdeDaemonManager.openOrSelectTab(
                    path = "shared-text:${System.currentTimeMillis()}/${item.name}",
                    name = item.name,
                    content = incomingText,
                    isExternal = true
                )
                chatViewModel.requestViewMode("IDE")
            }
            // the IDE's image viewer reads a file path: keep a private copy for it
            item.kind == ai.antigem.data.files.FileKind.IMAGE && uri != null -> lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                var preview: java.io.File? = null
                var opened = false
                try {
                    val file = copySharedImageForPreview(cacheDir, item.name) { contentResolver.openInputStream(uri) }
                    preview = file
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        ai.antigem.data.daemon.IdeDaemonManager.openOrSelectTab(
                            path = file.absolutePath,
                            name = item.name,
                            content = "",
                            isReadOnly = true,
                            isExternal = true
                        )
                        opened = true
                        chatViewModel.requestViewMode("IDE")
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        ai.antigem.ui.components.AppToastHelper.showToast(
                            getString(R.string.native_could_not_open, item.name),
                            ai.antigem.ui.components.ChatToastType.ERROR
                        )
                    }
                } finally {
                    if (!opened) preview?.delete()
                }
            }
            uri != null -> chatViewModel.openFileInIdeDirectly(this, uri)
        }
    }
}
