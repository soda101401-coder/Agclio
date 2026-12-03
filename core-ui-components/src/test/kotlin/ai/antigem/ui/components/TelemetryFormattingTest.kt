package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class TelemetryFormattingTest {
    @Test
    fun durationPreservesExistingThresholdsAndMissingValuePolicies() {
        assertEquals("0 毫秒", formatTelemetryDuration(0))
        assertEquals("未知", formatTelemetryDuration(0, unknownNonPositive = true))
        assertEquals("未知", formatTelemetryDuration(-1, unknownNonPositive = true))
        assertEquals("999 毫秒", formatTelemetryDuration(999))
        assertEquals("1.5 秒", formatTelemetryDuration(1500))
        assertEquals("10 秒", formatTelemetryDuration(10999))
        assertEquals("1 分 1 秒", formatTelemetryDuration(61000))
    }

    @Test
    fun absentTelemetryTimeRemainsEmpty() {
        assertEquals("", formatTelemetryTime(0))
        assertEquals("", formatTelemetryTime(-1))
    }
}
