package ai.antigem.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One page-local UI operation at a time. Native data and errors remain owned by each page. */
internal class SettingsOperation {
    private val running = mutableStateOf(false)
    val busy: State<Boolean> = running

    private fun begin(): Boolean {
        if (running.value) return false
        running.value = true
        return true
    }

    suspend fun run(action: suspend () -> Unit) {
        if (!begin()) return
        try {
            action()
        } finally {
            running.value = false
        }
    }

    /** Reserve before dispatch so a second click cannot queue another native operation. */
    fun launch(scope: CoroutineScope, onStart: () -> Unit = {}, action: suspend () -> Unit) {
        if (!begin()) return
        try {
            onStart()
            scope.launch { action() }.invokeOnCompletion { running.value = false }
        } catch (failure: Throwable) {
            running.value = false
            throw failure
        }
    }
}

@Composable
internal fun rememberSettingsOperation(vararg keys: Any?): SettingsOperation =
    remember(*keys) { SettingsOperation() }
