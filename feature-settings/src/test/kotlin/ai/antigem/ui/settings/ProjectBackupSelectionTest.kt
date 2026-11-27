package ai.antigem.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectBackupSelectionTest {
    private val root = "/home/projects"
    private val a = "$root/app"
    private val deep = "$a/module"
    private val b = "$root/other"
    private val separate = "/home/projects-old"
    private val available = setOf(root, a, deep, b, separate)

    @Test
    fun selectingParentIncludesAllDescendantsWithoutDuplicateArchiveRoots() {
        val selected = toggleBackupSelection(available, emptySet(), root)
        assertEquals(setOf(root, a, deep, b), selected)
        assertEquals(setOf(root), backupSelectionRoots(selected))
    }

    @Test
    fun deselectingDeepChildClearsCoveringAncestorsButPreservesOtherBranches() {
        val selected = toggleBackupSelection(available, available, deep)
        assertEquals(setOf(b, separate), selected)
        assertEquals(selected, backupSelectionRoots(selected))
    }

    @Test
    fun selectingChildDoesNotSilentlyReincludeParentFolder() {
        val selected = toggleBackupSelection(available, setOf(b), a)
        assertEquals(setOf(a, deep, b), selected)
        assertEquals(setOf(a, b), backupSelectionRoots(selected))
    }

    @Test
    fun deselectingParentClearsDescendantsWithoutMatchingUnrelatedPrefix() {
        assertEquals(setOf(separate), toggleBackupSelection(available, available, root))
        assertTrue(backupPathIncludes(root, a))
        assertFalse(backupPathIncludes(root, separate))
    }
}
