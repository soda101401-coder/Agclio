package ai.antigem.ui.unified

import ai.antigem.data.session.ConfigOption
import ai.antigem.data.session.ProviderCapabilities
import ai.antigem.data.session.ProviderControlCatalog
import ai.antigem.data.session.ProviderId
import ai.antigem.data.session.ProviderSettingsCapabilities
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedProviderSchemaTest {

    @Test
    fun `maps config options and capabilities into generic schema without provider branches`() {
        val catalog = ProviderControlCatalog(
            provider = ProviderId.CODEX,
            configOptions = listOf(
                ConfigOption(
                    id = "reasoning_effort",
                    category = "thought_level",
                    label = "Reasoning Effort",
                    value = JsonPrimitive("high"),
                    choices = listOf(
                        JsonPrimitive("low"),
                        JsonPrimitive("medium"),
                        JsonPrimitive("high"),
                    ),
                ),
                ConfigOption(
                    id = "fast_mode",
                    category = "speed",
                    label = "Fast Mode",
                    value = JsonPrimitive(true),
                    controlType = "boolean",
                ),
                ConfigOption(
                    id = "model",
                    category = "model",
                    label = "Model",
                    value = JsonPrimitive("o3"),
                    choices = listOf(
                        JsonObject(
                            mapOf(
                                "name" to JsonPrimitive("Reasoning"),
                                "options" to JsonArray(
                                    listOf(
                                        JsonObject(
                                            mapOf(
                                                "value" to JsonPrimitive("o3"),
                                                "label" to JsonPrimitive("o3"),
                                                "description" to JsonPrimitive("Deep reasoning"),
                                            )
                                        )
                                    )
                                ),
                            )
                        )
                    ),
                ),
                ConfigOption(
                    id = "custom_endpoint",
                    category = "other",
                    label = "Custom Endpoint",
                    value = JsonPrimitive("https://api.example.com"),
                ),
            ),
        )
        val caps = ProviderCapabilities(
            provider = ProviderId.CODEX,
            protocol = "codex-app-server",
            permissionModel = "approval-sandbox",
            supportsMcp = true,
            settings = ProviderSettingsCapabilities(
                supportsHooks = true,
                supportsRules = true,
                supportsMemory = true,
            ),
        )

        val schema = UnifiedProviderSchemaMapper.fromCatalog(ProviderId.CODEX, catalog, caps)

        assertEquals(2, schema.sections.size)
        assertEquals("runtime_controls", schema.sections[0].id)
        assertEquals(3, schema.sections[0].fields.size)
        assertEquals("advanced_options", schema.sections[1].id)
        assertTrue(schema.sections[1].collapsible)

        val effort = schema.sections[0].fields[0] as UnifiedSettingField.SelectField
        assertEquals(SelectDisplayStyle.SEGMENTED, effort.displayStyle)
        assertEquals("high", effort.value)

        val fast = schema.sections[0].fields[1] as UnifiedSettingField.ToggleField
        assertTrue(fast.value)

        val model = schema.sections[0].fields[2] as UnifiedSettingField.SelectField
        assertEquals(SelectDisplayStyle.SHEET, model.displayStyle)
        assertEquals("Reasoning", model.options.single().groupLabel)

        val actionCategories = schema.actions.map { it.category }.toSet()
        assertEquals(
            setOf(
                UnifiedActionCategory.MCP,
                UnifiedActionCategory.HOOKS,
                UnifiedActionCategory.RULES,
                UnifiedActionCategory.MEMORY,
            ),
            actionCategories,
        )
    }

    @Test
    fun `draft tracks dirty overrides, validates numeric bounds, and discards cleanly`() {
        val schema = UnifiedSettingsSchema(
            provider = ProviderId.CLAUDE,
            sections = listOf(
                UnifiedSettingSection(
                    id = "s1",
                    title = "Limits",
                    fields = listOf(
                        UnifiedSettingField.NumberField(
                            id = "timeout_sec",
                            label = "Timeout",
                            value = 30L,
                            min = 5L,
                            max = 600L,
                        ),
                        UnifiedSettingField.ToggleField(
                            id = "sandbox",
                            label = "Sandbox",
                            value = false,
                        ),
                    ),
                )
            ),
        )

        val initial = UnifiedSchemaDraftState(schema)
        assertFalse(initial.isDirty)
        assertTrue(initial.validationErrors.isEmpty())

        val invalid = initial.withValue("timeout_sec", 2L)
        assertTrue(invalid.isDirty)
        assertTrue(invalid.validationErrors.containsKey("timeout_sec"))

        val valid = invalid.withValue("timeout_sec", 60L).withValue("sandbox", true)
        assertTrue(valid.validationErrors.isEmpty())
        assertEquals(setOf("timeout_sec", "sandbox"), valid.dirtyJsonPatch().keys)

        val reverted = valid.withValue("timeout_sec", 30L).withValue("sandbox", false)
        assertFalse(reverted.isDirty)

        assertFalse(valid.discard().isDirty)
    }
}
