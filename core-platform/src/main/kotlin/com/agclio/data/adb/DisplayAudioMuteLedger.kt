package com.agclio.data.adb

/** Raw app-op values, not the effective checkOp result (which hides UID/package precedence). */
internal enum class DisplayAudioMode(val shellName: String, val androidMode: Int) {
    ALLOW("allow", 0), IGNORE("ignore", 1), DENY("deny", 2), DEFAULT("default", 3), FOREGROUND("foreground", 4);

    companion object {
        fun fromShell(name: String) = entries.firstOrNull { it.shellName == name }
        fun fromAndroid(mode: Int) = entries.firstOrNull { it.androidMode == mode }
    }
}

internal enum class DisplayAudioScope { PACKAGE, UID }
internal data class DisplayAudioTarget(val packageName: String, val uid: Int)
internal data class DisplayAudioModes(
    val packageMode: DisplayAudioMode?,
    val uidMode: DisplayAudioMode?,
    val platformDefault: DisplayAudioMode?,
) {
    // AppOpsService.getUidOps reports non-default UID policy. A non-default UID mode overrides package mode.
    fun effectiveScope(): DisplayAudioScope =
        if (uidMode != null && uidMode != platformDefault) DisplayAudioScope.UID
        else DisplayAudioScope.PACKAGE

    fun mode(scope: DisplayAudioScope): DisplayAudioMode? =
        (if (scope == DisplayAudioScope.UID) uidMode else packageMode) ?: platformDefault
}

/** AOSP cmd appops get returns separate "Uid mode:" and package lines, or the real op default. */
internal fun parseDisplayAudioModes(output: String, platformDefault: DisplayAudioMode?): DisplayAudioModes? {
    val lines = output.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
    if (lines.firstOrNull() == "No operations.") {
        val defaultLine = lines.getOrNull(1)?.takeIf { it.startsWith("Default mode: ") } ?: return null
        val reported = DisplayAudioMode.fromShell(defaultLine.removePrefix("Default mode: ")) ?: return null
        if (lines.size != 2 || (platformDefault != null && platformDefault != reported)) return null
        return DisplayAudioModes(null, null, reported)
    }
    if (lines.isEmpty()) return null
    var packageMode: DisplayAudioMode? = null
    var uidMode: DisplayAudioMode? = null
    val row = Regex("^(Uid mode: )?PLAY_AUDIO: ([a-z]+)(?:;.*| \\(running\\))?$")
    for (line in lines) {
        val match = row.matchEntire(line) ?: return null
        val mode = DisplayAudioMode.fromShell(match.groupValues[2]) ?: return null
        if (match.groupValues[1].isNotEmpty()) {
            if (uidMode != null) return null
            uidMode = mode
        } else {
            if (packageMode != null) return null
            packageMode = mode
        }
    }
    return DisplayAudioModes(packageMode, uidMode, platformDefault)
}

/**
 * Service-owned compensation ledger, used on the one audio executor. A pending write is
 * retained until a raw readback proves it never changed, has been restored, or another mode
 * now belongs to the user. No missing or effective mode is translated to allow.
 */
internal class DisplayAudioMuteLedger(
    private val read: (DisplayAudioTarget) -> DisplayAudioModes?,
    private val write: (DisplayAudioTarget, DisplayAudioScope, DisplayAudioMode) -> Unit,
) {
    private data class Change(
        val owner: Any,
        val target: DisplayAudioTarget,
        val scope: DisplayAudioScope,
        val original: DisplayAudioMode,
    ) {
        fun matches(target: DisplayAudioTarget): Boolean =
            if (scope == DisplayAudioScope.UID) this.target.uid == target.uid else this.target == target

        fun matchesForeground(packageName: String, uid: Int?): Boolean =
            if (scope == DisplayAudioScope.UID) uid == target.uid || (uid == null && packageName == target.packageName)
            else packageName == target.packageName && (uid == null || uid == target.uid)
    }

    private val changes = mutableListOf<Change>()
    val pendingCount: Int get() = changes.size

    fun mute(owner: Any, target: DisplayAudioTarget, foregroundUid: Int?): Boolean {
        val observed = read(target) ?: return false
        changes.firstOrNull { it.matches(target) }?.let { existing ->
            val current = observed.mode(existing.scope)
            if (current != null && current != DisplayAudioMode.IGNORE) changes.remove(existing)
            return existing.owner === owner && current == DisplayAudioMode.IGNORE
        }
        val scope = observed.effectiveScope()
        val original = observed.mode(scope) ?: return false
        if (original == DisplayAudioMode.IGNORE || original == DisplayAudioMode.DENY) return true
        if (scope == DisplayAudioScope.UID && target.uid == foregroundUid) return false
        // Don't lose an uncertain write receipt. If the readback is known unchanged, discard it.
        val change = Change(owner, target, scope, original)
        changes += change
        write(target, scope, DisplayAudioMode.IGNORE)
        val after = read(target)?.mode(scope)
        if (after != null && after != DisplayAudioMode.IGNORE) changes.remove(change)
        return after == DisplayAudioMode.IGNORE
    }

    fun restoreOwner(owner: Any) = restoreWhere { it.owner === owner }
    fun restoreRetired(activeOwner: Any?) = restoreWhere { it.owner !== activeOwner }
    fun restoreForeground(packageName: String, uid: Int?) = restoreWhere { it.matchesForeground(packageName, uid) }
    fun restoreAll() = restoreWhere { true }

    private fun restoreWhere(predicate: (Change) -> Boolean) {
        for (change in changes.filter(predicate)) {
            val current = read(change.target)?.mode(change.scope) ?: continue
            if (current != DisplayAudioMode.IGNORE) {
                // Concurrent user/system change or already restored: no longer our written value.
                changes.remove(change)
                continue
            }
            write(change.target, change.scope, change.original)
            val after = read(change.target)?.mode(change.scope)
            if (after != null && after != DisplayAudioMode.IGNORE) changes.remove(change)
        }
    }
}
