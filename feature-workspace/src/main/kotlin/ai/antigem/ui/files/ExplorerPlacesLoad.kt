package ai.antigem.ui.files

import ai.antigem.data.files.ExplorerRoot
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException

internal data class ExplorerPlacesLoad(
    val roots: List<ExplorerRoot>,
    val loading: Boolean,
    val failed: Boolean,
    val retry: () -> Unit
)

@Composable
internal fun rememberExplorerPlaces(state: FileExplorerState): ExplorerPlacesLoad {
    var result by remember(state, state.side) { mutableStateOf<Pair<String, List<ExplorerRoot>>?>(null) }
    var attempt by remember(state, state.side) { mutableIntStateOf(0) }
    LaunchedEffect(state, state.side, attempt) {
        result = try {
            state.src().roots()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            "" to emptyList()
        }
    }
    return ExplorerPlacesLoad(
        roots = result?.second.orEmpty(),
        loading = result == null,
        failed = result?.let { (home, entries) -> home.isBlank() && entries.isEmpty() } == true,
        retry = { result = null; attempt++ }
    )
}
