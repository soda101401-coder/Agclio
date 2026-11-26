package ai.antigem.data.notes

import org.junit.Assert.assertNotNull
import org.junit.Test

class NotesModuleTest {
    @Test
    fun notesMcp_isAccessibleInFeatureModule() {
        assertNotNull(NotesMcp)
        assertNotNull(NotesRepository)
    }
}
