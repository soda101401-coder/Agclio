package com.agclio.ui.team

import org.junit.Assert.assertEquals
import org.junit.Test

class TeamDotAvatarSymbolsTest {
    @Test fun regularSymbolsAndTwoCharacterLimit() {
        assertEquals("", completeDotAvatarSymbol(""))
        assertEquals("导", completeDotAvatarSymbol("导"))
        assertEquals("AI", completeDotAvatarSymbol("AIX"))
        assertEquals("🤩", completeDotAvatarSymbol("🤩"))
    }

    @Test fun extendedEmojiStayIntact() {
        assertEquals("🇨🇳", completeDotAvatarSymbol("🇨🇳"))
        assertEquals("👩🏽‍💻", completeDotAvatarSymbol("👩🏽‍💻"))
        assertEquals("👨‍👩‍👧‍👦", completeDotAvatarSymbol("👨‍👩‍👧‍👦"))
        assertEquals("🇨🇳👩🏽‍💻", completeDotAvatarSymbol("🇨🇳👩🏽‍💻x"))
        assertEquals("❤️🤩", completeDotAvatarSymbol("❤️🤩x"))
    }

    @Test fun persistenceLimitNeverCutsACluster() {
        val hugeCluster = "a" + "\u0301".repeat(70)
        assertEquals("x", completeDotAvatarSymbol("x" + hugeCluster))
    }
}
