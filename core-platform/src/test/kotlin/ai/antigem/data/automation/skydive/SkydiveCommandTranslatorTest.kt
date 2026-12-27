package ai.antigem.data.automation.skydive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkydiveCommandTranslatorTest {

    @Test
    fun mapsMacEditorChordsAndPreservesAltLeftBack() {
        assertEquals("Home", SkydiveCommandTranslator.mapMacChord("cmd+left", emptyList()))
        assertEquals("End", SkydiveCommandTranslator.mapMacChord("cmd+right", emptyList()))
        assertEquals("ctrl+Home", SkydiveCommandTranslator.mapMacChord("cmd+up", emptyList()))
        assertEquals("ctrl+shift+End", SkydiveCommandTranslator.mapMacChord("cmd+shift+down", emptyList()))
        assertEquals("ctrl+Right", SkydiveCommandTranslator.mapMacChord("option+right", emptyList()))
        assertEquals("ctrl+z", SkydiveCommandTranslator.mapMacChord("cmd+z", emptyList()))
        assertEquals("ctrl+shift+z", SkydiveCommandTranslator.mapMacChord("cmd+shift+z", emptyList()))
        assertEquals("BackSpace", SkydiveCommandTranslator.mapMacChord("delete", emptyList()))
        assertEquals("Delete", SkydiveCommandTranslator.mapMacChord("forward_delete", emptyList()))

        val translator = SkydiveCommandTranslator()
        translator.recordFrame(generation = 1L, ntpMs = 1000L, width = 540, height = 1200)
        val res = translator.processCommandBatch(
            JSONArray().put(
                JSONObject()
                    .put("op", "ready")
                    .put("command_id", "c1")
                    .put("input_video_capture_ntp_ms", 1000L)
                    .put("command", JSONObject().put("type", "computer.press").put("key", "alt+left")),
            ),
        )
        assertEquals(1, res.size)
        val action = res[0].action as SkydiveCommandTranslator.Action.PressKey
        assertEquals("alt+left", action.key)
    }

    @Test
    fun guardedSelectAllDeleteTypeSequenceTracksSelectionFlags() {
        val translator = SkydiveCommandTranslator()
        translator.recordFrame(generation = 1L, ntpMs = 2000L, width = 540, height = 1200)
        val batch = JSONArray()
            .put(ready("c1", 2000L, JSONObject().put("type", "computer.hotkey").put("name", "select_all")))
            .put(ready("c2", 2000L, JSONObject().put("type", "computer.press").put("key", "backspace")))
            .put(ready("c3", 2000L, JSONObject().put("type", "computer.text").put("text", "你好 Agclio")))

        val out = translator.processCommandBatch(batch)
        assertEquals(3, out.size)
        val k1 = out[0].action as SkydiveCommandTranslator.Action.PressKey
        assertEquals("ctrl+a", k1.key)
        assertEquals(false, k1.requireSelection)

        val k2 = out[1].action as SkydiveCommandTranslator.Action.PressKey
        assertEquals("BackSpace", k2.key)
        assertEquals(true, k2.requireSelection)

        val t3 = out[2].action as SkydiveCommandTranslator.Action.TypeText
        assertEquals("你好 Agclio", t3.text)
        assertEquals(true, t3.requireSelection)
        assertEquals(true, t3.afterDelete)
    }

    @Test
    fun deduplicatesSameFrameScrollAndRejectsStaleFrames() {
        val translator = SkydiveCommandTranslator()
        translator.recordFrame(generation = 1L, ntpMs = 3000L, width = 540, height = 1200)
        val batch = JSONArray()
            .put(ready("s1", 3000L, JSONObject().put("type", "computer.scroll").put("dx", 0).put("dy", -600)))
            .put(ready("s2", 3000L, JSONObject().put("type", "computer.scroll").put("dx", 0).put("dy", -600)))
            .put(ready("stale", 1111L, JSONObject().put("type", "computer.click").put("button", "left")))

        val out = translator.processCommandBatch(batch)
        assertEquals(3, out.size)
        assertTrue(out[0].action is SkydiveCommandTranslator.Action.ScrollSwipe)
        assertNull(out[1].action)
        assertEquals("skipped", out[1].status)
        assertEquals("stale_context", out[1].code)
        assertNull(out[2].action)
        assertEquals("skipped", out[2].status)
    }

    @Test
    fun supportsDoubleTapAndInkDecoding() {
        var clock = 10_000L
        val translator = SkydiveCommandTranslator { clock }
        translator.recordFrame(generation = 2L, ntpMs = 4000L, width = 540, height = 1200)
        val batch = JSONArray()
            .put(
                ready(
                    "m1",
                    4000L,
                    JSONObject()
                        .put("type", "computer.move")
                        .put("x", JSONObject().put("absolute", 200))
                        .put("y", JSONObject().put("absolute", 400)),
                ),
            )
            .put(ready("k1", 4000L, JSONObject().put("type", "computer.click").put("button", "left")))
            .put(ready("k2", 4000L, JSONObject().put("type", "computer.click").put("button", "left")))
            .put(
                ready(
                    "ink1",
                    4000L,
                    JSONObject()
                        .put("type", "computer.ink")
                        .put("tool", "pen2")
                        .put("color", "red")
                        .put("points", JSONArray().put("10,20").put("100,200")),
                ),
            )
        clock += 80L
        val out = translator.processCommandBatch(batch)
        assertEquals(4, out.size)
        assertTrue(out[1].action is SkydiveCommandTranslator.Action.Click)
        assertTrue(out[2].action is SkydiveCommandTranslator.Action.Click)
        val ink = out[3].action as SkydiveCommandTranslator.Action.InkDraw
        assertEquals("red", ink.color)
        assertEquals(4, ink.xy.size)
        assertNotNull(ink)
    }

    private fun ready(id: String, stamp: Long, command: JSONObject) = JSONObject()
        .put("op", "ready")
        .put("command_id", id)
        .put("input_video_capture_ntp_ms", stamp)
        .put("command", command)
}
