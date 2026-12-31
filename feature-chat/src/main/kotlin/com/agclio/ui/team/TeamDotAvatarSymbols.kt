package com.agclio.ui.team

import java.text.BreakIterator
import java.util.Locale

/**
 * Avatar text allows up to two visible symbols, not two UTF-16 code units.
 * Keep flags, skin tones, variation selectors and joined emoji intact.
 * Respect the existing 64-code-unit persistence limit without cutting a cluster.
 */
internal fun completeDotAvatarSymbol(text: String): String {
    val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT)
    boundaries.setText(text)
    var end = boundaries.first()
    repeat(2) {
        val next = boundaries.next()
        if (next == BreakIterator.DONE || next > TeamDotPreferences.MAX_AVATAR_EMOJI_CHARS) return text.substring(0, end)
        end = next
    }
    return text.substring(0, end)
}
