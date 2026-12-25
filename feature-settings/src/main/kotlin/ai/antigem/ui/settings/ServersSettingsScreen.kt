package ai.antigem.ui.settings

import ai.antigem.core.resources.R
import androidx.compose.ui.platform.LocalResources
import ai.antigem.data.local.AppStoragePermissionManager
import ai.antigem.data.local.LinuxEnvironmentManager
import ai.antigem.data.local.LinuxTerminalRuntime
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.LocalServerStatus
import ai.antigem.data.local.RuntimeEnvironmentHealth
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.preferences.AppBuildConfig
import ai.antigem.data.remote.RemoteServerManager
import ai.antigem.data.ssh.SshSessionFactory
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.ui.components.LinuxDistroBrandLogo
import ai.antigem.ui.components.rememberStoragePermission
import ai.antigem.ui.designsystem.DsButton
import ai.antigem.ui.designsystem.DsHintBanner
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsSettingsSubPage
import ai.antigem.ui.designsystem.DsGroupedCard
import ai.antigem.ui.designsystem.DsHairlineDivider
import ai.antigem.ui.designsystem.DsInsetDivider
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsStatusTone
import ai.antigem.ui.designsystem.DsTopBarExpandButton
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ai.antigem.ui.designsystem.rememberRouteMotionSettled
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
internal fun ServersSubScreen(
    currentHubUrl: String,
    currentBridgeUrl: String,
    isServerOnline: Boolean,
    isBridgeOnline: Boolean = false,
    cardBg: Color,
    cardBorder: BorderStroke?,
    onSaveServerUrls: suspend (String, String) -> Unit,
    onOpenLocalTerminal: () -> Unit = {},
    backRequest: Int = 0,
    onNavigateBack: () -> Unit = {},
    onContinueToAgents: (() -> Unit)? = null,
) {
    val resources = LocalResources.current
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val authPrefs = remember(context) { AuthPreferences.getInstance(context) }

    val initSecurityToken = remember { authPrefs.getSecurityTokenSync() }
    var securityToken by remember { mutableStateOf(initSecurityToken) }

    var remote by remember { mutableStateOf(AuthPreferences.currentRemoteMode) }
    var tunnel by remember { mutableStateOf(AuthPreferences.currentRemoteMode && AuthPreferences.currentRemoteTunnel) }
    val savedEnvironment by authPrefs.observeEnvironmentType().collectAsStateWithLifecycle(initialValue = authPrefs.getEnvironmentTypeSync())
    var phoneLinux by remember { mutableStateOf(RuntimeEnvironments.independentDistro(authPrefs.getEnvironmentTypeSync())) }
    var hubText by remember { mutableStateOf(currentHubUrl.ifBlank { AuthPreferences.DEFAULT_HUB_URL }) }
    var bridgeText by remember { mutableStateOf(currentBridgeUrl.ifBlank { AuthPreferences.DEFAULT_BRIDGE_HTTP_URL }) }

    fun custom(value: String, default: String) = value.trim().takeIf { it != default.trim() }.orEmpty()
    var agyBinPath by remember { mutableStateOf(custom(authPrefs.getAgyBinaryPathSync(), authPrefs.getDefaultAgyBinaryPath())) }
    var claudeBinPath by remember { mutableStateOf(custom(authPrefs.getClaudeBinaryPathSync(), authPrefs.getDefaultClaudeBinaryPath())) }
    var openCodeBinPath by remember { mutableStateOf(custom(authPrefs.getOpenCodeBinaryPathSync(), authPrefs.getDefaultOpenCodeBinaryPath())) }
    var codexBinPath by remember { mutableStateOf(custom(authPrefs.getCodexBinaryPathSync(), authPrefs.getDefaultCodexBinaryPath())) }

    var sshHost by remember { mutableStateOf("") }
    var sshPort by remember { mutableStateOf("22") }
    var sshUser by remember { mutableStateOf("") }
    var sshPass by remember { mutableStateOf("") }
    var sshKey by remember { mutableStateOf(AuthPreferences.currentSshPrivateKey) }
    var sshPassphrase by remember { mutableStateOf(AuthPreferences.currentSshKeyPassphrase) }

    fun storedBridgeBin() = custom(authPrefs.getRemoteBridgeBinSync(), RemoteServerManager.defaultBridgeBin(authPrefs.getRemoteInstallDirSync()))
    fun storedAgyBin() = custom(authPrefs.getRemoteAgyBinSync(), RemoteServerManager.DEFAULT_AGY_BIN)
    fun storedClaudeBin() = custom(authPrefs.getRemoteClaudeBinSync(), RemoteServerManager.DEFAULT_CLAUDE_BIN)
    fun storedOpenCodeBin() = custom(authPrefs.getRemoteOpenCodeBinSync(), RemoteServerManager.DEFAULT_OPENCODE_BIN)
    fun storedCodexBin() = custom(authPrefs.getRemoteCodexBinSync(), RemoteServerManager.DEFAULT_CODEX_BIN)
    var remoteBridgeBin by remember { mutableStateOf(storedBridgeBin()) }
    var remoteAgyBin by remember { mutableStateOf(storedAgyBin()) }
    var remoteClaudeBin by remember { mutableStateOf(storedClaudeBin()) }
    var remoteOpenCodeBin by remember { mutableStateOf(storedOpenCodeBin()) }
    var remoteCodexBin by remember { mutableStateOf(storedCodexBin()) }
    var remoteInstallDir by remember { mutableStateOf(authPrefs.getRemoteInstallDirSync()) }
    val (initListenBridge, initListenHub, initListenBind) = remember { authPrefs.getRemoteListenSync() }
    var listenBridge by remember { mutableStateOf(initListenBridge) }
    var listenHub by remember { mutableStateOf(initListenHub) }
    var listenBind by remember { mutableStateOf(initListenBind) }
    var runtimePage by remember { mutableStateOf<RuntimePage?>(null) }

    val (initEdgeName, initEdgeValue) = remember { authPrefs.getEdgeHeaderSync() }
    var edgeName by remember { mutableStateOf(initEdgeName) }
    var edgeValue by remember { mutableStateOf(initEdgeValue) }
    fun edgeOrNull(): Pair<String, String>? =
        if (remote && !tunnel && edgeName.trim().isNotEmpty() && edgeValue.trim().isNotEmpty()) edgeName.trim() to edgeValue.trim() else null

    var hubTestStatus by remember { mutableStateOf<Pair<Boolean?, String>?>(null) }
    var isTestingHub by remember { mutableStateOf(false) }
    var bridgeTestStatus by remember { mutableStateOf<Pair<Boolean?, String>?>(null) }
    var isTestingBridge by remember { mutableStateOf(false) }
    var sshTestStatus by remember { mutableStateOf<Pair<Boolean?, String>?>(null) }
    var isTestingSsh by remember { mutableStateOf(false) }
    LaunchedEffect(remote, tunnel, edgeName, edgeValue) {
        hubTestStatus = null
        bridgeTestStatus = null
    }
    LaunchedEffect(securityToken) { bridgeTestStatus = null }
    var saveFeedback by remember { mutableStateOf<String?>(null) }
    var saveIsError by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var showRestartDialog by remember { mutableStateOf(false) }
    var showUnsavedDialog by remember { mutableStateOf(false) }
    var showServerLog by remember { mutableStateOf(false) }
    var showProfileMenu by remember { mutableStateOf(false) }
    var showSaveProfile by remember { mutableStateOf(false) }
    var profileName by remember { mutableStateOf("") }
    var profileWithSecrets by remember { mutableStateOf(false) }
    var profileToDelete by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var profileToUpdate by remember { mutableStateOf<JSONObject?>(null) }
    var loadedProfile by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var profileTick by remember { mutableIntStateOf(0) }

    fun snapshot() = listOf(
        remote, tunnel, phoneLinux?.container, hubText.trim(), bridgeText.trim(), agyBinPath.trim(), claudeBinPath.trim(), openCodeBinPath.trim(), codexBinPath.trim(),
        securityToken.trim(), sshHost.trim(), sshPort.trim(), sshUser.trim(), sshPass, sshKey.trim(), sshPassphrase,
        remoteBridgeBin.trim(), remoteAgyBin.trim(), remoteClaudeBin.trim(), remoteOpenCodeBin.trim(), remoteCodexBin.trim(), remoteInstallDir.trim(),
        listenBridge.trim(), listenHub.trim(), listenBind.trim(), edgeName.trim(), edgeValue.trim()
    ).joinToString("\u0001")

    fun profileJson(forRemote: Boolean, withSecrets: Boolean): JSONObject = JSONObject().apply {
        put("hub", hubText.trim()); put("bridge", bridgeText.trim())
        if (forRemote) {
            put("tunnel", tunnel)
            put("sshHost", sshHost.trim()); put("sshPort", sshPort.trim()); put("sshUser", sshUser.trim())
            put("edgeName", edgeName.trim())
            if (withSecrets) { put("sshPass", sshPass); put("sshKey", sshKey.trim()); put("sshPassphrase", sshPassphrase); put("edgeValue", edgeValue.trim()) }
            put("bridgeBin", remoteBridgeBin.trim()); put("agyBin", remoteAgyBin.trim()); put("claudeBin", remoteClaudeBin.trim())
            put("openCodeBin", remoteOpenCodeBin.trim())
            put("codexBin", remoteCodexBin.trim())
            put("installDir", remoteInstallDir.trim())
            put("listenBridge", listenBridge.trim()); put("listenHub", listenHub.trim()); put("listenBind", listenBind.trim())
        } else {
            put("phoneLinux", phoneLinux?.let(RuntimeEnvironments::independentSelection))
            put("agyBin", agyBinPath.trim()); put("claudeBin", claudeBinPath.trim())
            put("openCodeBin", openCodeBinPath.trim())
            put("codexBin", codexBinPath.trim())
        }
    }

    fun applyProfile(forRemote: Boolean, o: JSONObject) {
        hubText = o.optString("hub", hubText); bridgeText = o.optString("bridge", bridgeText)
        tunnel = forRemote && o.optBoolean("tunnel", false)
        if (forRemote) {
            sshHost = o.optString("sshHost"); sshPort = o.optString("sshPort", "22").ifBlank { "22" }
            sshUser = o.optString("sshUser")
            if (o.has("sshPass")) { sshPass = o.optString("sshPass"); sshKey = o.optString("sshKey"); sshPassphrase = o.optString("sshPassphrase") }
            edgeName = o.optString("edgeName").ifBlank { AuthPreferences.DEFAULT_EDGE_HEADER_NAME }
            if (o.has("edgeValue")) edgeValue = o.optString("edgeValue")
            remoteInstallDir = o.optString("installDir").ifBlank { ".antigem" }
            remoteBridgeBin = custom(o.optString("bridgeBin"), RemoteServerManager.defaultBridgeBin(remoteInstallDir))
            remoteAgyBin = custom(o.optString("agyBin"), RemoteServerManager.DEFAULT_AGY_BIN)
            remoteClaudeBin = custom(o.optString("claudeBin"), RemoteServerManager.DEFAULT_CLAUDE_BIN)
            remoteOpenCodeBin = custom(o.optString("openCodeBin"), RemoteServerManager.DEFAULT_OPENCODE_BIN)
            remoteCodexBin = custom(o.optString("codexBin"), RemoteServerManager.DEFAULT_CODEX_BIN)
            listenBridge = o.optString("listenBridge"); listenHub = o.optString("listenHub"); listenBind = o.optString("listenBind")
        } else {
            phoneLinux = RuntimeEnvironments.independentDistro(o.optString("phoneLinux"))
            agyBinPath = custom(o.optString("agyBin", agyBinPath), authPrefs.getDefaultAgyBinaryPath())
            claudeBinPath = custom(o.optString("claudeBin", claudeBinPath), authPrefs.getDefaultClaudeBinaryPath())
            openCodeBinPath = custom(o.optString("openCodeBin", openCodeBinPath), authPrefs.getDefaultOpenCodeBinaryPath())
            codexBinPath = custom(o.optString("codexBin", codexBinPath), authPrefs.getDefaultCodexBinaryPath())
        }
    }

    fun selectMode(r: Boolean, t: Boolean) {
        if (r == remote && t == tunnel) return
        saveFeedback = null; hubTestStatus = null; bridgeTestStatus = null
        val bridgeLoopback = AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort).orEmpty()))
        val hubLoopback = AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort).orEmpty()))
        when {
            !r -> { hubText = AuthPreferences.DEFAULT_HUB_URL; bridgeText = AuthPreferences.DEFAULT_BRIDGE_HTTP_URL }
            t -> {
                if (!bridgeLoopback) bridgeText = AuthPreferences.DEFAULT_BRIDGE_HTTP_URL
                if (!hubLoopback) hubText = AuthPreferences.DEFAULT_HUB_URL
            }
            bridgeLoopback -> { hubText = ""; bridgeText = "" }
        }
        remote = r; tunnel = r && t
    }

    fun selectPhone() {
        val wasRemote = remote
        selectMode(false, false)
        val h = hubText.trim().trimEnd('/')
        val b = bridgeText.trim().trimEnd('/')
        if (wasRemote || h.isEmpty()) hubText = AuthPreferences.DEFAULT_HUB_URL
        if (wasRemote || b.isEmpty()) bridgeText = AuthPreferences.DEFAULT_BRIDGE_HTTP_URL
    }

    var savedSnapshot by remember { mutableStateOf<String?>(null) }
    val routeSettled by rememberRouteMotionSettled()
    LaunchedEffect(routeSettled) {
        if (!routeSettled) return@LaunchedEffect
        val bridgeHost = AuthPreferences.hostOf(currentBridgeUrl)
        val ssh = authPrefs.sshSettings.first()
        sshHost = if (AuthPreferences.currentRemoteMode && AuthPreferences.isLoopbackHost(ssh.host) && bridgeHost.isNotBlank() && !AuthPreferences.isLoopbackHost(bridgeHost)) bridgeHost
        else if (AuthPreferences.currentRemoteMode) ssh.host else ""
        sshPort = (if (AuthPreferences.currentRemoteMode) ssh.port else 22).toString()
        sshUser = if (AuthPreferences.currentRemoteMode) ssh.user else ""
        sshPass = if (AuthPreferences.currentRemoteMode) ssh.password else ""
        savedSnapshot = snapshot()
    }
    val hasUnsavedChanges = savedSnapshot != null && snapshot() != savedSnapshot

    fun requestLeave() {
        if (!applying) {
            if (hasUnsavedChanges) showUnsavedDialog = true else onNavigateBack()
        }
    }
    var handledBackRequest by remember { mutableIntStateOf(backRequest) }
    LaunchedEffect(backRequest) {
        if (backRequest != handledBackRequest) {
            handledBackRequest = backRequest
            requestLeave()
        }
    }
    androidx.activity.compose.BackHandler(enabled = (hasUnsavedChanges || applying) && runtimePage == null) { requestLeave() }

    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull().orEmpty()
            if (SshSessionFactory.looksLikePrivateKey(text)) {
                sshKey = text.trim()
                saveFeedback = null
            } else {
                AppToastHelper.showToast(context.getString(R.string.settings_invalid_key), ChatToastType.ERROR, longDuration = true)
            }
        }
    }

    if (showUnsavedDialog) {
        ServersUnsavedDialog(
            onConfirm = {
                showUnsavedDialog = false
                onNavigateBack()
            },
            onDismiss = { showUnsavedDialog = false }
        )
    }

    if (showRestartDialog) {
        ServersRestartDialog(
            remote = remote,
            onDismiss = { showRestartDialog = false }
        )
    }

    if (showProfileMenu) {
        ServersProfileMenuSubPage(
            authPrefs = authPrefs,
            profileTick = profileTick,
            remote = remote,
            cardBg = cardBg,
            onBack = { showProfileMenu = false },
            onUpdateProfile = { profileToUpdate = it },
            onDeleteProfile = { profileToDelete = it },
            onSelectProfile = { r, o ->
                remote = r
                applyProfile(r, o)
                loadedProfile = r to o.optString("name")
                showProfileMenu = false
                saveFeedback = resources.getString(R.string.agclio_server_form_profile_loaded, o.optString("name"))
                saveIsError = false
            }
        )
    }

    if (showSaveProfile) {
        ServersSaveProfileDialog(
            authPrefs = authPrefs,
            remote = remote,
            profileName = profileName,
            onProfileNameChange = { profileName = it },
            profileWithSecrets = profileWithSecrets,
            onProfileWithSecretsChange = { profileWithSecrets = it },
            onConfirm = {
                authPrefs.saveProfile(remote, profileName.trim(), profileJson(remote, remote && profileWithSecrets))
                showSaveProfile = false; profileTick++
                saveFeedback = resources.getString(R.string.agclio_server_form_profile_saved, profileName.trim()); saveIsError = false
            },
            onDismiss = { showSaveProfile = false }
        )
    }

    profileToUpdate?.let { o ->
        ServersUpdateProfileDialog(
            profile = o,
            onConfirm = { uRemote, uName, hadSecrets ->
                authPrefs.saveProfile(uRemote, uName, profileJson(uRemote, uRemote && hadSecrets))
                profileToUpdate = null; profileTick++
                saveFeedback = resources.getString(R.string.agclio_server_form_profile_updated, uName); saveIsError = false
            },
            onDismiss = { profileToUpdate = null }
        )
    }

    profileToDelete?.let { (delRemote, name) ->
        ServersDeleteProfileDialog(
            delRemote = delRemote,
            name = name,
            onConfirm = { authPrefs.deleteProfile(delRemote, name); profileToDelete = null; profileTick++ },
            onDismiss = { profileToDelete = null }
        )
    }

    val subtle = MaterialTheme.colorScheme.onSurfaceVariant

    val linuxStates by LinuxEnvironmentManager.states.collectAsStateWithLifecycle()
    val installedDistros = remember(context, linuxStates) {
        LinuxTerminalRuntime.entries.filter { LinuxEnvironmentManager.installed(context, it) }
    }
    val executorRefreshTick by LinuxEnvironmentManager.executorChanges.collectAsStateWithLifecycle()
    val runtimeModes = listOf(
        Triple("local", stringResource(R.string.agent_management_local_runtime), stringResource(R.string.linux_independent_no_root)),
        Triple("server", stringResource(R.string.agclio_ui_runtime_server), stringResource(R.string.agclio_ui_runtime_server_detail)),
        Triple("tunnel", stringResource(R.string.agclio_ui_runtime_tunnel), stringResource(R.string.agclio_ui_runtime_tunnel_detail))
    )
    val runtime = when {
        !remote -> phoneLinux?.let(RuntimeEnvironments::independentSelection) ?: RuntimeEnvironments.independentSelection(LinuxTerminalRuntime.DEBIAN)
        tunnel -> "tunnel"
        else -> "server"
    }
    val activeRuntime = when {
        !AuthPreferences.currentRemoteMode -> RuntimeEnvironments.independentDistro(savedEnvironment)
            ?.let(RuntimeEnvironments::independentSelection) ?: RuntimeEnvironments.independentSelection(LinuxTerminalRuntime.DEBIAN)
        AuthPreferences.currentRemoteTunnel -> "tunnel"
        else -> "server"
    }
    val rustHostStatus by LocalServerManager.rustHostStatus.collectAsStateWithLifecycle()
    val bridgePort = ai.antigem.data.preferences.AppBuildConfig.bridgePort
    val hubPort = ai.antigem.data.preferences.AppBuildConfig.hubPort
    val bridgeAddress = AuthPreferences.normalizeServerUrl(bridgeText, bridgePort)
    val hubAddress = AuthPreferences.normalizeServerUrl(hubText, hubPort)
    val bridgeAddressApplied = runtime == activeRuntime && bridgeAddress != null &&
        bridgeAddress.trimEnd('/') == AuthPreferences.normalizeServerUrl(currentBridgeUrl, bridgePort)?.trimEnd('/')
    val hubAddressApplied = runtime == activeRuntime && hubAddress != null &&
        hubAddress.trimEnd('/') == AuthPreferences.normalizeServerUrl(currentHubUrl, hubPort)?.trimEnd('/')
    val liveBridge = if (remote) bridgeAddressApplied && isBridgeOnline
        else rustHostStatus is LocalServerStatus.Running && LocalServerManager.rustHostConnection().generation != null
    val liveHub = remote && hubAddressApplied && isServerOnline
    val activeLocalDistro = phoneLinux ?: RuntimeEnvironments.independentDistro(savedEnvironment)
    val setupRuntime = RuntimeEnvironments.current(context)
    val firstLocalInstall = !remote && installedDistros.isEmpty() && !(setupRuntime.isInstalled && setupRuntime.supportsStdio)
    var showSetupOptions by remember { mutableStateOf(false) }
    val fullRuntimeOptions = !firstLocalInstall || showSetupOptions
    DsSettingsSubPage {
        if (fullRuntimeOptions) {
            ServersRuntimeStatusCard(
                activeLocalDistro, installedDistros, remote, tunnel, rustHostStatus,
                liveBridge, liveHub, runtimePage, executorRefreshTick, authPrefs, cardBg,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(stringResource(R.string.linux_guide_mode_title))
            Column(Modifier.selectableGroup()) {
                DsSettingsGroup(runtimeModes.size, containerColor = cardBg) { index ->
                val (target, title, subtitle) = runtimeModes[index]
                val checked = if (target == "local") !remote else target == runtime
                DsSettingsRow(
                    title = title,
                    subtitle = if (checked && runtime != activeRuntime) stringResource(R.string.agclio_server_form_runtime_pending, subtitle) else subtitle,
                    modifier = Modifier.selectable(
                        selected = checked,
                        enabled = !applying,
                        role = Role.RadioButton,
                        onClick = {
                            when (target) {
                                "server" -> selectMode(true, false)
                                "tunnel" -> selectMode(true, true)
                                else -> selectPhone()
                            }
                        }
                    ),
                    icon = if (target == "local") DsRoundedIcons.Terminal else DsRoundedIcons.Server,
                    trailing = { if (checked) Icon(DsRoundedIcons.Check, null, tint = MaterialTheme.colorScheme.onSurface) else Spacer(Modifier.size(24.dp)) }
                )
            }
        }
        }
        if (!remote) {
            IndependentLinuxSettings(cardBg = cardBg, onOpenTerminal = onOpenLocalTerminal,
                selectedDistro = activeLocalDistro, selectionEnabled = !applying,
                onSelect = { distro -> selectPhone(); phoneLinux = distro },
                compactFirstInstall = !fullRuntimeOptions,
            )
        }
        if (firstLocalInstall) {
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(
                    title = stringResource(if (showSetupOptions) R.string.agent_management_hide_runtime_options else R.string.agent_management_other_runtime_options),
                    showChevron = true,
                    onClick = { showSetupOptions = !showSetupOptions },
                )
            }
        }
        if (onContinueToAgents != null && !remote && !hasUnsavedChanges && !applying &&
            activeLocalDistro != null && activeLocalDistro in installedDistros && runtime == activeRuntime &&
            setupRuntime.isInstalled && setupRuntime.supportsStdio) {
            DsButton(
                text = stringResource(R.string.agent_management_continue_agents),
                onClick = onContinueToAgents,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        val devDebug = AppBuildConfig.isDebug
        val hasAllFilesRow = !remote && fullRuntimeOptions
        val allFilesGranted = if (hasAllFilesRow) rememberStoragePermission().value else false
        val primaryPages = buildList {
            add(RuntimePage.CONNECTION)
            if (remote) add(RuntimePage.SSH)
        }
        val advancedPages = buildList {
            if (!remote) {
                add(RuntimePage.STRATEGY)
                if (devDebug) add(RuntimePage.HOST_TASKS)
                if (phoneLinux == null && devDebug) add(RuntimePage.PATHS)
            } else {
                add(RuntimePage.FORWARDS)
                if (!tunnel) add(RuntimePage.PROXY)
                add(RuntimePage.PATHS)
            }
        }
        val profileCount = remember(profileTick) { authPrefs.listProfiles(true).size + authPrefs.listProfiles(false).size }
        val showProfiles = remote || (fullRuntimeOptions && profileCount > 0)
        var showAdvancedRuntime by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

        @Composable
        fun RuntimePageRow(page: RuntimePage) {
            val value = when (page) {
                RuntimePage.CONNECTION -> if (!remote)
                    stringResource(if (liveBridge) R.string.linux_guide_host_connected else R.string.linux_guide_host_disconnected)
                else stringResource(if (liveHub && liveBridge) R.string.servers_settings_screen_connection_online
                    else R.string.servers_settings_screen_connection_incomplete)
                else -> null
            }
            val rowTitle = when {
                page == RuntimePage.HOST_TASKS -> stringResource(R.string.linux_settings_host_tasks)
                page == RuntimePage.CONNECTION && !remote -> stringResource(R.string.rust_host_title)
                page == RuntimePage.FORWARDS -> stringResource(R.string.forward_title)
                else -> stringResource(page.titleRes)
            }
            DsSettingsRow(
                title = rowTitle,
                icon = page.icon,
                enabled = !applying,
                subtitle = value,
                onClick = { runtimePage = page }
            )
        }

        if (fullRuntimeOptions) Column(verticalArrangement = Arrangement.spacedBy(AgclioDesign.spacing.sm)) {
            DsSectionHeader(stringResource(if (remote) R.string.runtime_remote_services else R.string.runtime_local_services))
            DsSettingsGroup(primaryPages.size + if (hasAllFilesRow) 1 else 0, containerColor = cardBg) { index ->
                if (index == primaryPages.size && hasAllFilesRow) {
                    DsSettingsRow(
                        title = stringResource(R.string.runtime_all_files_access),
                        icon = DsRoundedIcons.Folder,
                        trailing = {
                            SettingsSwitch(allFilesGranted, onCheckedChange = {
                                AppStoragePermissionManager.requestStoragePermission(context)
                            })
                        }
                    )
                } else {
                    RuntimePageRow(primaryPages[index])
                }
            }
        }

        if ((fullRuntimeOptions && advancedPages.isNotEmpty()) || showProfiles) {
            DsGroupedCard(containerColor = cardBg) {
                ai.antigem.ui.designsystem.DsDisclosureHeader(
                    title = stringResource(R.string.settings_advanced_diagnostics),
                    expanded = showAdvancedRuntime,
                    onToggle = { showAdvancedRuntime = !showAdvancedRuntime },
                )
                ai.antigem.ui.designsystem.DsExpandableContent(expanded = showAdvancedRuntime) {
                    Column(Modifier.fillMaxWidth()) {
                        if (fullRuntimeOptions) {
                            advancedPages.forEach { page ->
                                DsHairlineDivider()
                                RuntimePageRow(page)
                            }
                        }
                        if (showProfiles) {
                            DsHairlineDivider()
                            DsSettingsRow(
                                stringResource(R.string.agclio_ui_saved_profiles),
                                icon = DsRoundedIcons.Folder,
                                enabled = !applying,
                                trailingText = profileCount.toString(),
                                onClick = { profileTick++; showProfileMenu = true }
                            )
                            DsInsetDivider()
                            DsSettingsRow(
                                stringResource(R.string.servers_settings_screen_save_as_profile),
                                icon = DsRoundedIcons.Save,
                                enabled = !applying,
                                onClick = {
                                    profileName = loadedProfile?.takeIf { it.first == remote }?.second.orEmpty()
                                    profileWithSecrets = false
                                    showSaveProfile = true
                                }
                            )
                        }
                    }
                }
            }
        }
        saveFeedback?.let {
            DsHintBanner(
                text = it,
                icon = if (saveIsError) DsRoundedIcons.Error else DsRoundedIcons.Success,
                tone = if (saveIsError) DsStatusTone.DANGER else DsStatusTone.SUCCESS
            )
        }
        if (hasUnsavedChanges || applying) {
            DsButton(
                text = stringResource(
                    if (!remote && !AuthPreferences.currentRemoteMode && runtime != activeRuntime)
                        R.string.linux_apply_default_runtime else R.string.linux_save_runtime_settings
                ),
                enabled = !applying,
                loading = applying,
                leadingIcon = DsRoundedIcons.Save,
                modifier = Modifier.fillMaxWidth(),
                minHeight = 48.dp,
                onClick = {
                    val hub = AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort)
                    val bridge = if (remote) AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort)
                        else AuthPreferences.DEFAULT_BRIDGE_HTTP_URL
                    val problem = when {
                        !remote && (phoneLinux ?: LinuxTerminalRuntime.DEBIAN) !in installedDistros ->
                            resources.getString(R.string.agclio_server_form_missing_environment)
                        bridge == null -> resources.getString(R.string.agclio_server_form_invalid_bridge)
                        hub == null -> resources.getString(R.string.agclio_server_form_invalid_hub)
                        remote && tunnel && (!AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(bridge)) || !AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(hub))) ->
                            resources.getString(R.string.agclio_server_form_ssh_loopback, ai.antigem.data.preferences.AppBuildConfig.bridgePort)
                        remote && tunnel && (bridge.startsWith("https://") || hub.startsWith("https://")) ->
                            resources.getString(R.string.agclio_server_form_ssh_scheme)
                        remote && tunnel && runCatching { java.net.URI(bridge).port == java.net.URI(hub).port }.getOrDefault(false) ->
                            resources.getString(R.string.agclio_server_form_distinct_ports)
                        remote && AuthPreferences.isLoopbackHost(AuthPreferences.hostOf(bridge)) && sshHost.isBlank() ->
                            resources.getString(R.string.agclio_server_form_remote_address)
                        remote && sshHost.isBlank() -> resources.getString(R.string.agclio_server_form_ssh_host)
                        remote && sshUser.isBlank() -> resources.getString(R.string.agclio_server_form_ssh_username)
                        remote && sshPass.isBlank() && !SshSessionFactory.looksLikePrivateKey(sshKey) -> resources.getString(R.string.agclio_server_form_ssh_credentials)
                        remote && sshKey.isNotBlank() && !SshSessionFactory.looksLikePrivateKey(sshKey) -> resources.getString(R.string.agclio_server_form_invalid_private_key)
                        remote && !tunnel && edgeValue.isNotBlank() && !AuthPreferences.isValidEdgeName(edgeName.trim()) ->
                            resources.getString(R.string.agclio_server_form_invalid_proxy_header_name)
                        remote && !tunnel && edgeValue.isNotBlank() && !AuthPreferences.isValidEdgeValue(edgeValue.trim()) ->
                            resources.getString(R.string.agclio_server_form_invalid_proxy_header_value)
                        else -> null
                    }
                    if (problem != null || hub == null || bridge == null) {
                        saveFeedback = problem ?: resources.getString(R.string.agclio_server_form_check_address)
                        saveIsError = true
                        return@DsButton
                    }
                    hubText = hub
                    bridgeText = bridge
                    val tokenToSave = if (securityToken.length == AuthPreferences.TOKEN_LENGTH) securityToken else AuthPreferences.generateRandomToken()
                    securityToken = tokenToSave
                    applying = true
                    coroutineScope.launch {
                        try {
                            val switchingLocalRuntime = !AuthPreferences.currentRemoteMode && runtime != activeRuntime
                            if (!remote && runtime != activeRuntime) {
                                val distro = phoneLinux ?: LinuxTerminalRuntime.DEBIAN
                                val target = RuntimeEnvironments.independentLinux(context, distro)
                                when (val health = target.health()) {
                                    RuntimeEnvironmentHealth.Available -> Unit
                                    RuntimeEnvironmentHealth.Missing -> error(resources.getString(R.string.agclio_server_form_missing_environment))
                                    is RuntimeEnvironmentHealth.Unavailable -> error(health.reason)
                                }
                                check(target.supportsStdio) { resources.getString(R.string.agclio_server_form_unsupported_runtime) }
                            }
                            suspend fun applySettings() {
                                onSaveServerUrls(hub, bridge)
                                kotlinx.coroutines.withContext(Dispatchers.IO) {
                                    authPrefs.saveSecurityToken(tokenToSave)
                                    authPrefs.saveRemoteModeSync(remote)
                                    authPrefs.saveRemoteTunnelSync(remote && tunnel)
                                    if (!remote) {
                                        val independent = phoneLinux ?: LinuxTerminalRuntime.DEBIAN
                                        authPrefs.setEnvironmentType(RuntimeEnvironments.independentSelection(independent))
                                        authPrefs.applyLocalRuntimeUrls()
                                    }
                                    if (remote) {
                                        authPrefs.saveSshSettings(sshHost.trim(), sshPort.toIntOrNull() ?: 22, sshUser.trim(), sshPass)
                                        authPrefs.saveSshKeySync(sshKey, sshPassphrase)
                                        authPrefs.saveRemoteBinariesSync(remoteBridgeBin, remoteAgyBin, remoteClaudeBin, remoteOpenCodeBin, remoteCodexBin)
                                        authPrefs.saveRemoteInstallDirSync(remoteInstallDir)
                                        authPrefs.saveRemoteListenSync(listenBridge, listenHub, listenBind)
                                        authPrefs.saveEdgeHeaderSync(edgeName, edgeValue)
                                    } else {
                                        // A Linux guest resolves its own CLI. Do not write hidden paths
                                        // belonging to other environments when applying its selection.
                                        if (phoneLinux == null) {
                                            authPrefs.saveAgyBinaryPath(agyBinPath.trim().ifBlank { authPrefs.getDefaultAgyBinaryPath() })
                                            authPrefs.saveClaudeBinaryPath(claudeBinPath.trim().ifBlank { authPrefs.getDefaultClaudeBinaryPath() })
                                            authPrefs.saveOpenCodeBinaryPath(openCodeBinPath.trim().ifBlank { authPrefs.getDefaultOpenCodeBinaryPath() })
                                            authPrefs.saveCodexBinaryPath(codexBinPath.trim().ifBlank { authPrefs.getDefaultCodexBinaryPath() })
                                        }
                                    }
                                }
                            }
                            when {
                                switchingLocalRuntime && remote -> LocalServerManager.leaveLocalRuntime(context) { applySettings() }
                                switchingLocalRuntime -> LocalServerManager.applyLocalRuntimeSelection(context) { applySettings() }
                                else -> applySettings()
                            }
                            savedSnapshot = snapshot()
                            saveFeedback = if (switchingLocalRuntime && !remote) resources.getString(R.string.agclio_server_form_saved_default_runtime)
                                else resources.getString(R.string.agclio_server_form_saved_settings)
                            saveIsError = false
                            if (!switchingLocalRuntime) showRestartDialog = true
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            saveFeedback = error.message?.take(512)?.ifBlank { null } ?: resources.getString(R.string.agclio_server_form_save_failed)
                            saveIsError = true
                        } finally {
                            applying = false
                        }
                    }
                }
            )
        }
    }

    runtimePage?.let { page ->
        if (page == RuntimePage.HOST_TASKS) {
            SettingsSubPage(title = stringResource(R.string.linux_settings_host_tasks), onBack = { runtimePage = null }) {
                RuntimeHostSettings(cardBg)
            }
        } else if (page == RuntimePage.CONNECTION && !remote) {
            SettingsSubPage(title = stringResource(R.string.rust_host_title), onBack = { runtimePage = null }) {
                RustHostControls()
            }
        } else if (page == RuntimePage.FORWARDS) {
            var editingForwardIndex by remember { mutableStateOf<Int?>(null) }
            val reservedPorts = buildSet {
                if (tunnel) {
                    AuthPreferences.normalizeServerUrl(bridgeText, ai.antigem.data.preferences.AppBuildConfig.bridgePort)?.let { runCatching { java.net.URI(it).port }.getOrNull() }?.takeIf { it > 0 }?.let(::add)
                    AuthPreferences.normalizeServerUrl(hubText, ai.antigem.data.preferences.AppBuildConfig.hubPort)?.let { runCatching { java.net.URI(it).port }.getOrNull() }?.takeIf { it > 0 }?.let(::add)
                }
                add(ai.antigem.data.remote.AndroidLocalBridgeServer.instance.boundPort)
            }
            SettingsSubPage(
                title = stringResource(R.string.forward_title),
                onBack = { runtimePage = null },
                actions = {
                    DsTopBarExpandButton(
                        expanded = editingForwardIndex != null,
                        onToggle = {
                            editingForwardIndex = if (editingForwardIndex != null) null else -1
                        },
                        contentDescription = stringResource(R.string.forward_add)
                    )
                }
            ) {
                PortForwardsCard(
                    cardBg = cardBg,
                    subtle = subtle,
                    reservedPorts = reservedPorts,
                    editingIndex = editingForwardIndex,
                    onEditingIndexChange = { editingForwardIndex = it }
                )
            }
        } else SettingsSubPage(
            title = stringResource(page.titleRes),
            onBack = { runtimePage = null }
        ) {
            when (page) {
                RuntimePage.HOST_TASKS -> Unit // Separate pages handled above.
                RuntimePage.STRATEGY -> AppRuntimeStrategySettings()
                RuntimePage.CONNECTION -> {
                    if (!remote) {
                        Unit // Local Rust host has its own read-only configuration page above.
                    } else {
                        ServersRemoteConnectionPage(
                            coroutineScope = coroutineScope,
                            remote = remote,
                            tunnel = tunnel,
                            cardBg = cardBg,
                            subtle = subtle,
                            bridgePort = bridgePort,
                            hubPort = hubPort,
                            bridgeAddress = bridgeAddress,
                            hubAddress = hubAddress,
                            bridgeAddressApplied = bridgeAddressApplied,
                            hubAddressApplied = hubAddressApplied,
                            liveBridge = liveBridge,
                            liveHub = liveHub,
                            bridgeText = bridgeText,
                            onBridgeTextChange = { bridgeText = it },
                            hubText = hubText,
                            onHubTextChange = { hubText = it },
                            securityToken = securityToken,
                            edgeOrNull = ::edgeOrNull,
                            currentRemote = { remote },
                            currentTunnel = { tunnel },
                            currentBridgeText = { bridgeText },
                            currentHubText = { hubText },
                            currentSecurityToken = { securityToken },
                            bridgeTestStatus = bridgeTestStatus,
                            onBridgeTestStatusChange = { bridgeTestStatus = it },
                            isTestingBridge = isTestingBridge,
                            onIsTestingBridgeChange = { isTestingBridge = it },
                            hubTestStatus = hubTestStatus,
                            onHubTestStatusChange = { hubTestStatus = it },
                            isTestingHub = isTestingHub,
                            onIsTestingHubChange = { isTestingHub = it },
                            listenBridge = listenBridge,
                            onListenBridgeChange = { listenBridge = it },
                            listenHub = listenHub,
                            onListenHubChange = { listenHub = it },
                            listenBind = listenBind,
                            onListenBindChange = { listenBind = it },
                            onClearSaveFeedback = { saveFeedback = null },
                            onShowServerLog = {
                                RemoteServerManager.refreshLog(context)
                                showServerLog = true
                            }
                        )
                    }
                }
                RuntimePage.PATHS -> {
                    ServersPathsPage(
                        remote = remote,
                        cardBg = cardBg,
                        authPrefs = authPrefs,
                        remoteBridgeBin = remoteBridgeBin,
                        onRemoteBridgeBinChange = { remoteBridgeBin = it },
                        remoteAgyBin = remoteAgyBin,
                        onRemoteAgyBinChange = { remoteAgyBin = it },
                        remoteClaudeBin = remoteClaudeBin,
                        onRemoteClaudeBinChange = { remoteClaudeBin = it },
                        remoteOpenCodeBin = remoteOpenCodeBin,
                        onRemoteOpenCodeBinChange = { remoteOpenCodeBin = it },
                        remoteCodexBin = remoteCodexBin,
                        onRemoteCodexBinChange = { remoteCodexBin = it },
                        remoteInstallDir = remoteInstallDir,
                        onRemoteInstallDirChange = { remoteInstallDir = it },
                        agyBinPath = agyBinPath,
                        onAgyBinPathChange = { agyBinPath = it },
                        claudeBinPath = claudeBinPath,
                        onClaudeBinPathChange = { claudeBinPath = it },
                        openCodeBinPath = openCodeBinPath,
                        onOpenCodeBinPathChange = { openCodeBinPath = it },
                        codexBinPath = codexBinPath,
                        onCodexBinPathChange = { codexBinPath = it },
                        onResetDefaults = {
                            when {
                                remote -> { remoteBridgeBin = ""; remoteAgyBin = ""; remoteClaudeBin = ""; remoteOpenCodeBin = ""; remoteCodexBin = ""; remoteInstallDir = ".antigem" }
                                else -> { agyBinPath = ""; claudeBinPath = ""; openCodeBinPath = ""; codexBinPath = "" }
                            }
                            saveFeedback = null
                        },
                        onClearSaveFeedback = { saveFeedback = null }
                    )
                }
                RuntimePage.SSH -> {
                    ServersSshPage(
                        coroutineScope = coroutineScope,
                        cardBg = cardBg,
                        subtle = subtle,
                        sshHost = sshHost,
                        onSshHostChange = { sshHost = it },
                        sshPort = sshPort,
                        onSshPortChange = { sshPort = it },
                        sshUser = sshUser,
                        onSshUserChange = { sshUser = it },
                        sshPass = sshPass,
                        onSshPassChange = { sshPass = it },
                        sshKey = sshKey,
                        onSshKeyChange = { sshKey = it },
                        sshPassphrase = sshPassphrase,
                        onSshPassphraseChange = { sshPassphrase = it },
                        sshTestStatus = sshTestStatus,
                        onSshTestStatusChange = { sshTestStatus = it },
                        isTestingSsh = isTestingSsh,
                        onIsTestingSshChange = { isTestingSsh = it },
                        onPickKeyFile = { keyPicker.launch(arrayOf("*/*")) },
                        onClearSaveFeedback = { saveFeedback = null }
                    )
                }
                RuntimePage.PROXY -> {
                    ServersProxyPage(
                        cardBg = cardBg,
                        subtle = subtle,
                        edgeName = edgeName,
                        onEdgeNameChange = { edgeName = it },
                        edgeValue = edgeValue,
                        onEdgeValueChange = { edgeValue = it },
                        onClearSaveFeedback = { saveFeedback = null }
                    )
                }
                RuntimePage.FORWARDS -> Unit // Dedicated sub-page with top-bar expand action handled above.
            }
        }
    }
    if (showServerLog) ServerLogDialog(context) { showServerLog = false }

}
