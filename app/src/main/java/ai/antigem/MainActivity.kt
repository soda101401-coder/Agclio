package ai.antigem

import ai.antigem.core.resources.R
import ai.antigem.data.local.RuntimeEnvironments
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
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
import androidx.core.view.drawToBitmap
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import ai.antigem.theme.GeminiTheme
import ai.antigem.theme.applyAgclioWindowEdgeToEdge
import ai.antigem.data.agent.ChatRunNotification
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import ai.antigem.ui.chat.ChatScreen
import ai.antigem.ui.chat.ChatViewModel
import ai.antigem.ui.chat.ChatViewModelHolder
import ai.antigem.navigation.AppRoute
import ai.antigem.navigation.rememberAppPredictiveBackProgress
import ai.antigem.navigation.toAppRoute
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
            android.util.Log.i("MainActivity", "[AppStartupTiming] firstPreDrawMs=$firstPreDrawMs")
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
        android.util.Log.i("MainActivity", "[AppStartupTiming] onCreateBeforeSetContentMs=${android.os.SystemClock.elapsedRealtime() - createStartMs}")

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
            LaunchedEffect(themeMode) { ThemeManager.syncSystemNightMode(themeMode) }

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
                        animationSpec = tween(
                            durationMillis = AppMotion.Durations.NORMAL,
                            easing = AppMotion.Easings.Standard
                        )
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
            var showPermissionsDialog by rememberSaveable {
                mutableStateOf(
                    !permissionOnboarding.getBoolean("permission_onboarding_completed", false) &&
                        !ai.antigem.ui.components.PermissionUtils.hasNotificationPermission(context)
                )
            }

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
            var runtimeIntroCompleted by rememberSaveable {
                mutableStateOf(permissionOnboarding.getBoolean("runtime_setup_intro_completed", false))
            }
            fun finishRuntimeIntro() {
                permissionOnboarding.edit().putBoolean("runtime_setup_intro_completed", true).apply()
                runtimeIntroCompleted = true
            }
            LaunchedEffect(isInstalledState, canSetUpLocalRuntime) {
                if (!runtimeIntroCompleted && (isInstalledState || !canSetUpLocalRuntime)) finishRuntimeIntro()
            }

            val showRuntimeIntro = !runtimeIntroCompleted && canSetUpLocalRuntime && !isInstalledState &&
                !RuntimeEnvironments.current(context).isInstalled
            var deferPermissionIntro by rememberSaveable { mutableStateOf(false) }
            LaunchedEffect(isInstalledState, canSetUpLocalRuntime) {
                if (isInstalledState || !canSetUpLocalRuntime) deferPermissionIntro = false
            }
            val showPermissionsNow = showPermissionsDialog && !showRuntimeIntro && !deferPermissionIntro
            // The route fade reveals this canvas. Use the destination's existing palette, not the app background.
            val workspaceSurface = if (showPermissionsNow) null else when (currentViewMode) {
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
                        if (showPermissionsNow) {
                            ai.antigem.ui.components.AppPermissionsDialog(
                                onDismissOrCompleted = {
                                    permissionOnboarding.edit().putBoolean("permission_onboarding_completed", true).apply()
                                    showPermissionsDialog = false
                                }
                            )
                        } else {
                            if (showRuntimeIntro) {
                                ai.antigem.ui.designsystem.DsConfirmDialog(
                                    title = androidx.compose.ui.res.stringResource(R.string.agent_management_first_runtime),
                                    message = androidx.compose.ui.res.stringResource(R.string.agent_management_install_first),
                                    confirmLabel = androidx.compose.ui.res.stringResource(R.string.agclio_chat_connection_runtime_install),
                                    dismissLabel = androidx.compose.ui.res.stringResource(R.string.agent_question_panel_skip),
                                    onConfirm = { deferPermissionIntro = true; finishRuntimeIntro(); appNavigator.openRuntimeSetup() },
                                    onDismiss = ::finishRuntimeIntro,
                                )
                            }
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

private fun copySharedImageForPreview(
    cacheDir: java.io.File,
    name: String,
    openInput: () -> java.io.InputStream?
): java.io.File {
    val dir = java.io.File(cacheDir, "shared_open").apply { mkdirs() }
    val suffix = "." + ai.antigem.data.files.FileKinds.extOf(name)
    val file = java.io.File.createTempFile("image-", suffix, dir)
    var copied = false
    try {
        val size = openInput()?.use { input -> file.outputStream().use { input.copyTo(it) } } ?: 0L
        if (size == 0L) throw java.io.IOException("No image data")
        copied = true
        return file
    } finally {
        if (!copied) file.delete()
    }
}

private suspend fun captureWindowSnapshotAsync(
    window: Window,
    rootView: android.view.View,
): Bitmap? {
    val width = rootView.width
    val height = rootView.height
    if (width <= 0 || height <= 0) return null
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val pixelCopyBitmap = runCatching {
            val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val result = suspendCancellableCoroutine<Int> { cont ->
                val handler = Handler(Looper.getMainLooper())
                PixelCopy.request(
                    window,
                    target,
                    { copyResult ->
                        if (cont.isActive) cont.resume(copyResult)
                    },
                    handler
                )
            }
            if (result == PixelCopy.SUCCESS) {
                target
            } else {
                target.recycle()
                null
            }
        }.getOrNull()
        if (pixelCopyBitmap != null) return pixelCopyBitmap
    }
    return runCatching {
        rootView.drawToBitmap(Bitmap.Config.ARGB_8888)
    }.getOrNull()
}

@Composable
private fun RequestedViewModeEffect(
    chatViewModel: ChatViewModel,
    onNavigate: (AppRoute) -> Unit,
) {
    val requestedMode by chatViewModel.requestedViewMode.collectAsStateWithLifecycle()
    LaunchedEffect(requestedMode) {
        requestedMode?.let { mode ->
            AppViewMode.entries.firstOrNull { it.name == mode }?.let { onNavigate(it.toAppRoute()) }
            chatViewModel.consumeRequestedViewMode()
        }
    }
}

@Composable
private fun ChatCompletionNoticeEffects(
    activity: ComponentActivity,
    chatViewModel: ChatViewModel,
    currentModeProvider: () -> AppViewMode,
    onOpenChatConversation: (String) -> Unit,
) {
    val currentModeState = rememberUpdatedState(currentModeProvider)
    val openChatState = rememberUpdatedState(onOpenChatConversation)
    LaunchedEffect(chatViewModel) {
        ai.antigem.data.agent.ChatCompletionMonitor.events.collect { completion ->
            val (conv, run) = completion
            val owner = completion.owner ?: return@collect
            if (!chatViewModel.canOpenRunOwner(owner)) return@collect
            val viewingSameChat = currentModeState.value() == AppViewMode.CHAT &&
                chatViewModel.currentConversation.value?.let(chatViewModel.activeRunStates.value::owner) == owner
            if (!viewingSameChat) {
                val agentLabel = conv.acpProviderName?.takeIf { it.isNotBlank() }
                    ?: conv.paseoProvider?.takeIf { it.isNotBlank() }
                    ?: when (conv.agent) {
                        ai.antigem.domain.model.AgentKind.CLAUDE -> "Claude Code"
                        ai.antigem.domain.model.AgentKind.CODEX -> "Codex"
                        ai.antigem.domain.model.AgentKind.OPENCODE -> "OpenCode"
                        ai.antigem.domain.model.AgentKind.DSH -> "DSH"
                        ai.antigem.domain.model.AgentKind.AGY -> "AGY"
                    }
                val failed = run.phase != ai.antigem.domain.model.AgentRunPhase.COMPLETED
                val title = activity.getString(
                    if (failed) R.string.agent_live_update_notice_interrupted else R.string.agent_live_update_notice_done,
                    agentLabel
                )
                val convSubtitle = conv.title.trim().ifEmpty { conv.modelId.substringAfterLast(':') }
                ai.antigem.ui.components.AppToastHelper.showNotice(
                    message = title,
                    subtitle = convSubtitle.takeIf { it.isNotBlank() },
                    type = if (failed) ai.antigem.ui.components.ChatToastType.ERROR else ai.antigem.ui.components.ChatToastType.SUCCESS,
                    longDuration = true,
                    actionLabel = activity.getString(if (failed) R.string.agent_live_update_action_details else R.string.agent_live_update_action_open),
                    showAppLogo = true,
                    dedupeKey = "bg_agent_done:${owner.hashCode()}:${run.turnId}",
                    onAction = { if (chatViewModel.canOpenRunOwner(owner)) openChatState.value(conv.id) }
                )
            }
        }
    }

    LaunchedEffect(chatViewModel) {
        val notifiedAttention = mutableSetOf<String>()
        ai.antigem.data.agent.ChatCompletionMonitor.liveRunStates.collect { states ->
            val currentKeys = HashSet<String>()
            states.forEach { (owner, snap) ->
                if (snap.phase.needsAttention && chatViewModel.canOpenRunOwner(owner)) {
                    val key = "${owner.hashCode()}:${snap.phase}"
                    currentKeys += key
                    val viewingSameChat = currentModeState.value() == AppViewMode.CHAT &&
                        chatViewModel.currentConversation.value?.let(chatViewModel.activeRunStates.value::owner) == owner
                    if (!viewingSameChat && notifiedAttention.add(key)) {
                        val agentLabel = snap.displayName.takeIf { it.isNotBlank() } ?: snap.agent.name
                        ai.antigem.ui.components.AppToastHelper.showNotice(
                            message = activity.getString(R.string.agent_live_update_notice_waiting, agentLabel),
                            subtitle = snap.label.takeIf { it.isNotBlank() },
                            type = ai.antigem.ui.components.ChatToastType.INFO,
                            longDuration = true,
                            actionLabel = activity.getString(R.string.agent_live_update_action_review),
                            showAppLogo = true,
                            dedupeKey = "bg_agent_attn:$key",
                            onAction = { if (chatViewModel.canOpenRunOwner(owner)) openChatState.value(snap.conversationId) }
                        )
                    }
                }
            }
            notifiedAttention.retainAll(currentKeys)
        }
    }
}

@Composable
private fun RetainedTerminalRouteHost(
    hasEverOpenedTerminal: Boolean,
    isTerminalVisible: Boolean,
    isPreview: Boolean,
    isBackDestination: Boolean,
    installRuntime: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val keepForNavigation = isTerminalVisible || isPreview ||
        (hasEverOpenedTerminal && isBackDestination)
    val hasHiddenSessions = if (hasEverOpenedTerminal && !keepForNavigation) {
        val sessions = ai.antigem.data.local.LocalTerminalManager.sessions
        remember(sessions) { sessions.map { it.isNotEmpty() }.distinctUntilChanged() }
            .collectAsStateWithLifecycle(initialValue = sessions.value.isNotEmpty()).value
    } else false
    if (keepForNavigation || hasHiddenSessions) {
        CompositionLocalProvider(LocalMaterialPageActive provides (isTerminalVisible || isPreview)) {
            ai.antigem.ui.components.LocalTerminalContent(
                onInstallRuntime = installRuntime,
                isVisible = isTerminalVisible,
                onClose = onClose
            )
        }
    }
}

@Composable
private fun IncomingShareHost(
    context: android.content.Context,
    chatViewModel: ChatViewModel,
    onOpenInEditor: (ai.antigem.data.files.IncomingItem) -> Unit,
    onNavigateToRoute: (AppRoute) -> Unit,
) {
    val incomingFiles by ai.antigem.data.files.IncomingShare.pending.collectAsStateWithLifecycle()
    val shareScope = rememberCoroutineScope()
    incomingFiles?.let { items ->
        ai.antigem.ui.files.IncomingShareDialog(
            items = items,
            onOpenInEditor = onOpenInEditor,
            onPreviewMarkdown = { item -> item.uri?.let { chatViewModel.loadMarkdownFromUri(context, it) } },
            onOpenSavedInIde = { path, name, size ->
                shareScope.launch {
                    when (val r = ai.antigem.data.files.IdeFileLauncher.open(path, name, size)) {
                        is ai.antigem.data.files.IdeFileLauncher.Outcome.Opened -> {
                            onNavigateToRoute(AppRoute.Ide)
                        }
                        is ai.antigem.data.files.IdeFileLauncher.Outcome.Failed ->
                            ai.antigem.ui.components.AppToastHelper.showToast(r.message, ai.antigem.ui.components.ChatToastType.ERROR)
                        is ai.antigem.data.files.IdeFileLauncher.Outcome.NeedsConfirm -> {
                            ai.antigem.data.files.ExplorerNav.open("screen", path.substringBeforeLast('/'))
                            onNavigateToRoute(AppRoute.Files)
                        }
                    }
                }
            },
            onShowInFiles = { folder ->
                ai.antigem.data.files.ExplorerNav.open("screen", folder)
                onNavigateToRoute(AppRoute.Files)
            },
            onDismiss = { ai.antigem.data.files.IncomingShare.clear() }
        )
    }
}
