package com.agclio.data.local

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The public Git bridge owns one current launch binding, independent of the
 * repository. Reuse its acknowledgement only for the same host and complete
 * launch plan; different runtime selections replace (not accumulate) it.
 */
internal class GitRuntimeBindingMemo {
    private data class Bound(val host: String, val plan: String, val generation: String)
    private val mutex = Mutex()
    private var current: Bound? = null

    suspend fun resolve(host: String, plan: String, install: suspend () -> String): String = mutex.withLock {
        current?.takeIf { it.host == host && it.plan == plan }?.let { return@withLock it.generation }
        // A lost response may still have installed a different plan.
        current = null
        val generation = install()
        current = Bound(host, plan, generation)
        generation
    }

    suspend fun invalidate(host: String, generation: String) = mutex.withLock {
        if (current?.let { it.host == host && it.generation == generation } == true) current = null
    }
}
