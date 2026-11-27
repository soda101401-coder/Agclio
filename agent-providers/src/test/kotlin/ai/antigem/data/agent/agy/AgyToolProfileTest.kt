package ai.antigem.data.agent.agy

import org.junit.Assert.*
import org.junit.Test

class AgyToolProfileTest {
    @Test fun emptySelectionUsesExplicitRetainedToolAndDoesNotInherit() {
        val p = AgyToolProfile()
        val yaml = p.render()
        assertTrue(yaml.contains("  - send_message\n"))
        assertTrue(yaml.contains("commandExecutionPolicy: off"))
        assertTrue(yaml.contains("inheritMcp: false"))
        assertTrue(yaml.contains("inheritCustomizations: false"))
        assertFalse(yaml.contains("  - run_command"))
        assertEquals(p, AgyToolProfile.parseManaged(yaml))
    }

    @Test fun onlySelectedNativeToolsAppear() {
        val p = AgyToolProfile(setOf(AgyNativeTool.READ, AgyNativeTool.SHELL), inheritMcp = true)
        val yaml = p.render()
        assertTrue(yaml.contains("  - view_file"))
        assertTrue(yaml.contains("  - run_command"))
        assertTrue(yaml.contains("commandExecutionPolicy: sandbox"))
        assertFalse(yaml.contains("  - replace_file_content"))
        assertEquals(p, AgyToolProfile.parseManaged(yaml.trimEnd()))
    }

    @Test fun userModifiedDefinitionIsNotOverwritten() {
        val yaml = AgyToolProfile().render()
        assertNull(AgyToolProfile.parseManaged(yaml.replace("  - send_message", "  - unknown_tool")))
        assertNull(AgyToolProfile.parseManaged(yaml + "User customization"))
    }
}
