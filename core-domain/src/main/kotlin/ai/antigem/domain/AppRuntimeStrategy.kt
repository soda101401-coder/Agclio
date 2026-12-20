package ai.antigem.domain

/** Durations are elapsed time, including time suspended by Android. Null means no foreground deadline. */
enum class AppRuntimeStrategy(
    val foregroundGraceMs: Long?,
    val backgroundGraceMs: Long,
    val idleLimit: Int?,
) {
    MEMORY(15_000L, 0L, 0),
    BALANCED(180_000L, 60_000L, 1),
    FAST(null, 900_000L, null);

    /**
     * Input order is the provider's safe startup order. Never substitute a random recent entry.
     * On [initialWarmup], all enabled non-stopped engines are admitted regardless of [this] mode so
     * users can immediately switch models or open Dot without cold-start stalls; idle engines are
     * later reclaimed according to [foregroundGraceMs] / [backgroundGraceMs].
     */
    fun <K : Any> admission(
        current: K?,
        eligible: Collection<K>,
        recent: List<K>,
        stopped: Set<K>,
        allowExtras: Boolean,
        initialWarmup: Boolean = false,
    ): List<K> {
        val available = eligible.distinct().filterNot { it in stopped }
        val primary = listOfNotNull(current?.takeIf { it in available })
        if (!allowExtras || current == null) return primary
        val others = available.filterNot { it == current }
        if (initialWarmup) return primary + others
        return primary + when (this) {
            MEMORY -> emptyList()
            BALANCED -> listOfNotNull(recent.firstOrNull { it in others })
            FAST -> others
        }
    }
}

/**
 * Main-thread-confined state machine. K is an exact, generation-bound handle, not a process name.
 * Protection is evaluated before quota; loss of protection starts a new idle interval. A newer
 * generation never inherits the deadline of an older one, even when it has the same runtime ID.
 */
class AgentResidency<K : Any> {
    data class Candidate<K : Any>(val key: K, val focused: Boolean, val protected: Boolean)
    data class Plan<K : Any>(val due: List<K>, val nextAtMs: Long?)
    private data class Lease(var lastUse: Long, var idleSince: Long? = null, var retryAt: Long? = null)
    private val leases = mutableMapOf<K, Lease>()
    private var order = 0L
    private var previousBackground: Long? = null
    private var wasUnderPressure = false
    private var lastMode = AppRuntimeStrategy.BALANCED

    fun recheck(
        now: Long,
        mode: AppRuntimeStrategy,
        backgroundSince: Long?,
        pressure: Boolean,
        candidates: List<Candidate<K>>,
        startupWindowUntilMs: Long? = null,
    ): Plan<K> {
        val resumed = previousBackground != null && backgroundSince == null
        val modeChanged = mode != lastMode
        lastMode = mode
        leases.keys.retainAll(candidates.mapTo(mutableSetOf()) { it.key })
        val idle = mutableListOf<Pair<K, Lease>>()
        val expired = mutableSetOf<K>()
        for ((key, focused, protected) in candidates) {
            val lease = leases.getOrPut(key) { Lease(++order) }
            if (focused) lease.lastUse = ++order
            if (protected || (focused && backgroundSince == null)) {
                lease.idleSince = null
                lease.retryAt = null
                continue
            }
            if (lease.idleSince == null) lease.idleSince = now
            if (modeChanged || previousBackground != backgroundSince || (pressure && !wasUnderPressure)) lease.retryAt = null
            if (resumed && now >= maxOf(lease.idleSince!!, previousBackground!!) + mode.backgroundGraceMs) {
                expired += key
            }
            idle += key to lease
        }
        wasUnderPressure = pressure
        previousBackground = backgroundSince
        val inStartupWindow = startupWindowUntilMs != null && now < startupWindowUntilMs && backgroundSince == null && !pressure
        // Memory saver has a grace period (not a zero-length LRU); it has no long-lived spare slot.
        // During the initial startup selection window, keep all prewarmed spares alive until the
        // window expires or the user commits a model selection.
        val overflow = if (mode == AppRuntimeStrategy.BALANCED && !inStartupWindow) {
            idle.sortedByDescending { it.second.lastUse }.drop(checkNotNull(mode.idleLimit)).map { it.first }.toSet()
        } else emptySet()
        val due = mutableListOf<K>()
        var next: Long? = null
        for ((key, lease) in idle.sortedBy { it.second.lastUse }) {
            val since = checkNotNull(lease.idleSince)
            val deadline = when {
                pressure || key in expired || key in overflow -> now
                backgroundSince != null -> maxOf(since, backgroundSince) + mode.backgroundGraceMs
                else -> {
                    val normal = mode.foregroundGraceMs?.let { since + it } ?: continue
                    if (inStartupWindow) maxOf(normal, startupWindowUntilMs!!) else normal
                }
            }
            val at = maxOf(deadline, lease.retryAt ?: 0L)
            if (at <= now) due += key else next = minOf(next ?: at, at)
        }
        if (inStartupWindow && mode == AppRuntimeStrategy.BALANCED && idle.size > checkNotNull(mode.idleLimit)) {
            next = minOf(next ?: startupWindowUntilMs!!, startupWindowUntilMs!!)
        }
        return Plan(due, next)
    }

    /** A raced admission or native veto is not a successful stop. Back off, never busy-spin. */
    fun deferred(key: K, now: Long) {
        leases[key]?.retryAt = now + 30_000L
    }
}
