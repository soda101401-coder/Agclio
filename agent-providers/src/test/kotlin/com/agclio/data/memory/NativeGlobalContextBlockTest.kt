package com.agclio.data.memory

import org.junit.Assert.*
import org.junit.Test

class NativeGlobalContextBlockTest {
    @Test fun previewExtractsOnlyTheActualManagedBlock() {
        val block = NativeGlobalContextBlock.START + "\r\nUser instruction\r\n" + NativeGlobalContextBlock.END
        assertEquals(block, NativeGlobalContextBlock.block("# Existing\r\n$block\r\nOther rules\r\n"))
        assertNull(NativeGlobalContextBlock.block("Unmanaged text"))
    }

    @Test fun rejectsBrokenOrRepeatedManagedMarkers() {
        assertTrue(runCatching { NativeGlobalContextBlock.block(NativeGlobalContextBlock.START) }.isFailure)
        val block = NativeGlobalContextBlock.START + "\nRule\n" + NativeGlobalContextBlock.END
        assertTrue(runCatching { NativeGlobalContextBlock.block("$block\n$block") }.isFailure)
    }
}
