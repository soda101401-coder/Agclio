package ai.antigem.ui.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Loading and viewer are two stages of the same user request, never two windows. */
internal sealed interface SharedChatImport<out T> {
    class Loading : SharedChatImport<Nothing>
    class Ready<T>(val load: Loading, val data: T) : SharedChatImport<T>
}

internal class SharedChatImportSlot<T> {
    private val active = MutableStateFlow<SharedChatImport<T>?>(null)
    val state = active.asStateFlow()

    fun begin() = SharedChatImport.Loading().also { active.value = it }

    fun owns(load: SharedChatImport.Loading): Boolean = active.value === load

    fun show(load: SharedChatImport.Loading, data: T): Boolean =
        active.compareAndSet(load, SharedChatImport.Ready(load, data))

    fun clear(request: SharedChatImport<T>): Boolean = active.compareAndSet(request, null)
}
