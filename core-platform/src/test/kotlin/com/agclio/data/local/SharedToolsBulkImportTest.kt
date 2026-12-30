package com.agclio.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class SharedToolsBulkImportTest {
    @Test fun bulkImportPreservesCompatibleExternalAndNativeToolsInSelectedEnvironment() {
        val target = "app:linux:one"
        val external = SharedTools.EnvToolStatus(target, "node", true, "/usr/bin/node", null, true, false)
        val incompatible = external.copy(toolId = "python", compatible = false)
        val other = external.copy(environmentId = "app:linux:two", toolId = "bun")
        val managed = external.copy(toolId = "uv", version = "0.10", managedImport = true)
        assertEquals(listOf(SharedTool.PYTHON, SharedTool.BUN),
            missingPortableImports(listOf(SharedTool.NODE, SharedTool.PYTHON, SharedTool.BUN, SharedTool.UV),
                listOf(external, incompatible, other, managed), target))
    }
}
