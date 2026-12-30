package com.agclio.data.agent

import com.agclio.data.daemon.IdeDaemonManager
import com.agclio.data.local.RuntimeEnvironmentType
import com.agclio.data.local.RuntimeEnvironments
import com.agclio.data.preferences.AuthPreferences
import com.agclio.domain.model.Conversation
import android.content.Context

internal fun workspaceUri(path: String): String =
    if (path.isBlank()) "" else if (path.startsWith("file://")) path else "file://$path"

internal fun appWorkspaceUri(context: Context, raw: String?): String =
    workspaceUri(RuntimeEnvironments.workspaceIdentityPath(context, raw))

internal fun activeWorkspaceUri(): String =
    workspaceUri(IdeDaemonManager.activeProject.value?.path.orEmpty())

/** New native chats inherit the selected shared project using its stable shared identity. */
internal fun nativeDraftWorkspace(context: Context, runtimeId: String? = null): String {
    if (AuthPreferences.currentRemoteMode) return activeWorkspaceUri()
    val runtime = if (runtimeId == null) RuntimeEnvironments.current(context)
        else RuntimeEnvironments.byId(context, runtimeId) ?: return ""
    if (runtime.identity.type != RuntimeEnvironmentType.INDEPENDENT_LINUX) return activeWorkspaceUri()
    val selected = IdeDaemonManager.selectedLocalProjectPath(runtime.id) ?: return ""
    return appWorkspaceUri(context, selected)
}

internal fun Conversation.withDraftWorkspace(path: String): Conversation {
    val directory = path.removePrefix("file://").trimEnd('/').takeIf { it.isNotBlank() }
    return copy(workspaceUri = com.agclio.data.agent.workspaceUri(directory.orEmpty()), workingDirectory = directory)
}
