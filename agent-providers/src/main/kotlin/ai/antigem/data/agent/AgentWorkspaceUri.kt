package ai.antigem.data.agent

import ai.antigem.data.daemon.IdeDaemonManager

internal fun workspaceUri(path: String): String =
    if (path.isBlank()) "" else if (path.startsWith("file://")) path else "file://$path"

internal fun activeWorkspaceUri(): String =
    workspaceUri(IdeDaemonManager.activeProject.value?.path.orEmpty())
