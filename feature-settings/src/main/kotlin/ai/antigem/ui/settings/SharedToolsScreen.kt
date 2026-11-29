package ai.antigem.ui.settings

import ai.antigem.ui.designsystem.DsEmptyState

import ai.antigem.ui.designsystem.DsExpandableContent

import ai.antigem.ui.designsystem.DsLoadingRow

import ai.antigem.ui.designsystem.DsStatusTone

import ai.antigem.ui.designsystem.DsHintBanner

import ai.antigem.theme.AntiGemDesign

import ai.antigem.core.resources.R
import ai.antigem.data.local.SharedAndroidSdk
import ai.antigem.data.local.SharedTool
import ai.antigem.data.local.SharedTools
import ai.antigem.ui.designsystem.DsRoundedIcons
import ai.antigem.ui.designsystem.DsSettingsGroup
import ai.antigem.ui.designsystem.DsSettingsRow
import ai.antigem.ui.designsystem.DsSectionHeader
import ai.antigem.ui.designsystem.DsActionSheet
import ai.antigem.ui.designsystem.DsActionItem
import androidx.compose.ui.platform.LocalUriHandler
import ai.antigem.ui.components.bouncyVerticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import android.text.format.Formatter
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun SharedToolsScreen(cardBg: Color) {
    val context = LocalContext.current
    val states by SharedTools.states.collectAsState()
    // Completion revisions survive StateFlow conflation for very short version changes.
    val revisions = states.mapValues { it.value.inventoryRevision }
    var inventoryRetry by remember { mutableStateOf(0) }
    val inventoryResult by produceState<Result<Map<SharedTool, ai.antigem.data.local.SharedToolInventory>>?>(null, revisions, inventoryRetry) {
        value = null
        try {
            value = Result.success(SharedTools.inventory(context))
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            value = Result.failure(failure)
        }
    }
    val inventory = inventoryResult?.getOrNull()
    val sdkStatus by produceState<SharedAndroidSdk.SdkStatus?>(null, revisions) {
        value = SharedAndroidSdk.prepare(context)
    }
    var expanded by remember { mutableStateOf<SharedTool?>(null) }
    var licenseTool by remember { mutableStateOf<SharedTool?>(null) }
    var versionTool by remember { mutableStateOf<SharedTool?>(null) }
    versionTool?.let { tool ->
        var attempts by remember(tool) { mutableStateOf(0) }
        val choices by produceState<Result<List<String>>?>(null, tool, attempts) {
            value = null
            try {
                value = Result.success(SharedTools.onlineVersions(context, tool))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                value = Result.failure(failure)
            }
        }
        val installed = inventory?.get(tool)
        DsActionSheet(onDismiss = { versionTool = null }) { launch ->
            DsSectionHeader(stringResource(R.string.shared_tools_online_versions, tool.title))
            Text(stringResource(R.string.shared_tools_online_note), modifier = Modifier.padding(SettingsDesign.PageGutter),
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val result = choices
            when {
                result == null -> DsLoadingRow(stringResource(R.string.shared_tools_loading), modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter))
                result.isFailure -> {
                    DsHintBanner(text = result.exceptionOrNull()?.message.orEmpty(), tone = DsStatusTone.DANGER)
                    DsActionItem(text = { Text(stringResource(R.string.shared_tools_retry)) },
                        onClick = { attempts++ })
                }
                result.getOrNull().isNullOrEmpty() -> DsEmptyState(icon = DsRoundedIcons.Download, title = stringResource(R.string.shared_tools_no_online_versions))
                else -> result.getOrThrow().forEach { release ->
                    val local = installed?.releases?.any { it.version == release } == true
                    DsActionItem(text = {
                        Column {
                            Text(release)
                            if (local) Text(stringResource(R.string.shared_tools_online_installed),
                                style = AntiGemDesign.typography.rowSubtitle)
                        }
                    }, selected = installed?.active == release,
                        enabled = states[tool]?.running != true && installed?.active != release,
                        onClick = launch {
                            if (local) SharedTools.select(context, tool, release)
                            else SharedTools.install(context, tool, requestedVersion = release)
                        })
                }
            }
        }
    }
    val uriHandler = LocalUriHandler.current
    licenseTool?.let { tool ->
        DsActionSheet(onDismiss = { licenseTool = null }) { launch ->
            DsSectionHeader(stringResource(R.string.shared_tools_sdk_license))
            Text(stringResource(R.string.shared_tools_sdk_license_note), modifier = Modifier.padding(SettingsDesign.PageGutter),
                style = AntiGemDesign.typography.rowSubtitle)
            DsActionItem(text = { Text(stringResource(R.string.shared_tools_sdk_terms)) },
                onClick = { uriHandler.openUri("https://developer.android.com/studio#terms-and-conditions") })
            DsActionItem(text = { Text(stringResource(R.string.shared_tools_sdk_accept)) },
                onClick = launch { SharedTools.install(context, tool, acceptedSdkLicense = true) })
            DsActionItem(text = { Text(stringResource(R.string.shared_tools_sdk_cancel)) },
                onClick = launch {})
        }
    }
    Column(Modifier.fillMaxSize().bouncyVerticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter), verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        Text(stringResource(R.string.shared_tools_description), style = AntiGemDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (inventoryResult == null) DsLoadingRow(stringResource(R.string.shared_tools_loading))
        inventoryResult?.exceptionOrNull()?.let { error ->
            DsHintBanner(text = error.message.orEmpty(), tone = DsStatusTone.DANGER)
            DsSettingsGroup(1, containerColor = cardBg) {
                DsSettingsRow(title = stringResource(R.string.shared_tools_retry), onClick = { inventoryRetry++ })
            }
        }
        inventory?.let { data ->
            Text(stringResource(R.string.shared_tools_storage,
                Formatter.formatFileSize(context, data.values.sumOf { it.bytes })),
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val cacheBytes = data.values.sumOf { it.cacheBytes }
            if (cacheBytes > 0L) Text(stringResource(R.string.shared_tools_cached_downloads,
                Formatter.formatFileSize(context, cacheBytes)),
                style = AntiGemDesign.typography.rowSubtitle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val groups = listOf(
            R.string.shared_tools_languages to listOf(SharedTool.NODE, SharedTool.PYTHON, SharedTool.BUN, SharedTool.GO, SharedTool.RUST, SharedTool.JAVA, SharedTool.UV),
            R.string.shared_tools_commands to listOf(SharedTool.GIT, SharedTool.RIPGREP, SharedTool.JQ, SharedTool.FD, SharedTool.CODEX_ACP),
            R.string.shared_tools_build to listOf(SharedTool.GRADLE, SharedTool.CMAKE, SharedTool.NINJA),
            R.string.shared_tools_android to listOf(SharedTool.ANDROID_BUILD_TOOLS, SharedTool.ANDROID_PLATFORM_36,
                SharedTool.ANDROID_PLATFORM_37_1, SharedTool.ANDROID_JAVA_TOOLS, SharedTool.ANDROID_NDK_28)
        )
        groups.forEach { (label, tools) ->
            DsSectionHeader(stringResource(label))
            if (label == R.string.shared_tools_android) {
                Text(stringResource(R.string.shared_tools_android_note), style = AntiGemDesign.typography.rowSubtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                val sdk = sdkStatus
                val missing = sdk?.missing.orEmpty()
                DsSettingsGroup(1, containerColor = cardBg) {
                    DsSettingsRow(title = stringResource(R.string.shared_tools_sdk_view),
                        subtitle = when {
                            sdk == null -> stringResource(R.string.shared_tools_loading)
                            sdk.error != null -> sdk.error
                            missing.isNotEmpty() -> missing.joinToString(" · ") { it.title }
                            else -> stringResource(R.string.shared_tools_sdk_view_note)
                        },
                        trailingText = when {
                            sdk == null -> null
                            sdk.assembled -> stringResource(R.string.shared_tools_sdk_assembled)
                            else -> stringResource(R.string.shared_tools_sdk_pending)
                        })
                }
            }
            DsSettingsGroup(tools.size, containerColor = cardBg) { index ->
                val tool = tools[index]
                val state = states[tool]
                val info = inventory?.get(tool)
                val version = info?.active
                val busy = state?.running == true
                val downloadedBytes = state?.downloadedBytes
                val opened = expanded == tool
                val status = when {
                    busy && downloadedBytes != null -> stringResource(R.string.shared_tools_downloaded,
                        Formatter.formatFileSize(context, downloadedBytes))
                    busy -> stringResource(R.string.shared_tools_working)
                    inventoryResult?.isFailure == true -> "—"
                    inventory == null -> stringResource(R.string.shared_tools_loading)
                    version != null -> version
                    info?.releases?.isNotEmpty() == true -> stringResource(R.string.shared_tools_disabled)
                    else -> stringResource(R.string.shared_tools_not_installed)
                }
                Column {
                    DsSettingsRow(title = tool.title, subtitle = tool.source,
                        trailingText = status, expanded = opened,
                        onClick = { expanded = if (opened) null else tool })
                    DsExpandableContent(expanded = opened) {
                        if (busy) DsLoadingRow(status, modifier = Modifier.padding(horizontal = SettingsDesign.PageGutter))
                        if (info != null && info.releases.isNotEmpty()) {
                            DsSectionHeader(stringResource(R.string.shared_tools_versions,
                                Formatter.formatFileSize(context, info.bytes)))
                            info.releases.forEach { release ->
                                DsSettingsRow(title = release.version,
                                    subtitle = Formatter.formatFileSize(context, release.bytes),
                                    trailingText = stringResource(if (version == release.version)
                                        R.string.shared_tools_active else R.string.shared_tools_activate),
                                    enabled = !busy && version != release.version,
                                    onClick = { SharedTools.select(context, tool, release.version) })
                            }
                        }
                        val retry = state?.retryInstall == true
                        DsSettingsRow(title = stringResource(if (busy) R.string.shared_tools_cancel
                            else if (retry) R.string.shared_tools_retry
                            else if (info?.releases?.isNotEmpty() == true) R.string.shared_tools_check_updates
                            else R.string.shared_tools_install),
                            icon = if (busy) DsRoundedIcons.Stop else DsRoundedIcons.Download,
                            enabled = busy || SharedTools.supported(context),
                            onClick = {
                                if (busy) SharedTools.cancel(tool)
                                else if (tool.sdkData) licenseTool = tool
                                else SharedTools.install(context, tool, requestedVersion = state?.requestedVersion)
                            })
                        if (tool.onlineVersions) {
                            DsSettingsRow(title = stringResource(R.string.shared_tools_choose_version),
                                enabled = !busy && SharedTools.supported(context),
                                onClick = { versionTool = tool })
                        }
                        val cacheBytes = info?.cacheBytes ?: 0L
                        if (cacheBytes > 0L) {
                            DsSettingsRow(title = stringResource(R.string.shared_tools_clear_cache),
                                subtitle = Formatter.formatFileSize(context, cacheBytes),
                                enabled = !busy && SharedTools.supported(context),
                                onClick = { SharedTools.clearDownloadCache(context, tool) })
                        }
                        if (version != null) {
                            DsSettingsRow(title = stringResource(R.string.shared_tools_disable),
                                subtitle = stringResource(R.string.shared_tools_disable_note),
                                enabled = !busy, onClick = { SharedTools.select(context, tool, null) })
                        }
                        if (!state?.message.isNullOrBlank()) {
                            if (state?.failed == true) DsHintBanner(text = state?.message.orEmpty(), tone = DsStatusTone.DANGER,
                                modifier = Modifier.padding(AntiGemDesign.spacing.sm))
                            else Text(state?.message.orEmpty(), modifier = Modifier.padding(AntiGemDesign.spacing.md),
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = AntiGemDesign.typography.rowSubtitle)
                        }
                    }
                }
            }
        }
        Text(stringResource(R.string.shared_tools_scope), style = AntiGemDesign.typography.rowSubtitle,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
