package com.agclio.data.agent

import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.domain.model.Conversation
import android.content.Context

internal fun workspaceUri(path: String): String =
    if (path.isBlank()) "" else if (path.startsWith("file://")) path else "file://$path"

internal fun appWorkspaceUri(context: Context, raw: String?): String =
    workspaceUri(RuntimeEnvironments.workspaceIdentityPath(context, raw))

internal fun activeWorkspaceUri(): String =
    workspaceUri(IdeDaemonManager.activeProject.value?.path.orEmpty())

internal fun Conversation.withDraftWorkspace(path: String): Conversation {
    val directory = path.removePrefix("file://").trimEnd('/').takeIf { it.isNotBlank() }
    return copy(workspaceUri = com.agclio.data.agent.workspaceUri(directory.orEmpty()), workingDirectory = directory)
}
