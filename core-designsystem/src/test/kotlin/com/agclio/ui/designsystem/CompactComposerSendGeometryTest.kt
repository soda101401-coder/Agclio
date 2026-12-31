package com.agclio.ui.designsystem

import com.agclio.theme.AppComponentSizes
import com.agclio.theme.AppIconSizes
import org.junit.Assert.assertEquals
import org.junit.Test

class CompactComposerSendGeometryTest {
    @Test fun compactSendHasSeparateVisualAndTouchGeometry() {
        val sizes = AppComponentSizes()
        assertEquals(48f, sizes.touchTarget.value, 0f)
        assertEquals(34f, sizes.compactComposerSendButton.value, 0f)
        assertEquals(20f, AppIconSizes().md.value, 0f)
        assertEquals(7f, (sizes.touchTarget.value - sizes.compactComposerSendButton.value) / 2, 0f)
        assertEquals(0.607f, sizes.compactComposerSendButton.value / 56f, 0.001f)
        // The existing development composer button keeps its original default.
        assertEquals(36f, sizes.composerActionButton.value, 0f)
    }
}
