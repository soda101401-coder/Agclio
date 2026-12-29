package com.agclio.ui.components

import java.io.FileNotFoundException

internal enum class SavedDownloadAccess { READABLE, MISSING, UNAVAILABLE }

/** A successful, empty query after an actual not-found open confirms deletion.
 * Null/permission/error/temporary unavailability must never invalidate receipts. */
internal fun classifySavedDownload(openReadable: () -> Boolean, absent: () -> Boolean): SavedDownloadAccess {
    return try {
        if (openReadable()) SavedDownloadAccess.READABLE else SavedDownloadAccess.UNAVAILABLE
    } catch (_: FileNotFoundException) {
        try {
            if (absent()) SavedDownloadAccess.MISSING else SavedDownloadAccess.UNAVAILABLE
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            SavedDownloadAccess.UNAVAILABLE
        }
    } catch (cancelled: java.util.concurrent.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        SavedDownloadAccess.UNAVAILABLE
    }
}
