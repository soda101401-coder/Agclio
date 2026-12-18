package ai.antigem.data.remote

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CustomSlashCommandsTest {
    // Records actually shipped at 8660d22be, before the three commands were retired.
    private val originals = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/slash-commands/8660d22be.json")).readText()
    ).jsonArray.map {
        val obj = it.jsonObject
        CustomSlashCommand(obj.getValue("name").jsonPrimitive.content, obj.getValue("description").jsonPrimitive.content,
            obj.getValue("expansion").jsonPrimitive.content, obj.getValue("pluginId").jsonPrimitive.content, obj.getValue("skill").jsonPrimitive.content)
    }
    private val seeded = originals.mapTo(mutableSetOf()) { it.name }

    @Test fun removesOnlyOriginalSeedsAndUpgradesAutomation() {
        val stored = originals.toMutableList()
        assertTrue(CustomSlashCommands.migrateStoredCommands(stored, seeded))
        assertEquals(CustomSlashCommands.DEFAULTS, stored)
        assertEquals(listOf("automation"), stored.map { it.name })
        assertFalse(CustomSlashCommands.migrateStoredCommands(stored, setOf("automation")))
    }

    @Test fun preservesEveryEditedFieldAndMarkerLookalikes() {
        val variants = originals.filter { it.name != "automation" }.flatMap {
            listOf(it.copy(name = it.name.uppercase()), it.copy(description = it.description + "!"),
                it.copy(expansion = it.expansion + "!"), it.copy(pluginId = "custom"), it.copy(skill = "mine"))
        }
        val stored = variants.toMutableList()
        assertFalse(CustomSlashCommands.migrateStoredCommands(stored, seeded))
        assertEquals(variants, stored)
    }

    @Test fun retainsSameNameWithoutSeedHistoryAndDeletedAutomationStaysDeleted() {
        val stored = originals.filter { it.name != "automation" }.toMutableList()
        val expected = stored.toList()
        assertFalse(CustomSlashCommands.migrateStoredCommands(stored, emptySet()))
        assertEquals(expected, stored)
        assertTrue(CustomSlashCommands.migrateStoredCommands(stored, setOf("mini_app", "automation")))
        assertEquals(listOf("custom_plugin", "browser_mcp"), stored.map { it.name })
    }
}
