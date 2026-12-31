package com.agclio.ui.designsystem

import androidx.compose.ui.Modifier
import androidx.compose.runtime.State
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DsBorderTest {
    @Test fun tallExecutionCardKeepsSameHairlineAsNormalCard() {
        // Reported Canvas allocation: Alpha8 bounds of 1032 x 229431 pixels.
        val width = 1032f
        val height = 229431f
        assertEquals(236772792L, width.toLong() * height.toLong())
        assertEquals(dsBorderStrokePx(0.75f, 64f), dsBorderStrokePx(0.75f, minOf(width, height)))
        assertEquals(1f, dsBorderStrokePx(0.75f, width)!!, 0f)
    }

    @Test fun hairlinePixelRoundingAndSmallShapeFillAreRetained() {
        assertEquals(1f, dsBorderStrokePx(0f, 24f)!!, 0f)
        assertEquals(2f, dsBorderStrokePx(1.1f, 24f)!!, 0f)
        assertEquals(3f, dsBorderStrokePx(100f, 5f)!!, 0f)
        assertTrue(dsBorderStrokePx(100f, 5f)!! * 2f > 5f)
        assertNull(dsBorderStrokePx(-1f, 30f))
        assertNull(dsBorderStrokePx(1f, 0f))
    }

    @Test fun animatedBorderDoesNotReadAnimationValuesWhileBuildingModifier() {
        var widthReads = 0
        var colorReads = 0
        val width = object : State<androidx.compose.ui.unit.Dp> {
            override val value get() = 1.5.dp.also { widthReads++ }
        }
        val color = object : State<Color> {
            override val value get() = Color.Red.also { colorReads++ }
        }
        Modifier.dsBorder(width = width, color = color, shape = DsSquircleShape(14.dp))
        assertEquals(0, widthReads)
        assertEquals(0, colorReads)
    }

    @Test fun transparentBorderAddsNoDrawingModifier() {
        val original = Modifier
        assertSame(original, original.dsBorder(0.75.dp, Color.Transparent, DsSquircleShape(14.dp)))
        assertSame(original, original.dsBorder(null, DsSquircleShape(14.dp)))
    }
}
