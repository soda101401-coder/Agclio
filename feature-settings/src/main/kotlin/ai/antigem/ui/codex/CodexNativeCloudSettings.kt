package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexNativeCloudManager
import ai.antigem.data.agent.codex.NativeCodexCloudClient
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import ai.antigem.theme.AntiGemDesign
import ai.antigem.ui.designsystem.*
import ai.antigem.ui.settings.SettingsDesign
import ai.antigem.ui.settings.SettingsSubPage
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/** Same independent cloud-management pattern as AGY; native provider owns the catalog. */
@Composable
internal fun CodexCloudSettings(backend: CodexChatBackend) {
    val context = LocalContext.current
    val manager = remember(context) { CodexNativeCloudManager(context) }
    val account by backend.account.collectAsState()
    val prefs = remember(context) { context.getSharedPreferences("codex_native_cloud", android.content.Context.MODE_PRIVATE) }
    var enabled by remember { mutableStateOf(prefs.getBoolean("enabled", false)) }
    var refresh by remember { mutableIntStateOf(0) }
    var catalog by remember { mutableStateOf<CodexNativeCloudManager.Catalog?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var legacy by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<CodexNativeCloudManager.Thread?>(null) }

    LaunchedEffect(enabled, account, refresh, legacy) {
        catalog = null
        selected = null
        error = null
        loading = false
        if (!enabled || legacy) return@LaunchedEffect
        if (account == null) {
            error = R.string.codex_native_cloud_signin
            return@LaunchedEffect
        }
        loading = true
        try {
            catalog = manager.catalog()
        } catch (_: TimeoutCancellationException) {
            error = R.string.codex_native_cloud_pending
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: CodexNativeCloudManager.Unavailable) {
            error = R.string.codex_native_cloud_unavailable
        } catch (_: CodexNativeCloudManager.RuntimeChanged) {
            error = R.string.codex_native_cloud_runtime_changed
        } catch (failure: NativeCodexCloudClient.CloudFailure) {
            error = if (failure.code in setOf("login_required", "chatgpt_login_required", "cloud_account_required"))
                R.string.codex_native_cloud_signin else R.string.codex_native_cloud_failed
        } catch (_: Exception) {
            error = R.string.codex_native_cloud_failed
        } finally { loading = false }
    }

    if (legacy) {
        SettingsSubPage(title = stringResource(R.string.codex_native_cloud_legacy),
            onBack = { legacy = false }, scrollContent = false) { LegacyCodexCloudSettings(backend) }
        return
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(SettingsDesign.PageGutter),
        verticalArrangement = Arrangement.spacedBy(SettingsDesign.GroupSpacing)) {
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.codex_cloud_title), icon = DsRoundedIcons.Cloud,
                trailing = { DsSwitch(enabled, { next ->
                    prefs.edit().putBoolean("enabled", next).apply()
                    enabled = next
                }) })
        }
        DsHintBanner(text = stringResource(R.string.codex_native_cloud_scope))
        if (enabled) {
            DsSettingsGroup(2) { index ->
                if (index == 0) DsSettingsRow(title = stringResource(R.string.codex_native_cloud_account),
                    subtitle = account?.let { listOfNotNull(it.email, it.plan).joinToString(" · ") }
                        ?: stringResource(R.string.codex_native_cloud_signin),
                    trailingText = stringResource(if (catalog != null) R.string.codex_native_cloud_ready
                        else R.string.codex_native_cloud_pending))
                else DsSettingsRow(title = stringResource(R.string.codex_native_cloud_refresh),
                    icon = DsRoundedIcons.Refresh, enabled = !loading, onClick = { refresh++ })
            }
            if (loading) DsLoadingRow(stringResource(R.string.shared_tools_working))
            error?.let { DsHintBanner(text = stringResource(it), tone = DsStatusTone.DANGER) }
            catalog?.let { data ->
                DsSectionHeader(stringResource(R.string.codex_native_cloud_environments))
                if (data.environments.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Cloud,
                    title = stringResource(R.string.codex_native_cloud_empty_env))
                else DsSettingsGroup(data.environments.size) { index ->
                    val env = data.environments[index]
                    DsSettingsRow(title = env.name, subtitle = env.id, icon = DsRoundedIcons.Cloud)
                }
                DsSectionHeader(stringResource(R.string.codex_native_cloud_threads))
                if (data.threads.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Cloud,
                    title = stringResource(R.string.codex_native_cloud_empty_threads))
                else DsSettingsGroup(data.threads.size) { index ->
                    val thread = data.threads[index]
                    DsSettingsRow(title = thread.title,
                        subtitle = listOfNotNull(thread.model, thread.status).joinToString(" · ").ifBlank { thread.id },
                        showChevron = true, onClick = { selected = thread })
                }
                DsHintBanner(text = stringResource(R.string.codex_native_cloud_readonly))
            }
        }
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.codex_native_cloud_legacy),
                showChevron = true, onClick = { legacy = true })
        }
    }

    val snapshot = catalog
    val thread = selected
    if (enabled && snapshot != null && thread != null) {
        CodexCloudHistory(manager, snapshot, thread, onBack = { selected = null },
            onScopeChanged = { selected = null; refresh++ })
    }
}

@Composable
private fun CodexCloudHistory(
    manager: CodexNativeCloudManager,
    catalog: CodexNativeCloudManager.Catalog,
    thread: CodexNativeCloudManager.Thread,
    onBack: () -> Unit,
    onScopeChanged: () -> Unit,
) {
    var items by remember(catalog, thread) { mutableStateOf<List<CodexNativeCloudManager.HistoryItem>>(emptyList()) }
    var next by remember(catalog, thread) { mutableStateOf<String?>(null) }
    var requested by remember(catalog, thread) { mutableStateOf<String?>(null) }
    var attempt by remember(catalog, thread) { mutableIntStateOf(0) }
    var loading by remember(catalog, thread) { mutableStateOf(false) }
    var failed by remember(catalog, thread) { mutableStateOf(false) }
    LaunchedEffect(catalog, thread, attempt) {
        loading = true
        failed = false
        try {
            val page = manager.history(catalog, thread.id, requested)
            items = if (requested == null) page.items else items + page.items
            next = page.nextCursor?.takeUnless { it == requested }
        } catch (_: TimeoutCancellationException) {
            failed = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: CodexNativeCloudManager.RuntimeChanged) {
            onScopeChanged()
        } catch (failure: NativeCodexCloudClient.CloudFailure) {
            if (failure.code == "cloud_account_changed") onScopeChanged() else failed = true
        } catch (_: Exception) { failed = true }
        finally { loading = false }
    }
    SettingsSubPage(title = thread.title, onBack = onBack) {
        DsHintBanner(text = stringResource(R.string.codex_native_cloud_history_order))
        if (loading) DsLoadingRow(stringResource(R.string.shared_tools_working))
        if (failed) {
            DsHintBanner(text = stringResource(R.string.codex_native_cloud_failed), tone = DsStatusTone.DANGER)
            DsButton(text = stringResource(R.string.codex_native_cloud_refresh), onClick = { attempt++ })
        }
        if (!loading && !failed && items.isEmpty()) DsEmptyState(icon = DsRoundedIcons.Cloud,
            title = stringResource(R.string.codex_native_cloud_no_history))
        for (item in items) {
            DsGroupedCard {
                Column(Modifier.fillMaxWidth().padding(AntiGemDesign.spacing.md)) {
                    val label = when (item.kind) {
                        "user_message" -> R.string.codex_native_cloud_user
                        "agent_message" -> R.string.codex_native_cloud_assistant
                        "command_execution" -> R.string.codex_native_cloud_command
                        "file_change" -> R.string.codex_native_cloud_files
                        else -> R.string.codex_native_cloud_other_item
                    }
                    Text(stringResource(label), style = AntiGemDesign.typography.rowTitle)
                    if (item.text.isNotBlank()) SelectionContainer {
                        Text(item.text, style = AntiGemDesign.typography.rowSubtitle)
                    }
                }
            }
        }
        if (next != null && !failed) DsButton(text = stringResource(R.string.codex_native_cloud_more_history),
            enabled = !loading, onClick = { requested = next; attempt++ })
    }
}
