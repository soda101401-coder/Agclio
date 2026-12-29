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
internal data class DisplayAudioTarget(val packageName: String, val uid: Int, val installedAt: Long = 0)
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
    private val persist: (List<DisplayAudioRecord>) -> Boolean = { true },
    private val replaced: (DisplayAudioTarget) -> Boolean = { false },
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
    private fun save() = persist(changes.map { DisplayAudioRecord(it.target, it.scope, it.original) })

    fun recover(records: List<DisplayAudioRecord>) {
        // Retired records are never treated as a new display owner's state.
        val retired = Any()
        for (record in records) if (changes.none { it.scope == record.scope && it.target == record.target }) {
            changes += Change(retired, record.target, record.scope, record.original)
        }
        restoreAll()
    }
    val pendingCount: Int get() = changes.size

    fun mute(owner: Any, target: DisplayAudioTarget, foregroundUid: Int?): Boolean {
        val observed = read(target) ?: return false
        changes.firstOrNull { it.matches(target) }?.let { existing ->
            val current = observed.mode(existing.scope)
            if (current != null && current != DisplayAudioMode.IGNORE) { changes.remove(existing); save() }
            return existing.owner === owner && current == DisplayAudioMode.IGNORE
        }
        val scope = observed.effectiveScope()
        val original = observed.mode(scope) ?: return false
        if (original == DisplayAudioMode.IGNORE || original == DisplayAudioMode.DENY) return true
        if (scope == DisplayAudioScope.UID && target.uid == foregroundUid) return false
        // Don't lose an uncertain write receipt. If the readback is known unchanged, discard it.
        val change = Change(owner, target, scope, original)
        changes += change
        if (!save()) { changes.remove(change); return false }
        // Disk commit may be slow; do not overwrite a mode changed while recording it.
        val before = read(target)
        if (before == null || before.effectiveScope() != scope || before.mode(scope) != original) {
            changes.remove(change)
            save()
            return false
        }
        write(target, scope, DisplayAudioMode.IGNORE)
        val after = read(target)?.mode(scope)
        if (after != null && after != DisplayAudioMode.IGNORE) { changes.remove(change); save() }
        return after == DisplayAudioMode.IGNORE
    }

    fun restoreOwner(owner: Any) = restoreWhere { it.owner === owner }
    fun restoreRetired(activeOwner: Any?) = restoreWhere { it.owner !== activeOwner }
    fun restoreForeground(packageName: String, uid: Int?) = restoreWhere { it.matchesForeground(packageName, uid) }
    fun restoreAll() = restoreWhere { true }

    private fun restoreWhere(predicate: (Change) -> Boolean) {
        for (change in changes.filter(predicate)) {
            if (replaced(change.target)) {
                changes.remove(change)
                save()
                continue
            }
            val current = read(change.target)?.mode(change.scope) ?: continue
            if (current != DisplayAudioMode.IGNORE) {
                // Concurrent user/system change or already restored: no longer our written value.
                changes.remove(change)
                save()
                continue
            }
            write(change.target, change.scope, change.original)
            val after = read(change.target)?.mode(change.scope)
            if (after != null && after != DisplayAudioMode.IGNORE) { changes.remove(change); save() }
        }
    }
}

/** APP-private durable compensation receipt, written before mutating global AppOps. */
internal data class DisplayAudioRecord(
    val target: DisplayAudioTarget, val scope: DisplayAudioScope, val original: DisplayAudioMode,
) {
    companion object {
        fun encode(records: List<DisplayAudioRecord>) = records.joinToString("\n") {
            listOf(it.target.packageName, it.target.uid, it.target.installedAt, it.scope.name, it.original.name).joinToString("\t")
        }
        fun decode(raw: String): List<DisplayAudioRecord>? {
            if (raw.isEmpty()) return emptyList()
            return raw.lines().map { row ->
                val fields = row.split('\t')
                if (fields.size != 5 || !Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$").matches(fields[0])) return null
                val uid = fields[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
                val install = fields[2].toLongOrNull()?.takeIf { it > 0 } ?: return null
                val scope = DisplayAudioScope.entries.firstOrNull { it.name == fields[3] } ?: return null
                val original = DisplayAudioMode.entries.firstOrNull { it.name == fields[4] && it != DisplayAudioMode.IGNORE && it != DisplayAudioMode.DENY } ?: return null
                DisplayAudioRecord(DisplayAudioTarget(fields[0], uid, install), scope, original)
            }.takeIf { it.distinctBy { record -> if (record.scope == DisplayAudioScope.UID) record.target.uid else record.target }.size == it.size }
        }
    }
}
