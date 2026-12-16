package ai.antigem.ui.ide

import org.junit.Assert.*
import org.junit.Test

class EditorWorkspaceResumeTest {
    @Test fun validatesProjectRelativeBookmarks() {
        assertEquals("src/main/Foo.kt", EditorBookmark.checked("src/main/Foo.kt", 24, 2)?.relative)
        listOf("", "/etc/hosts", "../outside", "src/../outside", "src//file", "a\\b", "content://file", "a\nfile")
            .forEach { assertNull(it, EditorBookmark.checked(it, 1, 1)) }
        assertNull(EditorBookmark.checked("src/main/Foo.kt", 0, 1))
    }

    @Test fun sameProcessRecreationRestoresOnlyTheRetainedBookmarkTab() {
        assertTrue(canRestoreRetainedEditorTab(false, "same", "same"))
        assertFalse(canRestoreRetainedEditorTab(false, "other", "same"))
        assertFalse(canRestoreRetainedEditorTab(false, "same", null))
        assertFalse(canRestoreRetainedEditorTab(true, "same", "same"))
    }

    @Test fun explicitNavigationOrNonmatchingScopeDoesNotRestore() {
        assertTrue(mayRestoreEditorBookmark(true, null, null, false))
        assertFalse(mayRestoreEditorBookmark(false, null, null, false))
        assertFalse(mayRestoreEditorBookmark(true, "newly-opened", null, false))
        assertFalse(mayRestoreEditorBookmark(true, null, null, true))
        assertFalse(mayRestoreEditorBookmark(true, "old", "old", true))
        assertTrue(mayRestoreEditorBookmark(true, "old", "old", false))
    }
}
