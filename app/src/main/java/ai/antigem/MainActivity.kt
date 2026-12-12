package ai.antigem

import ai.antigem.core.resources.R
import ai.antigem.data.local.RuntimeEnvironments
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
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
import androidx.lifecycle.lifecycleScope
import androidx.core.view.doOnPreDraw
import kotlinx.coroutines.launch
import ai.antigem.theme.GeminiTheme
import ai.antigem.theme.applyAgclioWindowEdgeToEdge
import ai.antigem.ui.designsystem.DsMaterialHost
import ai.antigem.ui.designsystem.dsMaterialSource
import ai.antigem.data.agent.ChatRunNotification
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import ai.antigem.ui.chat.ChatScreen
import ai.antigem.ui.chat.ChatViewModel
import ai.antigem.ui.chat.ChatViewModelHolder
import ai.antigem.navigation.AppRoute
import ai.antigem.navigation.rememberAppPredictiveBackProgress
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

    private inline fun runStartupStep(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "Non-critical startup step '$name' failed", t)
        }
    }

    private var serviceStartupJob: kotlinx.coroutines.Job? = null
    private var skipInitialResumeRefresh = false

    private fun startLocalServices() {
        // Keep the foreground-service request on the activity lifecycle.
        runStartupStep("AgclioService") { ai.antigem.data.service.AgclioService.start(this) }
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
        instanceRef = java.lang.ref.WeakReference(this)
        skipInitialResumeRefresh = true
        runStartupStep("GlobalContext") { ai.antigem.data.context.GlobalContext.init(this) }
        // Saved prompt commands must be available on a cold start, not only after opening Settings.
        runStartupStep("CustomSlashCommands") { ai.antigem.data.remote.CustomSlashCommands.init(this) }
        runStartupStep("AgentMemory") { ai.antigem.data.memory.AgentMemory.init(this) }

        try {
            android.webkit.WebView.enableSlowWholeDocumentDraw()
        } catch (_: Exception) {
        }

        startLocalServices()
        runStartupStep("IdeDaemonManager") { ai.antigem.data.daemon.IdeDaemonManager.init(this) }
        runStartupStep("LocalTerminalBridge") { ai.antigem.data.local.LocalTerminalBridge.instance.init(this) }
        // ExplorerPrefs initializes on demand in FileExplorer.
        // Temporary-file maintenance does not compete with first-frame or CLI startup I/O.
        window.decorView.doOnPreDraw { view ->
            val firstPreDrawMs = android.os.SystemClock.elapsedRealtime() - createStartMs
            android.util.Log.i("MainActivity", "[AppStartupTiming] firstPreDrawMs=$firstPreDrawMs")
            view.post {
                runStartupStep("ChatCompletionMonitor") { ai.antigem.data.agent.ChatCompletionMonitor.start(application, chatViewModel) }
                runStartupStep("MemorySync") { ai.antigem.data.agent.MemorySync.start(chatViewModel) }
                runStartupStep("UnifiedHistorySync") { ai.antigem.data.agent.UnifiedHistorySync.start(chatViewModel) }
                lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    kotlinx.coroutines.delay(5_000L)
                    runStartupStep("CacheJanitor") { ai.antigem.data.files.CacheJanitor.trimAll(applicationContext) }
                }
            }
        }
        runStartupStep("resetTerminalLauncherOnce") { resetTerminalLauncherOnce() }
        runStartupStep("AndroidLocalBridgeServer") { ai.antigem.data.remote.AndroidLocalBridgeServer.instance.start(this) }
        if (!openChatRunIntent(intent)) handleIncomingFileIntent(intent)
        android.util.Log.i("MainActivity", "[AppStartupTiming] onCreateBeforeSetContentMs=${android.os.SystemClock.elapsedRealtime() - createStartMs}")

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

            fun goBack(): Boolean {
                if (settingsOpen) {
                    closeSettings()
                    return true
                }
                if (activeMode == AppViewMode.CHAT) return false
                activeMode = previousViewMode.takeUnless {
                    it == activeMode
                } ?: AppViewMode.CHAT
                return true
            }

            LaunchedEffect(requestedMode) {
                requestedMode?.let { mode ->
                    AppViewMode.entries.firstOrNull { it.name == mode }?.let { navigateToRoute(it.toAppRoute()) }
                    chatViewModel.consumeRequestedViewMode()
                }
            }

            var pendingUpdateInfo by remember { mutableStateOf<ai.antigem.data.updater.AppUpdateInfo?>(null) }
            val updateManager = remember { ai.antigem.data.updater.AppUpdateManager(this@MainActivity) }

            LaunchedEffect(Unit) {
                if (ai.antigem.data.updater.UpdateCheckWorker.intervalHours(this@MainActivity) > 0) {
                    updateManager.checkForUpdates().onSuccess { info ->
                        pendingUpdateInfo = info
                    }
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

            val isInstalledState by remember(context) { RuntimeEnvironments.observeInstalled(context) }
                .collectAsState(initial = RuntimeEnvironments.current(context).isInstalled)
            var hasSkippedInstaller by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

            var installerPresented by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
            // Let an installer already on screen finish its success flow after readiness becomes true.
            val showFullScreenInstaller = (!isInstalledState || installerPresented) && !hasSkippedInstaller &&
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

            GeminiTheme(
                darkTheme = useDarkTheme,
                terminalSystemBars = currentViewMode == AppViewMode.TERMINAL && !settingsOpen && !showFullScreenInstaller,
                groupedSystemBars = settingsOpen || showFullScreenInstaller || currentViewMode == AppViewMode.RUN
            ) {
                DsMaterialHost {
                ai.antigem.ui.components.AppNotificationHost {
                CompositionLocalProvider(ai.antigem.navigation.LocalAppNavigator provides appNavigator) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (showPermissionsDialog) {
                        ai.antigem.ui.components.AppPermissionsDialog(
                            onDismissOrCompleted = {
                                permissionOnboarding.edit().putBoolean("permission_onboarding_completed", true).apply()
                                showPermissionsDialog = false
                            }
                        )
                    } else if (showFullScreenInstaller) {
                        androidx.compose.runtime.SideEffect { installerPresented = true }
                        BackHandler {
                            installerPresented = false
                            hasSkippedInstaller = true
                        }
                        ai.antigem.ui.settings.FullScreenLocalToolsInstaller(
                            authPreferences = appAuthPrefs,
                            onSkip = {
                                installerPresented = false
                                hasSkippedInstaller = true
                            },
                            onComplete = {
                                installerPresented = false
                                hasSkippedInstaller = true
                                chatViewModel.paseoBackend.startOnAppLaunch()
                                ai.antigem.data.local.LocalServerManager.onLocalEnvironmentReady(context)
                            }
                        )
                    } else {
                        val backProgress = rememberAppPredictiveBackProgress(
                            enabled = currentViewMode != AppViewMode.CHAT && !settingsOpen
                        ) { goBack() }
                        val isBackPreview = backProgress.isPreviewActive
                        val backDestination = previousViewMode.takeIf { it != currentViewMode } ?: AppViewMode.CHAT
                        val previewMode = backDestination.takeIf { isBackPreview }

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
                            chatViewModel.setNativeTerminalOpen(currentViewMode == AppViewMode.TERMINAL)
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
                                        .placeRouteContent(
                                            visible = currentViewMode == AppViewMode.CHAT,
                                            preview = previewMode == AppViewMode.CHAT,
                                            keepMeasured = backDestination == AppViewMode.CHAT,
                                            backProgress = backProgress
                                        )
                                        .dsMaterialSource(currentViewMode == AppViewMode.CHAT)
                                ) {
                                    ChatScreen(
                                        viewModel = chatViewModel,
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

                                // Persistent IDE Screen (Mounted on first visit; retains open tabs, daemon connection & state)
                                var hasEverOpenedIde by remember { mutableStateOf(false) }
                                val isIdeVisible = currentViewMode == AppViewMode.IDE
                                if (isIdeVisible) hasEverOpenedIde = true
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .placeRouteContent(
                                            visible = currentViewMode == AppViewMode.IDE,
                                            preview = previewMode == AppViewMode.IDE,
                                            keepMeasured = backDestination == AppViewMode.IDE,
                                            backProgress = backProgress
                                        )
                                        .dsMaterialSource(currentViewMode == AppViewMode.IDE)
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
                                        )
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
                                            keepMeasured = backDestination == AppViewMode.TERMINAL,
                                            backProgress = backProgress
                                        )
                                        .dsMaterialSource(currentViewMode == AppViewMode.TERMINAL)
                                ) {
                                    if (isTerminalVisible || previewMode == AppViewMode.TERMINAL || (hasEverOpenedTerminal && (terminalSessions.isNotEmpty() || backDestination == AppViewMode.TERMINAL))) {
                                        ai.antigem.ui.components.LocalTerminalContent(
                                            isVisible = isTerminalVisible,
                                            onClose = {
                                                if (activeMode == AppViewMode.TERMINAL) goBack()
                                            }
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
                                        .placeRouteContent(
                                            visible = currentViewMode == AppViewMode.FILES,
                                            preview = previewMode == AppViewMode.FILES,
                                            keepMeasured = backDestination == AppViewMode.FILES,
                                            backProgress = backProgress
                                        )
                                        .dsMaterialSource(currentViewMode == AppViewMode.FILES)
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
                                        .placeRouteContent(
                                            visible = currentViewMode == AppViewMode.RUN,
                                            preview = previewMode == AppViewMode.RUN,
                                            keepMeasured = backDestination == AppViewMode.RUN,
                                            backProgress = backProgress
                                        )
                                        .dsMaterialSource(currentViewMode == AppViewMode.RUN)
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
        val hostStatus = ai.antigem.data.local.LocalServerManager.rustHostStatus.value
        if (hostStatus !is ai.antigem.data.local.LocalServerStatus.Running &&
            hostStatus !is ai.antigem.data.local.LocalServerStatus.Starting) {
            startLocalServices()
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
        val launcher = ai.antigem.data.device.TerminalLauncherManager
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
