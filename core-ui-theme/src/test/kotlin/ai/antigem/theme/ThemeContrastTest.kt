package ai.antigem.theme

import org.junit.Assert.assertTrue
import org.junit.Test

class ThemeContrastTest {

    @Test
    fun newDefaultAndNeutralThemes_passAllContrastChecks() {
        val ids = listOf(
            BuiltInThemes.NEUTRAL_LIGHT,
            BuiltInThemes.NEUTRAL_DARK
        )
        for (id in ids) {
            val theme = BuiltInThemes.all.first { it.id == id }
            val issues = ThemeTokens.check(theme.colors)
            assertTrue("Theme $id has contrast issues: $issues", issues.isEmpty())
        }
    }
}
