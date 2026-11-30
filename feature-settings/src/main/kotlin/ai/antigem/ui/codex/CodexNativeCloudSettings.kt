package ai.antigem.ui.codex

import ai.antigem.core.resources.R
import ai.antigem.data.agent.codex.CodexChatBackend
import ai.antigem.data.agent.codex.CodexNativeCloudManager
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

    LaunchedEffect(enabled, account, refresh, legacy) {
        catalog = null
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
        } catch (_: Exception) {
            error = R.string.codex_native_cloud_pending
        } finally { loading = false }
    }

    if (legacy) {
        SettingsSubPage(title = stringResource(R.string.codex_native_cloud_legacy),
            onBack = { legacy = false }) { LegacyCodexCloudSettings(backend) }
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
                        subtitle = listOfNotNull(thread.model, thread.status).joinToString(" · ").ifBlank { thread.id })
                }
                DsHintBanner(text = stringResource(R.string.codex_native_cloud_readonly))
            }
        }
        DsSettingsGroup(1) {
            DsSettingsRow(title = stringResource(R.string.codex_native_cloud_legacy),
                showChevron = true, onClick = { legacy = true })
        }
    }
}
