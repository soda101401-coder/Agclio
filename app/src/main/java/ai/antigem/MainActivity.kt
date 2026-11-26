package ai.antigem

import ai.antigem.core.resources.R
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import ai.antigem.theme.GeminiTheme
import ai.antigem.data.agent.ChatRunNotification
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import ai.antigem.ui.chat.ChatScreen
import ai.antigem.ui.browser.BrowserScreen
import ai.antigem.ui.chat.ChatViewModel
import ai.antigem.ui.chat.ChatViewModelHolder
import ai.antigem.navigation.AppRoute
import ai.antigem.navigation.toAppRoute
import ai.antigem.navigation.toViewModeOrNull
import ai.antigem.theme.AppMotion
import ai.antigem.theme.LocalReducedMotion
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import ai.antigem.ui.ide.IdeScreen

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
    private var saveFloatingSwitcherPosJob: kotlinx.coroutines.Job? = null

    private inline fun runStartupStep(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "Non-critical startup step '$name' failed", t)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        instanceRef = java.lang.ref.WeakReference(this)
        runStartupStep("GlobalContext") { ai.antigem.data.context.GlobalContext.init(this) }
        runStartupStep("AgentMemory") { ai.antigem.data.memory.AgentMemory.init(this) }
        ai.antigem.data.remote.inspector.NetworkInspectorManager.isEnabled =
            appAuthPrefs.getNetworkInspectorEnabledSync()
        ai.antigem.data.remote.inspector.NetworkInspectorManager.isFloatingBubbleEnabled =
            appAuthPrefs.getFloatingNetworkInspectorEnabledSync()

        try {
            android.webkit.WebView.enableSlowWholeDocumentDraw()
        } catch (_: Exception) {
        }

        if (ai.antigem.ui.components.PermissionUtils.hasNotificationPermission(this)) {
            runStartupStep("AntiGemService") { ai.antigem.data.service.AntiGemService.start(this) }
            runStartupStep("LocalServerManager") { ai.antigem.data.local.LocalServerManager.autoStartOnAppLaunch(this) }
            runStartupStep("PaseoLifecycleCoordinator") { ai.antigem.data.agent.paseo.PaseoLifecycleCoordinator.autoStartOnAppLaunch(this) }
        }
        runStartupStep("IdeDaemonManager") { ai.antigem.data.daemon.IdeDaemonManager.init(this) }
        runStartupStep("LocalTerminalBridge") { ai.antigem.data.local.LocalTerminalBridge.instance.init(this) }
        // NotesRepository & ExplorerPrefs initialize on demand in NotesScreen/NotesMcp and FileExplorer.
        // BrowserSessionManager initializes on demand in BrowserScreen and AndroidLocalBridgeServer.
        // temporary video / attachment / share copies left from earlier runs
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runStartupStep("CacheJanitor") { ai.antigem.data.files.CacheJanitor.trimAll(applicationContext, force = true) }
        }
        runStartupStep("resetTerminalLauncherOnce") { resetTerminalLauncherOnce() }
        runStartupStep("AndroidLocalBridgeServer") { ai.antigem.data.remote.AndroidLocalBridgeServer.instance.start(this) }
        runStartupStep("ChatCompletionMonitor") { ai.antigem.data.agent.ChatCompletionMonitor.start(application, chatViewModel) }
        runStartupStep("MemorySync") { ai.antigem.data.memory.MemorySync.start(chatViewModel) }
        if (!openChatRunIntent(intent)) handleIncomingFileIntent(intent)

        // Register the task-level fallback before Compose registers its screen handlers.
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                moveTaskToBack(true)
            }
        })

        setContent {
            val initialThemeMode = remember { appAuthPrefs.getThemeModeSync() }
            val themeMode by appAuthPrefs.themeMode.collectAsState(initial = initialThemeMode)
            val isSystemDark = ai.antigem.theme.isSystemInDarkThemeRobust()
            val useDarkTheme = when (themeMode) {
                "DARK" -> true
                "LIGHT" -> false
                else -> isSystemDark
            }
            // the startup splash follows the app's own light / dark mode
            LaunchedEffect(themeMode) { ai.antigem.theme.ThemeManager.syncSystemNightMode(themeMode) }

            val requestedMode by chatViewModel.requestedViewMode.collectAsState()
            val initialViewMode = remember {
                when (chatViewModel.requestedViewMode.value) {
                    "IDE" -> AppViewMode.IDE
                    "TERMINAL" -> AppViewMode.TERMINAL
                    "BROWSER" -> AppViewMode.BROWSER
                    "NOTES" -> AppViewMode.NOTES
                    "FILES" -> AppViewMode.FILES
                    "RUN" -> AppViewMode.RUN
                    else -> AppViewMode.CHAT
                }
            }
            var activeMode by rememberSaveable { mutableStateOf(initialViewMode) }
            var previousViewMode by rememberSaveable { mutableStateOf(AppViewMode.CHAT) }
            var settingsOpen by rememberSaveable { mutableStateOf(false) }
            var settingsSection by rememberSaveable { mutableStateOf<String?>(null) }
            var settingsDetail by rememberSaveable { mutableStateOf<String?>(null) }
            val currentViewMode = activeMode

            fun closeSettings() {
                settingsOpen = false
                settingsSection = null
                settingsDetail = null
            }

            fun navigateToRoute(route: AppRoute) {
                if (route is AppRoute.Settings) {
                    navigateToRoute(AppRoute.Chat)
                    settingsSection = route.sectionId
                    settingsDetail = route.detailId
                    settingsOpen = true
                    return
                }
                val target = route.toViewModeOrNull() ?: return
                if (target != AppViewMode.CHAT) closeSettings()
                if (activeMode != target) {
                    previousViewMode = activeMode
                    activeMode = target
                }
            }

            fun goBack(allowBrowser: Boolean = true): Boolean {
                if (settingsOpen) {
                    closeSettings()
                    return true
                }
                if (activeMode == AppViewMode.CHAT) return false
                activeMode = previousViewMode.takeUnless {
                    it == activeMode || (!allowBrowser && it == AppViewMode.BROWSER)
                } ?: AppViewMode.CHAT
                return true
            }

            LaunchedEffect(requestedMode) {
                requestedMode?.let { mode ->
                    AppViewMode.entries.firstOrNull { it.name == mode }?.let { navigateToRoute(it.toAppRoute()) }
                    chatViewModel.consumeRequestedViewMode()
                }
            }

            val initialFloatingPos = remember { appAuthPrefs.getFloatingSwitcherPositionSync() }
            val floatingSwitcherOrientation by appAuthPrefs.floatingSwitcherOrientation.collectAsState(
                initial = remember { appAuthPrefs.getFloatingSwitcherOrientationSync() }
            )
            val floatingSwitcherItems by appAuthPrefs.floatingSwitcherItems.collectAsState(
                initial = remember { appAuthPrefs.getFloatingSwitcherItemsSync() }
            )
            val floatingSwitcherAutoCollapseSec by appAuthPrefs.floatingSwitcherAutoCollapseSec.collectAsState(
                initial = remember { appAuthPrefs.getFloatingSwitcherAutoCollapseSecSync() }
            )
            val floatingSwitcherPosX by appAuthPrefs.floatingSwitcherPosX.collectAsState(initial = initialFloatingPos.first)
            val floatingSwitcherPosY by appAuthPrefs.floatingSwitcherPosY.collectAsState(initial = initialFloatingPos.second)
            var pendingUpdateInfo by remember { mutableStateOf<ai.antigem.data.updater.AppUpdateInfo?>(null) }
            val updateManager = remember { ai.antigem.data.updater.AppUpdateManager(this@MainActivity) }

            LaunchedEffect(Unit) {
                updateManager.checkForUpdates().onSuccess { info ->
                    pendingUpdateInfo = info
                }
            }

            val context = androidx.compose.ui.platform.LocalContext.current
            val view = androidx.compose.ui.platform.LocalView.current
            DisposableEffect(currentViewMode, useDarkTheme) {
                val window = (context as? android.app.Activity)?.window
                if (window != null && !view.isInEditMode) {
                    val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, view)
                    if (currentViewMode == AppViewMode.TERMINAL) {
                        window.statusBarColor = android.graphics.Color.TRANSPARENT
                        window.navigationBarColor = android.graphics.Color.TRANSPARENT
                        insetsController.isAppearanceLightStatusBars = false
                        insetsController.isAppearanceLightNavigationBars = false
                    } else {
                        val bgArgb =
                            if (useDarkTheme) ai.antigem.theme.ClaudeDarkBg.toArgb() else ai.antigem.theme.ClaudeCream.toArgb()
                        // Transparent like Theme.kt: screens draw their own background behind it, and the
                        // sidebar + scrim can extend over it.
                        window.statusBarColor = android.graphics.Color.TRANSPARENT
                        window.navigationBarColor = bgArgb
                        insetsController.isAppearanceLightStatusBars = !useDarkTheme
                        insetsController.isAppearanceLightNavigationBars = !useDarkTheme
                    }
                }
                onDispose {}
            }

            var showPermissionsDialog by remember {
                mutableStateOf(!ai.antigem.ui.components.PermissionUtils.hasNotificationPermission(context))
            }

            var isInstalledState by remember {
                mutableStateOf(
                    ai.antigem.data.local.LocalEnvironmentManager.isInstalled(
                        context
                    )
                )
            }
            var hasSkippedInstaller by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

            // Remote mode runs everything on the server: nothing to install on the phone
            val showFullScreenInstaller = !isInstalledState && !hasSkippedInstaller &&
                !ai.antigem.data.preferences.AuthPreferences.currentRemoteMode

            val appNavigator = remember {
                object : ai.antigem.navigation.AppNavigator {
                    override val settingsRoute: AppRoute.Settings?
                        get() = if (settingsOpen) AppRoute.Settings(settingsSection, settingsDetail) else null

                    override fun dismissSettings() = closeSettings()
                    override fun navigateTo(route: AppRoute) = navigateToRoute(route)
                    override fun navigateBack(): Boolean = goBack()
                }
            }

            GeminiTheme(darkTheme = useDarkTheme) {
                CompositionLocalProvider(ai.antigem.navigation.LocalAppNavigator provides appNavigator) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (showPermissionsDialog) {
                        ai.antigem.ui.components.AppPermissionsDialog(
                            onDismissOrCompleted = {
                                showPermissionsDialog = false
                                ai.antigem.data.service.AntiGemService.start(context)
                                ai.antigem.data.local.LocalServerManager.autoStartOnAppLaunch(context)
                                ai.antigem.data.agent.paseo.PaseoLifecycleCoordinator.autoStartOnAppLaunch(context)
                            }
                        )
                    } else if (showFullScreenInstaller) {
                        BackHandler {
                            hasSkippedInstaller = true
                        }
                        ai.antigem.ui.settings.FullScreenLocalToolsInstaller(
                            authPreferences = appAuthPrefs,
                            onSkip = { hasSkippedInstaller = true },
                            onComplete = {
                                isInstalledState = true
                                hasSkippedInstaller = true
                                // before the first agent choice the server waits (the choice dialog starts it)
                                if (ai.antigem.data.local.LocalServerManager.hasServerScript(context) &&
                                    ai.antigem.data.agent.AgentPreferences.hasChosenSync(context)
                                ) {
                                    ai.antigem.data.local.LocalServerManager.startServer(
                                        context,
                                        forceRestart = false
                                    )
                                    ai.antigem.data.agent.paseo.PaseoLifecycleCoordinator.autoStartOnAppLaunch(context)
                                }
                            }
                        )
                    } else {
                        BackHandler(enabled = currentViewMode != AppViewMode.CHAT && currentViewMode != AppViewMode.BROWSER) {
                            goBack(allowBrowser = false)
                        }

                        val terminalSessions by ai.antigem.data.local.LocalTerminalManager.sessions.collectAsState()
                        var hasEverOpenedTerminal by remember { mutableStateOf(false) }
                        if (currentViewMode == AppViewMode.TERMINAL) {
                            hasEverOpenedTerminal = true
                        }

                        val focusCoordinator = remember { ai.antigem.ui.components.AppFocusCoordinator() }
                        val density = androidx.compose.ui.platform.LocalDensity.current
                        val imeInsets = androidx.compose.foundation.layout.WindowInsets.ime

                        var previousModeForFocus by remember { mutableStateOf(currentViewMode) }

                        LaunchedEffect(currentViewMode) {
                            if (previousModeForFocus != currentViewMode) {
                                val isKeyboardOpen = imeInsets.getBottom(density) > 0
                                focusCoordinator.transition(previousModeForFocus, currentViewMode, isKeyboardOpen)
                                previousModeForFocus = currentViewMode
                            }
                        }

                        CompositionLocalProvider(
                            ai.antigem.ui.components.LocalAppFocusCoordinator provides focusCoordinator
                        ) {
                            Box(modifier = Modifier.fillMaxSize()) {
                                // Persistent Chat Screen (Never destroyed on toggle)
                                val isChatVisible = currentViewMode == AppViewMode.CHAT
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .placeRouteContent(currentViewMode == AppViewMode.CHAT)
                                ) {
                                    ChatScreen(
                                        viewModel = chatViewModel,
                                        isForeground = currentViewMode == AppViewMode.CHAT,
                                        onNavigateToIde = {
                                            navigateToRoute(AppRoute.Ide)
                                        },
                                        onNavigateToTerminal = {
                                            navigateToRoute(AppRoute.Terminal)
                                        },
                                        onNavigateToBrowser = {
                                            navigateToRoute(AppRoute.Browser)
                                        },
                                        onNavigateToNotes = {
                                            navigateToRoute(AppRoute.Notes)
                                        },
                                        onNavigateToFiles = {
                                            navigateToRoute(AppRoute.Files)
                                        }
                                    )
                                }

                                // Persistent IDE Screen (Mounted on first visit; retains open tabs, daemon connection & state)
                                var hasEverOpenedIde by remember { mutableStateOf(false) }
                                val isIdeVisible = currentViewMode == AppViewMode.IDE
                                if (isIdeVisible) hasEverOpenedIde = true
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .placeRouteContent(currentViewMode == AppViewMode.IDE)
                                ) {
                                    if (hasEverOpenedIde) {
                                        IdeScreen(
                                            conversations = chatViewModel.conversations,
                                            onProjectChanged = chatViewModel::onProjectChanged,
                                            isVisible = currentViewMode == AppViewMode.IDE,
                                            onNavigateToChat = {
                                                navigateToRoute(AppRoute.Chat)
                                            },
                                            onExecuteRunCommand = { cmd ->
                                                // Connect with terminal / chat execution
                                            },
                                            onNavigateToTerminal = {
                                                navigateToRoute(AppRoute.Terminal)
                                            },
                                            onNavigateToBrowser = {
                                                navigateToRoute(AppRoute.Browser)
                                            }
                                        )
                                    }
                                }

                                // Persistent Terminal Screen (Retains terminal tmux sessions & state)
                                val isTerminalVisible = currentViewMode == AppViewMode.TERMINAL
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .placeRouteContent(currentViewMode == AppViewMode.TERMINAL)
                                ) {
                                    if (isTerminalVisible || (hasEverOpenedTerminal && terminalSessions.isNotEmpty())) {
                                        ai.antigem.ui.components.LocalTerminalContent(
                                            isVisible = isTerminalVisible,
                                            onClose = {
                                                if (activeMode == AppViewMode.TERMINAL) goBack()
                                            }
                                        )
                                    }
                                }

                                // Persistent Web Preview Browser Screen (Mounted on first visit; retains open tabs & WebViews)
                                var hasEverOpenedBrowser by remember { mutableStateOf(false) }
                                val isBrowserVisible = currentViewMode == AppViewMode.BROWSER
                                if (isBrowserVisible) hasEverOpenedBrowser = true
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .placeRouteContent(currentViewMode == AppViewMode.BROWSER)
                                ) {
                                    if (hasEverOpenedBrowser) {
                                        BrowserScreen(
                                            isVisible = currentViewMode == AppViewMode.BROWSER,
                                            onClose = {
                                                goBack()
                                            }
                                        )
                                    }
                                }

                                val notesState = rememberSaveableStateHolder()
                                val pageTransition = AppMotion.Transitions.pageSwitch(LocalReducedMotion.current)
                                AnimatedVisibility(
                                    visible = currentViewMode == AppViewMode.NOTES,
                                    modifier = Modifier.fillMaxSize(),
                                    enter = pageTransition.targetContentEnter,
                                    exit = pageTransition.initialContentExit
                                ) {
                                    notesState.SaveableStateProvider(AppRoute.Notes.toString()) {
                                        ai.antigem.ui.notes.NotesScreen(
                                            isVisible = currentViewMode == AppViewMode.NOTES,
                                            onClose = { goBack() }
                                        )
                                    }
                                }

                                // Persistent Files Screen (file explorer: folder, history and clipboard survive switching away)
                                var hasEverOpenedFiles by remember { mutableStateOf(false) }
                                val isFilesVisible = currentViewMode == AppViewMode.FILES
                                if (isFilesVisible) hasEverOpenedFiles = true
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .placeRouteContent(currentViewMode == AppViewMode.FILES)
                                ) {
                                    if (hasEverOpenedFiles) {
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

                                // Persistent Run Screen (a folder's commands and their live output; runs keep going on other screens)
                                var hasEverOpenedRun by remember { mutableStateOf(false) }
                                if (currentViewMode == AppViewMode.RUN) hasEverOpenedRun = true
                                LaunchedEffect(currentViewMode) {
                                    ai.antigem.data.run.RunPanel.setVisible(currentViewMode == AppViewMode.RUN)
                                }
                                // the chat header's Run icon, the IDE's "Open Run panel" and the bubble ask for it
                                LaunchedEffect(Unit) {
                                    ai.antigem.data.run.RunPanel.openRequests.collect {
                                        navigateToRoute(AppRoute.Run)
                                    }
                                }
                                val isRunVisible = currentViewMode == AppViewMode.RUN
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .placeRouteContent(currentViewMode == AppViewMode.RUN)
                                ) {
                                    if (hasEverOpenedRun) {
                                        ai.antigem.ui.run.RunScreen(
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

                                // Floating App Switcher Across Whole App (always on; renders on top of Chat, IDE, Terminal, Browser)
                                // Its Terminal needs a shell: SSH, server mode, or the local Linux tools (turned on here when
                                // installed but off); without any, it offers to install the Linux tools instead.
                                val switcherUseSsh by appAuthPrefs.useSshTerminal.collectAsState(initial = false)
                                val switcherToolsInstalled by appAuthPrefs.isLocalToolsInstalled.collectAsState(initial = false)
                                val switcherToolsEnabled by appAuthPrefs.isLocalToolsEnabled.collectAsState(initial = false)
                                var showSwitcherToolsInstall by remember { mutableStateOf(false) }
                                val openTerminalFromSwitcher: () -> Unit = {
                                    val ready = switcherUseSsh ||
                                        ai.antigem.data.preferences.AuthPreferences.currentRemoteMode ||
                                        (switcherToolsInstalled && switcherToolsEnabled)
                                    when {
                                        ready -> {
                                            navigateToRoute(AppRoute.Terminal)
                                        }
                                        switcherToolsInstalled -> {
                                            chatViewModel.setLocalToolsEnabled(true)
                                            navigateToRoute(AppRoute.Terminal)
                                        }
                                        else -> showSwitcherToolsInstall = true
                                    }
                                }
                                // Double-tap "back" target: the screen shown just before the current one, however we
                                // got here (switcher, close buttons, other in-app navigation). Tracked separately from
                                // previousViewMode because the close handlers don't update that.
                                var switcherBackTarget by remember { mutableStateOf<AppViewMode?>(null) }
                                var switcherLastSeenMode by remember { mutableStateOf(currentViewMode) }
                                LaunchedEffect(currentViewMode) {
                                    if (currentViewMode != switcherLastSeenMode) {
                                        switcherBackTarget = switcherLastSeenMode
                                        switcherLastSeenMode = currentViewMode
                                    }
                                }
                                ai.antigem.ui.components.FloatingSwitcherWidget(
                                    currentViewMode = currentViewMode,
                                    orientation = floatingSwitcherOrientation,
                                    items = floatingSwitcherItems,
                                    autoCollapseTimeoutSec = floatingSwitcherAutoCollapseSec,
                                    savedPosXRatio = floatingSwitcherPosX,
                                    savedPosYRatio = floatingSwitcherPosY,
                                    onNavigateToChat = {
                                        navigateToRoute(AppRoute.Chat)
                                    },
                                    onNavigateToIde = {
                                        navigateToRoute(AppRoute.Ide)
                                    },
                                    onNavigateToBrowser = {
                                        navigateToRoute(AppRoute.Browser)
                                    },
                                    onNavigateToTerminal = openTerminalFromSwitcher,
                                    onNavigateToNotes = {
                                        navigateToRoute(AppRoute.Notes)
                                    },
                                    onNavigateToFiles = {
                                        navigateToRoute(AppRoute.Files)
                                    },
                                    onNavigateToRun = {
                                        navigateToRoute(AppRoute.Run)
                                    },
                                    onNavigateBack = {
                                        val target = switcherBackTarget
                                        when {
                                            target == null || target == currentViewMode -> Unit
                                            target == AppViewMode.TERMINAL -> openTerminalFromSwitcher()
                                            else -> {
                                                navigateToRoute(target.toAppRoute())
                                            }
                                        }
                                    },
                                    onPositionSaved = { x, y ->
                                        saveFloatingSwitcherPosJob?.cancel()
                                        saveFloatingSwitcherPosJob = lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                            kotlinx.coroutines.delay(250)
                                            appAuthPrefs.saveFloatingSwitcherPosition(x, y)
                                        }
                                    },
                                    onOrientationChange = { orientation ->
                                        lifecycleScope.launch {
                                            appAuthPrefs.saveFloatingSwitcherOrientation(orientation)
                                        }
                                    }
                                )
                                if (showSwitcherToolsInstall) {
                                    ai.antigem.ui.settings.LocalToolsInstallDialog(
                                        authPreferences = appAuthPrefs,
                                        onOpenTerminal = {
                                            showSwitcherToolsInstall = false
                                            navigateToRoute(AppRoute.Terminal)
                                        },
                                        onDismiss = { showSwitcherToolsInstall = false }
                                    )
                                }

                                // Commands running: the screen stays on, and on other screens a bubble shows them (tap → Run)
                                ai.antigem.ui.run.RunBubbleHost(isRunScreen = currentViewMode == AppViewMode.RUN)

                                // the built-in video player, full screen (from chat videos, tapped paths and Files)
                                ai.antigem.ui.components.FullscreenVideoHost()

                                // Files shared or opened from other apps: ask what to do (open in the editor, save to a folder)
                                val incomingFiles by ai.antigem.data.files.IncomingShare.pending.collectAsState()
                                val shareScope = rememberCoroutineScope()
                                incomingFiles?.let { items ->
                                    ai.antigem.ui.files.IncomingShareDialog(
                                        items = items,
                                        onOpenInEditor = { item -> openIncomingInEditor(item) },
                                        onPreviewMarkdown = { item -> item.uri?.let { chatViewModel.loadMarkdownFromUri(context, it) } },
                                        onOpenSavedInIde = { path, name, size ->
                                            shareScope.launch {
                                                when (val r = ai.antigem.data.files.IdeFileLauncher.open(path, name, size)) {
                                                    is ai.antigem.data.files.IdeFileLauncher.Outcome.Opened -> {
                                                        navigateToRoute(AppRoute.Ide)
                                                    }
                                                    is ai.antigem.data.files.IdeFileLauncher.Outcome.Failed ->
                                                        ai.antigem.ui.components.AppToastHelper.showToast(r.message, ai.antigem.ui.components.ChatToastType.ERROR)
                                                    is ai.antigem.data.files.IdeFileLauncher.Outcome.NeedsConfirm -> {
                                                        ai.antigem.data.files.ExplorerNav.open("screen", path.substringBeforeLast('/'))
                                                        navigateToRoute(AppRoute.Files)
                                                    }
                                                }
                                            }
                                        },
                                        onShowInFiles = { folder ->
                                            ai.antigem.data.files.ExplorerNav.open("screen", folder)
                                            navigateToRoute(AppRoute.Files)
                                        },
                                        onDismiss = { ai.antigem.data.files.IncomingShare.clear() }
                                    )
                                }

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


    override fun onResume() {
        super.onResume()
        instanceRef = java.lang.ref.WeakReference(this)
        if (ai.antigem.ui.components.PermissionUtils.hasNotificationPermission(this)) {
            ai.antigem.data.service.AntiGemService.start(this)
            ai.antigem.data.local.LocalServerManager.autoStartOnAppLaunch(this)
            ai.antigem.data.agent.paseo.PaseoLifecycleCoordinator.autoStartOnAppLaunch(this)
        }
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

    /**
     * One time after the update that made the separate terminal icon opt-in: if the icon is on (most users only got it by
     * confirming the old first-launch dialog, which had it preselected), switch it off and show that dialog again with
     * "hidden" preselected, so people who really use it can turn it back on with one tap.
     */
    private fun resetTerminalLauncherOnce() {
        val prefs = appAuthPrefs
        if (!prefs.takeTerminalLauncherResetSync()) return
        val launcher = ai.antigem.data.preferences.TerminalLauncherManager
        if (!launcher.isLauncherEnabled(this)) return
        launcher.applyLauncherSetting(this, enabled = false, style = launcher.getLauncherStyle(this))
        lifecycleScope.launch {
            prefs.setTerminalLauncherEnabled(false)
            prefs.setHasSeenTerminalLauncherOnboarding(false)
        }
    }

    /**
     * Files opened with or shared to AntiGem. Shared conversations (.antigem) import directly; everything else (one file,
     * many files, or plain text / code) asks first: open in the code editor, preview, or save to a folder.
     */
    private fun handleIncomingFileIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val share = ai.antigem.data.files.IncomingShare
        // links (OAuth callbacks, web pages) are not files
        val uris = share.urisOf(intent).filter { it.scheme == "content" || it.scheme == "file" }
        if (uris.isEmpty()) {
            if (action == Intent.ACTION_SEND) {
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                if (!text.isNullOrBlank()) share.offer(listOf(share.textItem(text, intent.getStringExtra(Intent.EXTRA_SUBJECT))))
            }
            return
        }
        val items = uris.map { share.describe(this, it, intent.type) }
        if (items.size == 1) {
            val item = items.first()
            val lower = item.name.lowercase()
            if (lower.endsWith(".antigem")) {
                chatViewModel.loadSharedConversationFromUri(this, item.uri!!)
                return
            }
            // a mini app package opened with / shared to "AntiGem" instead of "Mini app installer": install it
            if (lower.endsWith(".agapp") || intent.type == ai.antigem.data.miniapps.MiniAppSigning.MIME) {
                startActivity(Intent(this, ai.antigem.ui.miniapps.MiniAppInstallActivity::class.java).setAction(Intent.ACTION_VIEW)
                    .setDataAndType(item.uri, ai.antigem.data.miniapps.MiniAppSigning.MIME).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                return
            }
            // exported trajectories can arrive without the .antigem name: peek at the header
            val kind = item.kind
            if (kind == ai.antigem.data.files.FileKind.DATA || kind == ai.antigem.data.files.FileKind.TEXT ||
                kind == ai.antigem.data.files.FileKind.BINARY
            ) {
                val header = try {
                    contentResolver.openInputStream(item.uri!!)?.bufferedReader(Charsets.UTF_8)?.use {
                        val chars = CharArray(150)
                        val read = it.read(chars, 0, 150)
                        if (read > 0) String(chars, 0, read) else ""
                    } ?: ""
                } catch (_: Exception) {
                    ""
                }
                if (header.contains("\"antigem_trajectory\"")) {
                    chatViewModel.loadSharedConversationFromUri(this, item.uri!!)
                    return
                }
            }
        }
        share.offer(items)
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
                try {
                    val dir = java.io.File(cacheDir, "shared_open").apply { mkdirs() }
                    val dest = java.io.File(dir, item.name)
                    contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it) } }
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        ai.antigem.data.daemon.IdeDaemonManager.openOrSelectTab(dest.absolutePath, item.name, "")
                        chatViewModel.requestViewMode("IDE")
                    }
                } catch (e: Exception) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        ai.antigem.ui.components.AppToastHelper.showToast(
                            getString(R.string.native_could_not_open, item.name),
                            ai.antigem.ui.components.ChatToastType.ERROR
                        )
                    }
                }
            }
            uri != null -> chatViewModel.openFileInIdeDirectly(this, uri)
        }
    }
}
