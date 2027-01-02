package com.agclio.data.local

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class GuestExecutableBatchTest {
    @Test fun partialAndEmptySuccessfulBatchPreserveLookupSemantics() {
        val names = setOf("node", "npm", "pnpm", "sh")
        val result = decodeGuestExecutableBatch("node\t/usr/bin/node\nnpm\tbin/npm\nsh\tsh\n".toByteArray(), names, "/work")
        assertEquals(mapOf("node" to "/usr/bin/node", "npm" to "/work/bin/npm"), result)
        assertTrue(decodeGuestExecutableBatch(ByteArray(0), names, "/work").isEmpty())
    }

    @Test fun malformedOrTruncatedOutputIsNotMissingTool() {
        val names = setOf("node", "npm")
        for (bytes in listOf("node\t/usr/bin/node".toByteArray(), "unexpected\t/bin/node\n".toByteArray(),
                            "node\t/bin/node\nnode\t/other/node\n".toByteArray(), ByteArray(65537))) {
            assertTrue(runCatching { decodeGuestExecutableBatch(bytes, names, "/work") }.exceptionOrNull() is IOException)
        }
    }
}
