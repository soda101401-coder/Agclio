package ai.antigem.ui.chat

import android.content.Context
import ai.antigem.core.resources.R
import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RustPermissionManager
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException

internal fun quickPermissionLabel(context: Context, kind: String): String? {
    val label = when (kind) {
        "read_only" -> R.string.quick_permission_read_only
        "manual" -> R.string.quick_permission_manual
        "auto" -> R.string.quick_permission_auto
        "edit" -> R.string.quick_permission_edit
        "smart" -> R.string.quick_permission_smart
        "full_access" -> R.string.quick_permission_full_access
        "full_authority" -> R.string.quick_permission_full_authority
        "default" -> R.string.quick_permission_default
        "inherit" -> R.string.quick_permission_inherit
        "plan" -> R.string.quick_permission_plan
        "build" -> R.string.quick_permission_build
        else -> return null
    }
    return context.getString(label)
}

/**
 * Rust selects the quick presets from capabilities already negotiated by the native adapters
 * through the unified `/api/local/permissions/catalog` endpoint.
 * Keep the adapter's existing native ID, selection state and apply callback intact.
 * A missing catalog never falls back to raw provider IDs in the quick panel.
 */
@Composable
internal fun rememberRustPermissionShortcuts(
    source: String?,
    conversationId: String?,
    nativeOptions: List<ComposerPermissionOption>,
): List<ComposerPermissionOption> {
    val status by LocalServerManager.rustHostStatus.collectAsState()
    val generation = remember(status) { LocalServerManager.rustHostConnection().generation }
    val ids = nativeOptions.map { it.id }
    var catalog by remember(source, conversationId, generation, ids) {
        mutableStateOf<List<Pair<String, String>>>(emptyList())
    }
    LaunchedEffect(source, conversationId, generation, ids) {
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
