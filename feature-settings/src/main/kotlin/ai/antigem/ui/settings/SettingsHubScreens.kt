package ai.antigem.ui.settings

import ai.antigem.core.ui.resources.R
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.memory.AgentMemory
import ai.antigem.data.memory.MemoryBridgeClient
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.theme.AgclioDesign
import ai.antigem.ui.checkpoint.ProjectCheckpointsScreen
import ai.antigem.ui.components.observedPersistenceStorageScope
import ai.antigem.ui.designsystem.DsAdaptiveSlidingSelector
import ai.antigem.ui.designsystem.DsSegmentOption
import ai.antigem.ui.designsystem.DsSegmentedContent
import ai.antigem.ui.designsystem.LocalPageHeaderHeight
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * Shared segmented hub shell for consolidated settings destinations.
 *
 * Uses a non-scrollable outer [Column] so each embedded child page keeps its own independent
 * scroll container ([SettingsPageBody] / `LazyColumn`) without nested-scroll crashes or double
 * top header offsets.
 */
@Composable
internal fun <T> SettingsSegmentedHub(
    options: List<DsSegmentOption<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    label: String,
    content: @Composable (T) -> Unit,
) {
    val headerHeight = LocalPageHeaderHeight.current
    Column(modifier = Modifier.fillMaxSize()) {
        if (headerHeight > 0.dp) {
            Spacer(Modifier.height(headerHeight))
        }
        DsAdaptiveSlidingSelector(
            options = options,
            selected = selected,
            onSelect = onSelect,
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = SettingsDesign.PageGutter,
                    end = SettingsDesign.PageGutter,
                    top = AgclioDesign.spacing.xs,
                    bottom = AgclioDesign.spacing.sm
                )
        )
        CompositionLocalProvider(LocalPageHeaderHeight provides 0.dp) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                DsSegmentedContent(
                    selected = selected,
                    indexOf = { tab -> options.indexOfFirst { it.value == tab }.coerceAtLeast(0) },
                    modifier = Modifier.fillMaxSize(),
                    label = label,
                ) { tab ->
                    content(tab)
                }
            }
        }
    }
}

private enum class PromptMemoryTab {
    MEMORY,
    CONTEXT,
    SLASH
}

@Composable
internal fun PromptAndMemoryHubScreen(
    codex: ai.antigem.data.agent.codex.CodexSessionFacade?,
    onOpenClaudeMemory: (() -> Unit)?,
    onOpenCodexMemory: (() -> Unit)?,
) {
    var selected by rememberSaveable { mutableStateOf(PromptMemoryTab.MEMORY) }
    val options = listOf(
        DsSegmentOption(PromptMemoryTab.MEMORY, stringResource(R.string.settings_hub_tab_memory)),
        DsSegmentOption(PromptMemoryTab.CONTEXT, stringResource(R.string.settings_hub_tab_context)),
        DsSegmentOption(PromptMemoryTab.SLASH, stringResource(R.string.settings_hub_tab_slash)),
    )
    SettingsSegmentedHub(
        options = options,
        selected = selected,
        onSelect = { selected = it },
        label = "prompt_and_memory_hub",
    ) { tab ->
        when (tab) {
            PromptMemoryTab.MEMORY -> AgentMemoryScreen(
                onOpenClaudeMemory = onOpenClaudeMemory,
                onOpenCodexMemory = onOpenCodexMemory
            )
            PromptMemoryTab.CONTEXT -> GlobalContextScreen(codex)
            PromptMemoryTab.SLASH -> CustomSlashCommandsScreen()
        }
    }
}

private enum class DeviceControlsTab {
    AUTOMATION,
    ADB,
    ROOT
}

@Composable
internal fun DeviceControlsHubScreen(
    cardBg: Color,
    cardBorder: BorderStroke?,
    onOpenServers: () -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf(DeviceControlsTab.AUTOMATION) }
    val options = listOf(
        DsSegmentOption(DeviceControlsTab.AUTOMATION, stringResource(R.string.settings_hub_tab_automation)),
        DsSegmentOption(DeviceControlsTab.ADB, stringResource(R.string.settings_hub_tab_adb)),
        DsSegmentOption(DeviceControlsTab.ROOT, stringResource(R.string.settings_hub_tab_root)),
    )
    SettingsSegmentedHub(
        options = options,
        selected = selected,
        onSelect = { selected = it },
        label = "device_controls_hub",
    ) { tab ->
        when (tab) {
            DeviceControlsTab.AUTOMATION -> AndroidAutomationScreen(
                cardBg = cardBg,
                cardBorder = cardBorder,
                onOpenAdbConnect = { selected = DeviceControlsTab.ADB }
            )
            DeviceControlsTab.ADB -> AdbConnectScreen(
                cardBg = cardBg,
                onOpenServers = onOpenServers
            )
            DeviceControlsTab.ROOT -> RootAccessSettingsScreen(
                cardBg = cardBg,
                onOpenServers = onOpenServers
            )
        }
    }
}

private enum class DataStorageTab {
    STORAGE,
    CHECKPOINTS,
    BACKUPS,
    LEGACY_HISTORY
}

@Composable
internal fun DataAndStorageHubScreen(
    cardBg: Color,
    cardBorder: BorderStroke?,
    onBack: () -> Unit,
    onFactoryReset: () -> Unit,
) {
    val context = LocalContext.current
    val isLocalToolsInstalled by remember(context) {
        RuntimeEnvironments.observeCurrent(context)
            .map<RuntimeEnvironment, Boolean> { it.isInstalled }
            .flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle(initialValue = false)
    val showBackups = isLocalToolsInstalled && !AuthPreferences.currentRemoteMode

    val storageScope = observedPersistenceStorageScope()
    val historyChanges by AgentMemory.changes.collectAsStateWithLifecycle()
    var hasLegacyHistory by remember(storageScope) { mutableStateOf(false) }
    LaunchedEffect(storageScope, historyChanges) {
        hasLegacyHistory = MemoryBridgeClient.historyList(storageScope)
            .getOrNull()
            ?.isNotEmpty() == true
    }

    val options = buildList {
        add(DsSegmentOption(DataStorageTab.STORAGE, stringResource(R.string.settings_hub_tab_storage)))
        add(DsSegmentOption(DataStorageTab.CHECKPOINTS, stringResource(R.string.settings_hub_tab_checkpoints)))
        if (showBackups) {
            add(DsSegmentOption(DataStorageTab.BACKUPS, stringResource(R.string.settings_hub_tab_backups)))
        }
        if (hasLegacyHistory) {
            add(DsSegmentOption(DataStorageTab.LEGACY_HISTORY, stringResource(R.string.settings_hub_tab_legacy_history)))
        }
    }
    var selected by rememberSaveable { mutableStateOf(DataStorageTab.STORAGE) }
    val activeTab = if (options.any { it.value == selected }) selected else DataStorageTab.STORAGE
    LaunchedEffect(activeTab) {
        if (selected != activeTab) selected = activeTab
    }

    SettingsSegmentedHub(
        options = options,
        selected = activeTab,
        onSelect = { selected = it },
        label = "data_and_storage_hub",
    ) { tab ->
        when (tab) {
            DataStorageTab.STORAGE -> ManageSpaceScreen(
                onBack = onBack,
                onFactoryReset = onFactoryReset,
                showHeader = false,
                applyPageGutter = true,
            )
            DataStorageTab.CHECKPOINTS -> ProjectCheckpointsScreen(
                onBack = onBack,
                showHeader = false,
            )
            DataStorageTab.BACKUPS -> BackupsSettingsScreen(
                cardBg = cardBg,
                cardBorder = cardBorder,
            )
            DataStorageTab.LEGACY_HISTORY -> AgentHistoryScreen()
        }
    }
}
