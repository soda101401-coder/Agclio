package com.agclio.data.session

import com.agclio.data.agent.AgentControlCategory
import com.agclio.data.agent.AgentControlPlacement
import com.agclio.data.agent.AgentControlType
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpSessionControlWireTest {
    private fun choice(value: String, name: String) = buildJsonObject {
        put("value", value)
        put("name", name)
    }

    private fun snapshot(
        configOptions: List<ConfigOption>,
        nativeExt: kotlinx.serialization.json.JsonElement = kotlinx.serialization.json.JsonNull,
    ) = SessionSnapshot(
        key = SessionKey("work", ProviderId.ACP, "chat-1"),
        configOptions = configOptions,
        nativeExt = nativeExt,
    )

    @Test
    fun ordinaryAcpApprovalKeepsTheRustMcpPreviewAndNativeChoices() {
        val request = ApprovalItem(
            requestId = "1", kind = "acp_permission", title = "MCP Tool video_session",
            preview = "agclio-video / video_session (action: list)",
            payload = buildJsonObject {
                put("params", buildJsonObject {
                    put("toolCall", buildJsonObject { put("title", "MCP Tool video_session") })
                    put("options", buildJsonArray {
                        add(buildJsonObject { put("optionId", "allow"); put("name", "Allow"); put("kind", "allow_once") })
                        add(buildJsonObject { put("optionId", "deny"); put("name", "Deny"); put("kind", "reject_once") })
                    })
                })
            },
        )
        val approval = checkNotNull(request.toAcpPermission())
        assertEquals("agclio-video / video_session (action: list)", approval.preview)
        assertEquals(listOf("allow", "deny"), approval.choices.map { it.id })
        assertEquals("deny", approval.denyId)
    }

    @Test
    fun rustProjectedLegacyOptionsKeepTheActualProtocolMethod() {
        val snap=snapshot(listOf(
            ConfigOption("session/set_model","model","Model",value=JsonPrimitive("m1"),choices=listOf(choice("m1","Model 1"),choice("m2","Model 2"))),
            ConfigOption("session/set_mode","mode","Mode",value=JsonPrimitive("ask"),choices=listOf(choice("ask","Ask"),choice("code","Code"))),
        ))
        val options=snap.acpSessionOptions()
        assertEquals(buildJsonObject { put("modelId","m2") },options[0].patch("m2"))
        assertEquals(buildJsonObject { put("modeId","code") },options[1].patch("code"))
    }

    @Test
    fun legacyModesStillProjectWhenConfigOptionsContainModelAndReasoning() {
        val snap = snapshot(
            configOptions = listOf(
                ConfigOption(
                    id = "model",
                    category = "model",
                    label = "Model",
                    value = JsonPrimitive("m1"),
                    choices = listOf(choice("m1", "Model 1")),
                ),
                ConfigOption(
                    id = "thinking",
                    category = "thinking",
                    label = "Thinking",
                    value = JsonPrimitive("high"),
                    choices = listOf(choice("low", "Low"), choice("high", "High")),
                ),
            ),
            nativeExt = buildJsonObject {
                put("modes", buildJsonObject {
                    put("currentModeId", "code")
                    put("availableModes", buildJsonArray {
                        add(buildJsonObject { put("modeId", "code"); put("name", "Code") })
                        add(buildJsonObject { put("modeId", "plan"); put("name", "Plan") })
                        add(buildJsonObject { put("modeId", "ask"); put("name", "Ask") })
                    })
                })
            },
        )

        val controls = snap.acpSessionOptions().map { it.control }
        assertEquals(listOf("model", "thinking", "session/set_mode"), controls.map { it.id })
        assertEquals(AgentControlCategory.REASONING, controls[1].semantic)
        assertEquals(AgentControlPlacement.QUICK, controls[1].placement)
        assertEquals(AgentControlCategory.MODE, controls[2].semantic)
        assertEquals(AgentControlPlacement.QUICK, controls[2].placement)
        assertEquals(listOf("code", "plan", "ask"), controls[2].choices.map { it.id })
    }

    @Test
    fun legacyModesAreDeduplicatedWhenMirroredByReasoningChoices() {
        val snap = snapshot(
            configOptions = listOf(
                ConfigOption(
                    id = "reasoning",
                    category = "thought_level",
                    label = "Reasoning",
                    value = JsonPrimitive("high"),
                    choices = listOf(choice("low", "Low"), choice("high", "High")),
                ),
            ),
            nativeExt = buildJsonObject {
                put("modes", buildJsonObject {
                    put("currentModeId", "high")
                    put("availableModes", buildJsonArray {
                        add(buildJsonObject { put("modeId", "low"); put("name", "Low") })
                        add(buildJsonObject { put("modeId", "high"); put("name", "High") })
                    })
                })
            },
        )

        val controls = snap.acpSessionOptions().map { it.control }
        assertEquals(listOf("reasoning"), controls.map { it.id })
    }

    @Test
    fun presetAndThinkingKeepNativeTypesAlongsideLegacyMode() {
        val options = snapshot(listOf(
            ConfigOption("agentPreset", "mode", "Preset", JsonPrimitive("basic"),
                listOf(choice("basic", "Basic"), choice("custom", "Custom"))),
            ConfigOption("thinkingEnabled", "other", "Thinking", JsonPrimitive(true), controlType = "boolean"),
        ), buildJsonObject {
            put("modes", buildJsonObject {
                put("availableModes", buildJsonArray {
                    add(buildJsonObject { put("modeId", "plan"); put("name", "Plan") })
                })
            })
        }).acpSessionOptions()
        assertEquals(listOf(AgentControlCategory.PRESET, AgentControlCategory.REASONING, AgentControlCategory.MODE),
            options.map { it.control.semantic })
        assertEquals(JsonPrimitive("custom"), options[0].patch("custom")?.get("value"))
        assertEquals(JsonPrimitive("agentPreset"), options[0].patch("custom")?.get("configId"))
        assertEquals(JsonPrimitive(false), options[1].patch("false")?.get("value"))
        assertEquals(JsonPrimitive("plan"), options[2].patch("plan")?.get("modeId"))
    }

    @Test
    fun promotesPermissionAndLeavesSpeedInSecondaryControls() {
        val snap = snapshot(
            configOptions = listOf(
                ConfigOption(
                    id = "sandbox_mode",
                    category = "other",
                    label = "Sandbox",
                    value = JsonPrimitive("workspace"),
                    choices = listOf(choice("read-only", "Read-only"), choice("workspace", "Workspace")),
                ),
                ConfigOption(
                    id = "service_tier",
                    category = "other",
                    label = "Speed",
                    value = JsonPrimitive("fast"),
                    choices = listOf(choice("default", "Standard"), choice("fast", "Fast")),
                ),
                ConfigOption(
                    id = "web_search",
                    category = "other",
                    label = "Web Search",
                    controlType = "boolean",
                    value = JsonPrimitive(true),
                ),
            ),
        )

        val controls = snap.acpSessionOptions().map { it.control }
        assertEquals(AgentControlCategory.PERMISSION, controls[0].semantic)
        assertEquals(AgentControlPlacement.QUICK, controls[0].placement)
        assertEquals(AgentControlCategory.SPEED, controls[1].semantic)
        assertEquals(AgentControlPlacement.MORE, controls[1].placement)
        assertEquals(AgentControlCategory.OTHER, controls[2].semantic)
        assertEquals(AgentControlPlacement.MORE, controls[2].placement)
        assertEquals(AgentControlType.TOGGLE, controls[2].type)
        assertTrue(controls[2].selectedId == "true")
    }
    @Test fun workModeSelectionUsesOnlyAdvertisedNativeChoices() {
        val wanted = "agent-full-access"
        val config = ConfigOption(
            id = "mode", category = "mode", label = "Mode",
            value = JsonPrimitive("agent"),
            choices = listOf(buildJsonObject {
                put("name", "Sandbox modes")
                put("options", buildJsonArray { add(choice(wanted, "Full access")) })
            }),
        )
        val snap = snapshot(listOf(config))
        assertEquals(buildJsonObject { put("configId", "mode"); put("value", wanted) },
            snap.acpModeChange(wanted))
        assertEquals(null, snap.acpModeChange("bypassPermissions"))
        assertEquals(null, snapshot(listOf(config.copy(value = JsonPrimitive(wanted)))).acpModeChange(wanted))
    }

    @Test fun workModeSelectionUsesLegacyModeIdWhenAdvertised() {
        val ext = buildJsonObject { put("modes", buildJsonObject {
            put("currentModeId", "acceptEdits")
            put("availableModes", buildJsonArray {
                add(buildJsonObject { put("modeId", "bypassPermissions"); put("name", "Full access") })
            })
        }) }
        assertEquals(buildJsonObject { put("modeId", "bypassPermissions") },
            snapshot(emptyList(), ext).acpModeChange("bypassPermissions"))
    }


    @Test fun standardLegacyModeCatalogUsesIdButWritesModeId() {
        val ext = buildJsonObject { put("modes", buildJsonObject {
            put("currentModeId", "default")
            put("availableModes", buildJsonArray {
                add(buildJsonObject { put("id", "default"); put("name", "Default") })
                add(buildJsonObject { put("id", "bypassPermissions"); put("name", "Full access") })
                add(buildJsonObject { put("modeId", "plan"); put("name", "Plan") })
            })
        }) }
        val legacy = snapshot(emptyList(), ext)
        val control = legacy.acpSessionOptions().single().control
        assertEquals(listOf("default", "bypassPermissions", "plan"), control.choices.map { it.id })
        assertEquals(buildJsonObject { put("modeId", "bypassPermissions") }, legacy.acpModeChange("bypassPermissions"))
        assertEquals(null, legacy.acpModeChange("default"))
        assertEquals(null, legacy.acpModeChange("unadvertised"))

        val modern = ConfigOption("native-mode", "mode", "Mode",
            value = JsonPrimitive("default"), choices = listOf(choice("default", "Default")))
        val modernSnapshot = snapshot(listOf(modern), ext)
        assertEquals(listOf("native-mode"), modernSnapshot.acpSessionOptions().map { it.control.id })
        assertEquals(null, modernSnapshot.acpModeChange("bypassPermissions"))
    }
}
