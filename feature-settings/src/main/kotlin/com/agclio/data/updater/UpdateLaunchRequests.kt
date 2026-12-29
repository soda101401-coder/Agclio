package com.agclio.data.updater

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

/** A cold launch and singleTask re-delivery use the same foreground check owner. */
class UpdateLaunchRequests {
    data class Request(val explicit: Boolean, val token: String? = null)

    private val channel = Channel<Request>(Channel.CONFLATED)
    val requests: ReceiveChannel<Request> get() = channel

    var handledToken: String? = null
        private set
    var pendingToken: String? = null
        private set

    fun restore(handled: String?, pending: String?) {
        handledToken = handled
        if (pending != null && pending != handled) {
            pendingToken = pending
            channel.trySend(Request(true, pending))
        }
    }

    fun open(action: String?, requestToken: String?): Boolean {
        if (action != OPEN_ACTION) return false
        // Saved instance state distinguishes a replayed Intent from a new
        // notification delivered while the Activity/process was absent.
        val token = requestToken ?: OPEN_ACTION
        if (token != handledToken && token != pendingToken) {
            pendingToken = token
            channel.trySend(Request(true, token))
        }
        return true
    }

    fun normalLaunch() {
        if (pendingToken == null) channel.trySend(Request(false))
    }

    fun complete(request: Request) {
        if (!request.explicit) return
        handledToken = request.token
        if (pendingToken == request.token) pendingToken = null
    }

    companion object {
        const val OPEN_ACTION = "com.agclio.action.OPEN_APP_UPDATE"
        const val EXTRA_REQUEST_TOKEN = "com.agclio.extra.APP_UPDATE_REQUEST"
        fun shouldCheck(explicit: Boolean, intervalHours: Int): Boolean = explicit || intervalHours > 0
    }
}
