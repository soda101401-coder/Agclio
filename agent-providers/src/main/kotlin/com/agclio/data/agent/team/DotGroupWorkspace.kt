package com.agclio.data.agent.team

/** Pure chat retains its isolation; all ordinary WORK (including VIDEO and a
 * native Team root) uses actual shared user work storage, without creating a hidden project. */
internal fun resolveDotMemberCwd(
    existingCwd: String?,
    pureChat: Boolean,
    projectsPath: String,
    fixedWorkspace: () -> String,
): String = existingCwd ?: if (pureChat) fixedWorkspace() else projectsPath
