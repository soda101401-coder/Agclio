package com.agclio.ui.chat

/**
 * Local project browsing is independent of the chat's public cwd. Remote
 * sessions keep their native workspace; cloud sessions have no local Git tab.
 */
internal fun workspaceGitTargetPath(
    remote: Boolean, cloud: Boolean, selectedProject: String?, nativeWorkspace: String?,
): String? {
    if (cloud) return null
    fun path(raw: String?): String? = raw?.removePrefix("file://")?.takeIf { it.startsWith("/") }
    return if (remote) path(nativeWorkspace) ?: path(selectedProject) else path(selectedProject)
}
