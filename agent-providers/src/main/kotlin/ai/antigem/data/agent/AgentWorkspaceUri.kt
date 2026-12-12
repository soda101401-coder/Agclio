package ai.antigem.data.agent

import ai.antigem.data.daemon.IdeDaemonManager
import ai.antigem.data.local.RuntimeEnvironmentType
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.domain.model.Conversation
import android.content.Context

internal fun workspaceUri(path: String): String =
    if (path.isBlank()) "" else if (path.startsWith("file://")) path else "file://$path"

internal fun appWorkspaceUri(context: Context, raw: String?): String =
    workspaceUri(RuntimeEnvironments.appWorkspacePath(context, raw))

internal fun activeWorkspaceUri(): String =
    workspaceUri(IdeDaemonManager.activeProject.value?.path.orEmpty())

/** New native chats inherit the selected shared project using the canonical APP host path. */
internal fun nativeDraftWorkspace(context: Context, runtimeId: String? = null): String {
    if (AuthPreferences.currentRemoteMode) return activeWorkspaceUri()
    val runtime = if (runtimeId == null) RuntimeEnvironments.current(context)
        else RuntimeEnvironments.byId(context, runtimeId) ?: return ""
    if (runtime.identity.type != RuntimeEnvironmentType.INDEPENDENT_LINUX) return activeWorkspaceUri()
    val selected = IdeDaemonManager.selectedLocalProjectPath() ?: return ""
    return appWorkspaceUri(context, selected)
}

internal fun Conversation.withDraftWorkspace(path: String): Conversation {
    val directory = path.removePrefix("file://").trimEnd('/').takeIf { it.isNotBlank() }
    return copy(workspaceUri = ai.antigem.data.agent.workspaceUri(directory.orEmpty()), workingDirectory = directory)
}
