package ai.antigem.data.remote.core

import java.util.concurrent.atomic.AtomicReference

/** Legacy remote Hub status token; local managed Hub credentials stay bound to Rust. */
internal object AgyCsrfManager {
    private val cached = AtomicReference("")

    val token: String get() = cached.get()

    fun setCachedToken(newToken: String) {
        if (newToken.isNotBlank()) cached.set(newToken)
    }

    fun clearToken() {
        cached.set("")
    }

    fun clearIfCurrent(expected: String) {
        cached.updateAndGet { current -> if (current == expected) "" else current }
    }
}
