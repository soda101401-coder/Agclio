package ai.antigem.ui.chat

import android.content.Context
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RustPermissionManager
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException

internal fun quickPermissionLabel(context: Context, kind: String): String? =
    ai.antigem.ui.components.AgentControlText.permissionLabel(context, kind)

/**
 * Rust selects the quick presets from capabilities already negotiated by the native adapters
 * through the unified `/api/local/permissions/catalog` endpoint.
 * Keep the adapter's existing native ID, selection state and apply callback intact.
 * A missing catalog never falls back to raw provider IDs in the quick panel.
 */
@Composable
internal fun rememberRustPermissionShortcuts(
    source: String?,
    nativeOptions: List<ComposerControlOption>,
): List<ComposerControlOption> {
    val status by LocalServerManager.rustHostStatus.collectAsState()
    val generation = remember(status) { LocalServerManager.rustHostConnection().generation }
    val ids = nativeOptions.map { it.id }
    var catalog by remember(source, generation, ids) {
        mutableStateOf<List<Pair<String, String>>>(emptyList())
    }
    LaunchedEffect(source, generation, ids) {
        if (source != null && generation != null && ids.isNotEmpty()) {
            catalog = try {
                RustPermissionManager.shortcuts(source, ids)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
    val context = LocalContext.current
    val byId = nativeOptions.associateBy { it.id }
    return catalog.mapNotNull { (id, kind) ->
        val option = byId[id] ?: return@mapNotNull null
        val label = quickPermissionLabel(context, kind) ?: return@mapNotNull null
        option.copy(label = label)
    }
}
