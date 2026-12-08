package ai.antigem.data.memory

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Legacy agent memory preferences and migration bridge (~/.antigem/memory).
 * Automatic memory injection and post-turn legacy memory sync are paused pending the independent Memory Core;
 * existing memory files and saved chats remain intact for viewing, editing, and future migration.
 */
object AgentMemory {
    private var sp: SharedPreferences? = null

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _changes = MutableStateFlow(0)
    /** Bumps when memories changed (a reply saved one, or the settings screen did): lists reload. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    fun init(context: Context) {
        if (sp != null) return
        val p = context.applicationContext.getSharedPreferences("agent_memory", Context.MODE_PRIVATE)
        _enabled.value = p.getBoolean("enabled", false)
        sp = p
    }

    fun changed() = _changes.update { it + 1 }
}
