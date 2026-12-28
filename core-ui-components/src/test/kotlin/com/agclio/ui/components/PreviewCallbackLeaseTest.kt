package com.agclio.ui.components

import org.junit.Assert.*
import org.junit.Test

class PreviewCallbackLeaseTest {
    @Test fun lateOldHostCallbackCannotResizeNewHostOfSameDocument() {
        val lease = PreviewCallbackLease()
        lease.bindDocument("one")
        val queued = checkNotNull(lease.capture("one"))
        lease.invalidateHost()
        assertFalse(lease.isCurrent(queued))
        assertNull(lease.capture("one"))
        lease.bindDocument("one")
        assertTrue(lease.isCurrent(checkNotNull(lease.capture("one"))))
    }

    @Test fun oldDocumentCannotPostIntoNewDocument() {
        val lease = PreviewCallbackLease()
        lease.bindDocument("one")
        val queued = checkNotNull(lease.capture("one"))
        lease.bindDocument("two")
        assertFalse(lease.isCurrent(queued))
        assertNull(lease.capture("one"))
        val current = checkNotNull(lease.capture("two"))
        lease.bindDocument("two")
        assertTrue(lease.isCurrent(current))
    }
}
