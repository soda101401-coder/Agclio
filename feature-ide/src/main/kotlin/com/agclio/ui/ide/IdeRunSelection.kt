package com.agclio.ui.ide

import com.agclio.data.local.LocalEditorWorkspace
import com.agclio.data.run.RunEntry

/** View selection only. RunManager alone owns live attempts; nothing is persisted or restarted. */
internal object IdeRunSelection {
    data class Visible(val projectPath: String?, val workspaceKey: String?, val connection: String, val run: RunEntry)
    private data class Attempt(val id: String, val executionId: String)
    private val recent = LinkedHashMap<String, Attempt>()

    fun remember(scope: LocalEditorWorkspace, run: RunEntry) {
        val execution = run.session?.executionId ?: return
        if (run.session?.runtime?.id != scope.runtimeId || run.origin != "ide") return
        recent.remove(scope.key)
        recent[scope.key] = Attempt(run.id, execution)
        if (recent.size > 32) recent.remove(recent.keys.first())
    }

    fun previous(scope: LocalEditorWorkspace, live: List<RunEntry>): RunEntry? {
        val attempt = recent[scope.key]
        return live.firstOrNull { attempt != null && it.id == attempt.id && it.origin == "ide" &&
            it.session?.executionId == attempt.executionId && it.session?.runtime?.id == scope.runtimeId }
            ?: live.lastOrNull { it.origin == "ide" && it.editorWorkspaceKey == scope.key &&
                it.session?.runtime?.id == scope.runtimeId }
    }

    fun forget(run: RunEntry) {
        recent.entries.removeAll { it.value.id == run.id && it.value.executionId == run.session?.executionId }
    }
}
