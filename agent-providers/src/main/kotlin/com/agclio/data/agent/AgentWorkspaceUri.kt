package com.agclio.data.agent

import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.domain.model.Conversation

internal fun workspaceUri(path: String): String =
    if (path.isBlank()) "" else if (path.startsWith("file://")) path else "file://$path"

internal fun activeWorkspaceUri(): String =
    workspaceUri(IdeDaemonManager.activeProject.value?.path.orEmpty())

internal fun Conversation.withDraftWorkspace(path: String): Conversation {
    val directory = path.removePrefix("file://").trimEnd('/').takeIf { it.isNotBlank() }
    return copy(workspaceUri = com.agclio.data.agent.workspaceUri(directory.orEmpty()), workingDirectory = directory)
}
