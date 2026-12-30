package com.agclio.data.local

/** Foreground admission is based on the existing process/owner receipt. An
 * unresponsive version endpoint is not proof of process exit or permission
 * to shut down a live owner. The ordinary reattach path handles missing owners. */
internal inline fun <T> reconcileForegroundOwner(
    owner: T?,
    processExited: (T) -> Boolean,
    onMissingOrExited: (T?) -> Unit,
    onOwned: (T) -> Unit,
) {
    if (owner == null || processExited(owner)) onMissingOrExited(owner)
    else onOwned(owner)
}

/** The idle receipt can release/retire the Bridge only in background. Keep
 * the existing wake maintenance tick, but don't perform a foreground RPC. */
internal inline fun <T> readBackgroundIdleReceipt(foreground: Boolean, read: () -> T): T? =
    if (foreground) null else read()
