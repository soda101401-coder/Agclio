package com.agclio.data.automation

import android.text.InputType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationFrameGuardTest {

    @Test fun frameFreshnessRejectsStaleWindowGenerationAndInvalidation() {
        val guard = AutomationFrameGuard(nowMs = { 1_000L })
        val frame = guard.recordScreenshot(
            windowGeneration = 3L,
            imageWidth = 540,
            imageHeight = 1200,
            screenWidth = 1080,
            screenHeight = 2400,
        )
        assertTrue(frame.frameId.startsWith("f"))

        val valid = guard.resolveCoordinates(
            frameId = frame.frameId,
            rawX = 270f,
            rawY = 600f,
            currentWindowGeneration = 3L,
            screenWidth = 1080,
            screenHeight = 2400,
            imageCoordinates = true,
        )
        assertTrue(valid is CoordResolution.Valid)
        valid as CoordResolution.Valid
        assertEquals(540f, valid.x, 0.01f)
        assertEquals(1200f, valid.y, 0.01f)

        val stale = guard.resolveCoordinates(
            frameId = frame.frameId,
            rawX = 270f,
            rawY = 600f,
            currentWindowGeneration = 4L,
            screenWidth = 1080,
            screenHeight = 2400,
            imageCoordinates = true,
        )
        assertTrue(stale is CoordResolution.Refused)
        assertEquals(PhoneRefusal.SCREEN_CHANGED_LOOK_AGAIN, (stale as CoordResolution.Refused).refusal)

        guard.invalidate()
        assertNull(guard.get(frame.frameId))
    }

    @Test fun dualDisplayFrameTokensNeverAliasAcrossGuards() {
        val main = AutomationFrameGuard()
        val secondary = AutomationFrameGuard()
        val a = main.recordScreenshot(3L, 540, 1200, 1080, 2400)
        val b = secondary.recordScreenshot(3L, 540, 1200, 1080, 2400)
        assertTrue(a.frameId != b.frameId)
        assertEquals(
            PhoneRefusal.SCREEN_CHANGED_LOOK_AGAIN,
            (secondary.resolveCoordinates(a.frameId, 100f, 100f, 3L, 1080, 2400, true) as CoordResolution.Refused).refusal,
        )
        assertEquals(PhoneRefusal.SCREEN_CHANGED_LOOK_AGAIN, (main.claimScroll(b.frameId, 3L, 1080, 2400) as ScrollClaim.Refused).refusal)
        assertEquals(PhoneRefusal.SCREEN_CHANGED_LOOK_AGAIN, (main.claimScroll(a.frameId, 3L, 2400, 1080) as ScrollClaim.Refused).refusal)
        assertEquals(ScrollClaim.Allowed, main.claimScroll(a.frameId, 3L, 1080, 2400))
        assertEquals(ScrollClaim.Allowed, secondary.claimScroll(b.frameId, 3L, 1080, 2400))
    }

    @Test fun compactSnapshotRemembersWhetherLabelsWereFolded() {
        val filtered = UiSnapshot.capture("scope", mapOf("e1" to "Button"), false, includeBounds = false, foldLabels = false)
        assertFalse(filtered.foldLabels)
        assertTrue(UiSnapshot.capture("scope", mapOf("e1" to "Button"), false, includeBounds = false, foldLabels = true).foldLabels)
    }

    @Test fun outOfBoundsAndMissingFrameIdAreRefused() {
        val guard = AutomationFrameGuard()
        val frame = guard.recordScreenshot(1L, 540, 1200, 1080, 2400)

        val outsideDisplay = guard.resolveCoordinates(null, 1080f, 500f, 1L, 1080, 2400)
        assertEquals(PhoneRefusal.OUT_OF_BOUNDS, (outsideDisplay as CoordResolution.Refused).refusal)

        val outsideImage = guard.resolveCoordinates(frame.frameId, 540f, 100f, 1L, 1080, 2400, imageCoordinates = true)
        assertEquals(PhoneRefusal.OUT_OF_BOUNDS, (outsideImage as CoordResolution.Refused).refusal)

        val missingFrame = guard.resolveCoordinates(null, 100f, 100f, 1L, 1080, 2400, imageCoordinates = true)
        assertEquals(PhoneRefusal.UNSUPPORTED_ACTION, (missingFrame as CoordResolution.Refused).refusal)
    }

    @Test fun duplicateScrollOnSameFrameIsRefused() {
        val guard = AutomationFrameGuard()
        val frame = guard.recordScreenshot(2L, 540, 1200, 1080, 2400)

        assertEquals(ScrollClaim.Allowed, guard.claimScroll(frame.frameId, 2L))
        val second = guard.claimScroll(frame.frameId, 2L)
        assertTrue(second is ScrollClaim.Refused)
        assertEquals(PhoneRefusal.DUPLICATE_SCROLL_ON_FRAME, (second as ScrollClaim.Refused).refusal)

        val stale = guard.claimScroll(frame.frameId, 3L)
        assertTrue(stale is ScrollClaim.Refused)
        assertEquals(PhoneRefusal.SCREEN_CHANGED_LOOK_AGAIN, (stale as ScrollClaim.Refused).refusal)
    }

    @Test fun clampedScrollSwipeKeepsOriginAndEndInsideBounds() {
        val edge = AutomationFrameGuard.clampedScrollSwipe(
            originX = 10f,
            originY = 20f,
            dx = 0f,
            dy = -600f,
            width = 1080,
            height = 2400,
        )
        assertNotNull(edge)
        edge!!
        assertTrue(edge.fromY >= 600f)
        assertTrue(edge.toY >= 0f && edge.toY < 2400f)
        assertEquals(-600f, edge.toY - edge.fromY, 0.01f)

        val oversized = AutomationFrameGuard.clampedScrollSwipe(
            originX = 500f,
            originY = 1000f,
            dx = 2000f,
            dy = 4000f,
            width = 1080,
            height = 2400,
        )
        assertNotNull(oversized)
        oversized!!
        assertTrue(oversized.fromX in 0f..1079f && oversized.toX in 0f..1079f)
        assertTrue(oversized.fromY in 0f..2399f && oversized.toY in 0f..2399f)
    }

    @Test fun uiSnapshotTracksIncludeBoundsAndHasId() {
        val scope = UiSnapshot.scope(1, "com.example", null, 120, true)
        val snap = UiSnapshot.capture(scope, mapOf("e1" to "Button \"OK\" (100,200) [0,0,200,400]"), false, includeBounds = true)
        assertTrue(snap.includeBounds)
        assertTrue(snap.hasId("e1"))
        assertFalse(snap.hasId("e2"))
        assertTrue(snap.matches("e1", "Button \"OK\" (100,200) [0,0,200,400]"))
        assertFalse(snap.matches("e1", "Button \"Cancel\" (100,200) [0,0,200,400]"))
    }

    @Test fun editorNormalizesSamsungClockUnitsMacChordsAndSurrogatePairs() {
        assertEquals(
            "12",
            normalizeEditableText(
                raw = "12, minutes",
                packageName = "com.sec.android.app.clockpackage",
                viewId = "com.sec.android.app.clockpackage:id/numberpicker_input",
                inputType = InputType.TYPE_CLASS_NUMBER,
                isShowingHint = false,
            ),
        )
        assertEquals(
            "12, minutes",
            normalizeEditableText(
                raw = "12, minutes",
                packageName = "com.other.app",
                viewId = "com.other.app:id/input",
                inputType = InputType.TYPE_CLASS_TEXT,
                isShowingHint = false,
            ),
        )
        assertEquals("", normalizeEditableText("Hint", null, null, InputType.TYPE_CLASS_TEXT, isShowingHint = true))

        assertEquals("ctrl+a", normalizeEditorChord("cmd+a"))
        assertEquals("ctrl+a", normalizeEditorChord("select_all"))
        assertEquals("ctrl+shift+z", normalizeEditorChord("cmd+shift+z"))
        assertEquals("ctrl+shift+z", normalizeEditorChord("ctrl+y"))
        assertEquals("Home", normalizeEditorChord("cmd+left"))
        assertEquals("End", normalizeEditorChord("cmd+right"))
        assertEquals("ctrl+Left", normalizeEditorChord("option+left"))
        assertEquals("alt+left", normalizeEditorChord("alt+left"))

        // "前😀后" has surrogate pair at indices 1..2; splitting at index 2 must be rejected.
        assertNull(editorReplacement("前😀后", "x", replaceExisting = false, selStart = 2, selEnd = 2, noNodeText = false))
        assertEquals("前x后", editorReplacement("前😀后", "x", replaceExisting = false, selStart = 1, selEnd = 3, noNodeText = false))
    }

    @Test fun annotationCircleClosesAndUsesTheRequestedCenterAndRadius() {
        val path = circlePath(120f, 240f, 50.0)
        assertEquals(listOf(170, 240), path.take(2))
        assertEquals(listOf(120, 290), path.drop(24).take(2))
        assertEquals(path.take(2), path.takeLast(2))
    }

    @Test fun toolCatalogExposesDragAndFrameGuardInstructions() {
        val tools = AndroidAutomation.phoneTools()
        val byName = (0 until tools.length()).associate { i ->
            val obj = tools.getJSONObject(i)
            obj.getString("name") to obj
        }
        val annotation = byName.getValue("android_annotate").getJSONObject("inputSchema")
        assertEquals("action", annotation.getJSONArray("required").getString(0))
        assertFalse(annotation.getJSONObject("properties").has("include_final_snapshot"))
        val drag = byName.getValue("android_drag")
        val dragProps = drag.getJSONObject("inputSchema").getJSONObject("properties")
        val phaseEnum = dragProps.getJSONObject("phase").getJSONArray("enum")
        val phases = (0 until phaseEnum.length()).map { phaseEnum.getString(it) }
        assertEquals(listOf("down", "move", "up", "cancel"), phases)
        assertTrue(dragProps.has("gesture_id"))
        assertTrue(dragProps.has("frame_id"))
        assertTrue(dragProps.has("image_coordinates"))
        assertFalse(dragProps.has("include_final_snapshot"))

        assertTrue(AndroidAutomation.INSTRUCTIONS.contains("frame_id"))
        assertTrue(AndroidAutomation.INSTRUCTIONS.contains("image_coordinates=true"))
        assertTrue(byName.getValue("android_get_ui_tree").getString("description").contains("android_drag"))
        val compatibilityTools = AndroidAutomation.tools()
        assertTrue((0 until compatibilityTools.length()).any { compatibilityTools.getJSONObject(it).getString("name") == "android_drag" })
        val tapProps = byName.getValue("android_tap").getJSONObject("inputSchema").getJSONObject("properties")
        assertEquals("boolean", tapProps.getJSONObject("double_tap").getString("type"))
        assertEquals("string", tapProps.getJSONObject("since_snapshot").getString("type"))
        assertEquals("boolean", tapProps.getJSONObject("include_final_screenshot").getString("type"))
        assertTrue(AndroidAutomation.INSTRUCTIONS.contains("include_final_screenshot=true"))
        assertTrue(AndroidAutomation.INSTRUCTIONS.contains("android_drag"))
        assertEquals(
            "[screen_control_paused] paused",
            refusalMessage(PhoneRefusal.SCREEN_CONTROL_PAUSED, "paused"),
        )
    }
}
