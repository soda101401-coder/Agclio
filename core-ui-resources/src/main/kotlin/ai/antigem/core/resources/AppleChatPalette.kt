package ai.antigem.core.resources

/**
 * Shared Apple-inspired semantic colors for Compose and native notifications.
 * Based on Apple's iOS/iPadOS system colors and grays; lighter-theme text and
 * selected dark accents are contrast-adjusted for Agclio's reading surfaces.
 * https://developer.apple.com/design/human-interface-guidelines/color
 */
object AppleChatPalette {
    const val STORED_PRESET = "SPECTRUM" // Retain the existing saved palette slot.

    data class Colors(
        val activity: Long, val reading: Long, val searching: Long, val execution: Long,
        val editing: Long, val collaboration: Long, val interaction: Long,
        val success: Long, val error: Long, val warning: Long, val link: Long,
        val badgeBackground: Long, val secondary: Long
    )

    private val light = Colors(
        0xFF3A3A3C, 0xFF006E77, 0xFF9625AA, 0xFF564ADE,
        0xFFB92170, 0xFF3D49B9, 0xFF006D61,
        0xFF007A2A, 0xFFC92136, 0xFFA44600, 0xFF0065D1,
        0xFFD1D1D6, 0xFF636366
    )
    private val dark = Colors(
        0xFFF2F2F7, 0xFF00D2E0, 0xFFEA8DFF, 0xFFA7AAFF,
        0xFFFF8AC4, 0xFF5CB8FF, 0xFF54DFCB,
        0xFF30D158, 0xFFFF6165, 0xFFFF9230, 0xFF5CB8FF,
        0xFF3A3A3C, 0xFFAEAEB2
    )

    fun colors(dark: Boolean): Colors = if (dark) this.dark else light
}
