package ai.antigem.data.local

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DshExdevSelectionTest {
    @Test fun selectionMustMatchTheImportedGeneration() {
        val version = DshExdevPreview.VERSION
        val binary = "/root/.local/share/agclio/cli/dsh/$version/generation/package/bin/dsh"
        val alias = SharedTools.EnvToolStatus(
            environmentId = "app:linux:debian", toolId = "dsh", installed = true,
            path = binary, version = version, compatible = true, managedImport = true,
        )
        fun selected(status: SharedTools.EnvToolStatus) = DshExdevPreview.matchesSelection(status, version, binary)
        assertTrue(selected(alias))
        assertFalse(selected(alias.copy(path = binary.replace("generation", "other"))))
        assertFalse(selected(alias.copy(version = DshExdevPreview.UPSTREAM)))
        assertFalse(selected(alias.copy(managedImport = false)))
        assertFalse(selected(alias.copy(installed = false)))
        assertFalse(selected(alias.copy(compatible = false)))
    }
}
