package com.agclio.ui.team

/** Read without monopolizing the room store lock. A newer local/remote publication wins. */
internal fun <K, V : Any> loadMissingDotHistory(
    lock: Any,
    cache: MutableMap<K, V>,
    key: K,
    isCurrent: () -> Boolean,
    read: () -> V,
) {
    if (synchronized(lock) { !isCurrent() || key in cache }) return
    val loaded = read()
    synchronized(lock) {
        if (isCurrent() && key !in cache) cache[key] = loaded
    }
}
