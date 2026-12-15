package ai.antigem.ui.claude

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeHooksEditorTest {

    @Test
    fun parsesEmptyAndNonObjectInputsAsEmptyList() {
        assertEquals(emptyList<ClaudeHookRule>(), parseClaudeHooksJson(null))
        assertEquals(emptyList<ClaudeHookRule>(), parseClaudeHooksJson(JsonNull))
        assertEquals(emptyList<ClaudeHookRule>(), parseClaudeHooksJson(JsonPrimitive("invalid")))
        assertEquals(emptyList<ClaudeHookRule>(), parseClaudeHooksJson(JsonArray(emptyList())))
        assertEquals(emptyList<ClaudeHookRule>(), parseClaudeHooksJson(JsonObject(emptyMap())))
        assertEquals(JsonObject(emptyMap()), buildClaudeHooksJson(emptyList()))
    }

    @Test
    fun parsesAndBuildsMultiEventRulesWithMatcherAndTimeout() {
        val raw = Json.parseToJsonElement(
            """
            {
              "PreToolUse": [
                {
                  "matcher": "Bash|Edit",
                  "hooks": [
                    { "type": "command", "command": "echo pre-check", "timeout": 30 },
                    { "type": "command", "command": "echo second-check" }
                  ]
                }
              ],
              "Stop": [
                {
                  "hooks": [
                    { "type": "command", "command": "notify-send done", "timeout": 10 }
                  ]
                }
              ]
            }
            """.trimIndent()
        )

        val parsed = parseClaudeHooksJson(raw)
        assertEquals(3, parsed.size)

        assertEquals("PreToolUse", parsed[0].event)
        assertEquals("Bash|Edit", parsed[0].matcher)
        assertEquals("echo pre-check", parsed[0].command)
        assertEquals(30, parsed[0].timeoutSeconds)

        assertEquals("PreToolUse", parsed[1].event)
        assertEquals("Bash|Edit", parsed[1].matcher)
        assertEquals("echo second-check", parsed[1].command)
        assertNull(parsed[1].timeoutSeconds)

        assertEquals("Stop", parsed[2].event)
        assertEquals("", parsed[2].matcher)
        assertEquals("notify-send done", parsed[2].command)
        assertEquals(10, parsed[2].timeoutSeconds)

        val rebuilt = buildClaudeHooksJson(parsed)
        val preBlocks = rebuilt["PreToolUse"]!!.jsonArray
        assertEquals(1, preBlocks.size)
        val preBlock = preBlocks[0].jsonObject
        assertEquals("Bash|Edit", preBlock["matcher"]?.jsonPrimitive?.contentOrNull)
        val preHooks = preBlock["hooks"]!!.jsonArray
        assertEquals(2, preHooks.size)
        assertEquals("command", preHooks[0].jsonObject["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("echo pre-check", preHooks[0].jsonObject["command"]?.jsonPrimitive?.contentOrNull)
        assertEquals(30, preHooks[0].jsonObject["timeout"]?.jsonPrimitive?.intOrNull)
        assertFalse(preHooks[1].jsonObject.containsKey("timeout"))

        val stopBlock = rebuilt["Stop"]!!.jsonArray[0].jsonObject
        assertFalse(stopBlock.containsKey("matcher"))
        assertEquals(10, stopBlock["hooks"]!!.jsonArray[0].jsonObject["timeout"]?.jsonPrimitive?.intOrNull)

        // Round-trip parses identically
        assertEquals(
            parsed.map { it.copy(id = "") },
            parseClaudeHooksJson(rebuilt).map { it.copy(id = "") },
        )
    }

    @Test
    fun preservesCustomEventsNonCommandHooksAndUnknownFieldsOnRoundTrip() {
        val existing = Json.parseToJsonElement(
            """
            {
              "PreToolUse": [
                {
                  "matcher": "Bash",
                  "customMeta": "keep-me",
                  "hooks": [
                    { "type": "command", "command": "echo old", "timeout": 15 },
                    { "type": "prompt", "prompt": "Check safety before running" }
                  ]
                }
              ],
              "PostToolUse": [
                {
                  "matcher": "Write",
                  "hooks": [
                    { "type": "http", "url": "https://example.com/hook" }
                  ]
                }
              ],
              "CustomLifecycleEvent": [
                {
                  "matcher": "MyTool",
                  "hooks": [
                    { "type": "command", "command": "echo custom-event" }
                  ]
                }
              ],
              "unknownTopLevel": "keep-top"
            }
            """.trimIndent()
        ).jsonObject

        val parsed = parseClaudeHooksJson(existing)
        // Only command hooks are exposed as editable rules, including CustomLifecycleEvent
        assertEquals(2, parsed.size)
        assertEquals("PreToolUse", parsed[0].event)
        assertEquals("CustomLifecycleEvent", parsed[1].event)
        assertTrue(hasPreservedNonCommandEntries(existing))

        // Edit the PreToolUse command hook and add a new Notification hook
        val edited = listOf(
            parsed[0].copy(command = "echo updated", timeoutSeconds = 45),
            parsed[1],
            ClaudeHookRule(
                id = "new-1",
                event = "Notification",
                matcher = "",
                command = "echo notify",
                timeoutSeconds = null,
            ),
        )

        val rebuilt = buildClaudeHooksJson(edited, existing = existing)

        // 1. PreToolUse keeps customMeta + updated command + preserved prompt hook
        val preBlock = rebuilt["PreToolUse"]!!.jsonArray[0].jsonObject
        assertEquals("keep-me", preBlock["customMeta"]?.jsonPrimitive?.contentOrNull)
        val preHooks = preBlock["hooks"]!!.jsonArray
        assertEquals(2, preHooks.size)
        assertEquals("echo updated", preHooks[0].jsonObject["command"]?.jsonPrimitive?.contentOrNull)
        assertEquals(45, preHooks[0].jsonObject["timeout"]?.jsonPrimitive?.intOrNull)
        assertEquals("prompt", preHooks[1].jsonObject["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals("Check safety before running", preHooks[1].jsonObject["prompt"]?.jsonPrimitive?.contentOrNull)

        // 2. PostToolUse http hook is preserved untouched
        val postBlock = rebuilt["PostToolUse"]!!.jsonArray[0].jsonObject
        assertEquals("Write", postBlock["matcher"]?.jsonPrimitive?.contentOrNull)
        assertEquals("http", postBlock["hooks"]!!.jsonArray[0].jsonObject["type"]?.jsonPrimitive?.contentOrNull)

        // 3. CustomLifecycleEvent round-trips cleanly
        val customBlock = rebuilt["CustomLifecycleEvent"]!!.jsonArray[0].jsonObject
        assertEquals("MyTool", customBlock["matcher"]?.jsonPrimitive?.contentOrNull)
        assertEquals("echo custom-event", customBlock["hooks"]!!.jsonArray[0].jsonObject["command"]?.jsonPrimitive?.contentOrNull)

        // 4. Unknown top-level non-array field preserved
        assertEquals("keep-top", rebuilt["unknownTopLevel"]?.jsonPrimitive?.contentOrNull)

        // 5. Newly added Notification event emitted cleanly
        val notifyBlock = rebuilt["Notification"]!!.jsonArray[0].jsonObject
        assertEquals("echo notify", notifyBlock["hooks"]!!.jsonArray[0].jsonObject["command"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun deletingAllCommandHooksStillPreservesNonCommandHooksAndDropsEmptyEvents() {
        val existing = Json.parseToJsonElement(
            """
            {
              "PreToolUse": [
                {
                  "matcher": "Bash",
                  "hooks": [
                    { "type": "command", "command": "echo remove-me" },
                    { "type": "prompt", "prompt": "Keep prompt hook" }
                  ]
                }
              ],
              "Stop": [
                {
                  "hooks": [
                    { "type": "command", "command": "echo remove-stop" }
                  ]
                }
              ]
            }
            """.trimIndent()
        ).jsonObject

        val rebuilt = buildClaudeHooksJson(emptyList(), existing = existing)

        assertTrue(rebuilt.containsKey("PreToolUse"))
        val remainingHooks = rebuilt["PreToolUse"]!!.jsonArray[0].jsonObject["hooks"]!!.jsonArray
        assertEquals(1, remainingHooks.size)
        assertEquals("prompt", remainingHooks[0].jsonObject["type"]?.jsonPrimitive?.contentOrNull)

        // Stop had only a command hook, so removing all command hooks cleanly drops the empty Stop key
        assertFalse(rebuilt.containsKey("Stop"))
    }
}
