package com.agclio.ui.team

import org.junit.Assert.*
import org.junit.Test

class TeamDotPersonaPresetTest {
    private val first = "温和直诚。示例：我能理解，也有个不同看法。"
    private val second = "极简。示例：我选第二个，更清楚。"
    private val known = listOf(first, second)

    @Test fun blankAndUneditedTemplateCanBeSelectedOrReplaced() {
        assertEquals(first, personaDraftWithPreset("", first, known))
        assertEquals(second, personaDraftWithPreset(first, second, known))
        assertEquals(first, personaDraftWithPreset(first, first, known))
    }

    @Test fun modifiedOrCustomPersonaRemainsIntactAndDoesNotDuplicateSameTemplate() {
        val authored = "$first\n请保留我自己的口吻。"
        val combined = "$authored\n\n$second"
        assertEquals(combined, personaDraftWithPreset(authored, second, known))
        assertEquals(combined, personaDraftWithPreset(combined, second, known))
        assertEquals("custom\n\n$first", personaDraftWithPreset("custom", first, known))
        val multiple = "custom\n\n$first\n\n$second"
        assertEquals(multiple, personaDraftWithPreset(multiple, first, known))
    }

    @Test fun overflowNeedsExplicitReplacementInsteadOfTruncating() {
        val current = "甲".repeat(599)
        assertNull(personaDraftWithPreset(current, first, known))
        assertNull(personaDraftWithPreset("", "甲".repeat(601), known))
        assertEquals("a\n\n$first", personaDraftWithPreset("a", first, known, maxChars = first.length + 3))
    }
}
