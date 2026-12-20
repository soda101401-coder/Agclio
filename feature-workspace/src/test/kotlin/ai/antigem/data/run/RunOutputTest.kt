package ai.antigem.data.run

import com.termux.terminal.TerminalBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RunOutputTest {
    private val columns = 40
    private val rows = 24

    private fun buffer(history: Int = 300) = TerminalBuffer(columns, history + rows, rows)

    private fun TerminalBuffer.advance(text: String, wrapped: Boolean = false) {
        for ((x, c) in text.withIndex()) setChar(x, rows - 1, c.code, 0L)
        if (wrapped) setLineWrap(rows - 1)
        scrollDownOneLine(0, rows, 0L)
    }

    private fun before(screen: TerminalBuffer, maxLines: Int) = screen.transcriptTextWithoutJoinedLines
        .lines().map { it.trimEnd() }.dropLastWhile { it.isBlank() }.takeLast(maxLines).joinToString("\n")

    private fun after(screen: TerminalBuffer, maxLines: Int) =
        recentRunOutputLines(screen, columns, rows, maxLines).takeLast(maxLines).joinToString("\n")

    @Test fun longScrollbackOnlyMaterializesTheRecentWindow() {
        val screen = buffer(history = 10_000)
        repeat(10_000) { screen.advance("  run-output-$it") }
        assertTrue(screen.activeTranscriptRows > 9_000)
        assertEquals(before(screen, 60), after(screen, 60))
        assertTrue(after(screen, 60).startsWith("  run-output-9940\n"))
        // This is the bounded window, not the original 10,000.
        assertEquals(84, recentRunOutputLines(screen, columns, rows, 60).size)
    }

    @Test fun longTrailingBlankRegionStillReturnsOlderOutput() {
        val screen = buffer()
        screen.advance("  first retained")
        screen.advance(" ")
        screen.advance("  last retained")
        repeat(130) { screen.advance("") }
        assertEquals("first retained\n\n  last retained", after(screen, 60))
        assertEquals(before(screen, 60), after(screen, 60))
    }

    @Test fun firstTrimmedLineRemainsCorrectWhenThereAreExactlyEnoughLines() {
        val screen = buffer()
        repeat(100) { screen.advance("") }
        repeat(3) { screen.advance("  match $it") }
        assertEquals("match 0\n  match 1\n  match 2", after(screen, 3))
    }

    @Test fun preservesFullWidthAndPhysicalLineBreaks() {
        val screen = buffer()
        repeat(120) { screen.advance("ordinary") }
        screen.advance("x".repeat(columns - 1) + "Z", wrapped = true)
        screen.setChar(0, rows - 1, '界'.code, 0L)
        screen.setChar(columns - 1, rows - 1, '!'.code, 0L)
        assertEquals(before(screen, 2), after(screen, 2))
        assertTrue(after(screen, 2).startsWith("x".repeat(columns - 1) + "Z\n界"))
        assertTrue(after(screen, 2).endsWith("!"))
    }

    @Test fun matchesRealTerminalBufferAcrossDenseSparseAndCycledHistory() {
        for (seed in 0 until 80) {
            val random = Random(seed)
            val screen = buffer(history = 100)
            repeat(random.nextInt(280)) {
                val line = when (random.nextInt(8)) {
                    0 -> ""
                    1 -> " \u2002 "
                    2 -> " ".repeat(random.nextInt(16))
                    else -> " ".repeat(random.nextInt(8)) + random.nextInt().toString()
                }
                screen.advance(line, wrapped = random.nextInt(6) == 0)
            }
            for (maxLines in listOf(0, 1, 2, 8, 24, 60, 80, 120, Int.MAX_VALUE)) {
                assertEquals("seed=$seed, lines=$maxLines", before(screen, maxLines), after(screen, maxLines))
            }
        }
    }
}
