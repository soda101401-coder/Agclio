package com.agclio.data.local

/** UI never treats a cached projection from another process as a live graph. */
data class OwnedTeamControlSnapshot(
    val host: RustLocalBridge.Session,
    val snapshot: TeamControlSnapshot,
) {
    fun forHost(current: RustLocalBridge.Session?): TeamControlSnapshot? =
        snapshot.takeIf { host === current && host.isAlive }
}

/** Applies only display scope; keeps Rust statuses and never adds a locally observed node. */
fun TeamControlSnapshot.forTeamProfile(profile: String): TeamControlSnapshot {
    val byId = nodes.associateBy { it.sessionId }
    val visible = nodes.filter { node ->
        val owner = node.nativeOwner ?: return@filter false
        if (owner.profile != profile || owner.runtimeId.isNullOrBlank() || node.bindingEpoch.isBlank()) return@filter false
        var row = node
        val visited = hashSetOf<String>()
        while (true) {
            val rowOwner = row.nativeOwner ?: return@filter false
            if (row.rootSessionId != node.rootSessionId || row.bindingEpoch != node.bindingEpoch ||
                rowOwner.profile != profile || rowOwner.runtimeId != owner.runtimeId ||
                !visited.add(row.sessionId) || (row !== node && row.status.isTerminal && node.status.isActive)
            ) return@filter false
            val parentId = row.parentSessionId ?: break
            val parent = byId[parentId] ?: return@filter false
            if (parent.depth != row.depth - 1) return@filter false
            row = parent
        }
        row.sessionId == node.rootSessionId && row.depth == 0 && row.sessionId in rootReceiptScopes
    }
    val visibleIds = visible.mapTo(hashSetOf()) { it.sessionId }
    val roots = rootReceiptScopes.filterKeys { root -> visible.any { it.sessionId == root && it.parentSessionId == null } }
    return copy(nodes = visible, rootReceiptScopes = roots,
        attempts = attempts.filter { it.rootSessionId in roots && it.parentSessionId in visibleIds &&
            byId[it.parentSessionId]?.bindingEpoch == it.bindingEpoch })
}
