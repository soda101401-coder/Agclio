package ai.antigem.ui.settings

import ai.antigem.data.local.LocalServerManager
import ai.antigem.data.local.RustPermissionManager
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Shared settings-screen consumer of the unified Rust permission catalog (`/api/local/permissions/catalog`),
 * ensuring quick panels and full settings screens share the same Rust management entry point.
 */
@Composable
internal fun rememberRustSettingsPermissionModes(
    source: String,
    fallbackModes: List<String>,
    currentMode: String? = null,
    claudeContext: JSONObject? = null,
): List<String> {
    val status by LocalServerManager.rustHostStatus.collectAsState()
    val generation = remember(status) { LocalServerManager.rustHostConnection().generation }
    val capabilityKey = claudeContext?.toString()
    var modes by remember(source, generation, fallbackModes, currentMode, capabilityKey) {
        mutableStateOf(fallbackModes)
    }
    LaunchedEffect(source, generation, fallbackModes, currentMode, capabilityKey) {
        if (generation == null) return@LaunchedEffect
        val resolved = try {
            RustPermissionManager.catalog(
                source = source,
                ids = fallbackModes,
                currentMode = currentMode,
                claudeContext = claudeContext,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        resolved?.let { catalog ->
            modes = catalog.options.filter { it.supported }.map { it.id }
        }
    }
    return modes
}
