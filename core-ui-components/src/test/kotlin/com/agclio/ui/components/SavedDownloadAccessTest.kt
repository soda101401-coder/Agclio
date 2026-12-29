package com.agclio.ui.components

import java.io.FileNotFoundException
import org.junit.Assert.*
import org.junit.Test

class SavedDownloadAccessTest {
    @Test fun onlyConfirmedAbsenceClearsReceipt() {
        assertEquals(SavedDownloadAccess.READABLE, classifySavedDownload({ true }, { error("Not an existence scan") }))
        assertEquals(SavedDownloadAccess.MISSING, classifySavedDownload({ throw FileNotFoundException() }, { true }))
        assertEquals(SavedDownloadAccess.UNAVAILABLE, classifySavedDownload({ throw FileNotFoundException() }, { false }))
        assertEquals(SavedDownloadAccess.UNAVAILABLE, classifySavedDownload({ throw SecurityException() }, { error("No probe for denied permission") }))
        assertEquals(SavedDownloadAccess.UNAVAILABLE, classifySavedDownload({ throw FileNotFoundException() }, { throw SecurityException() }))
        assertEquals(SavedDownloadAccess.UNAVAILABLE, classifySavedDownload({ false }, { error("Provider unavailable") }))
    }
}
