package ai.antigem.ui.components;

import com.termux.terminal.TerminalBuffer;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

public class TerminalOutputExcerptTest {
    @Test public void keepsNewest60Lines() {
        String transcript = IntStream.rangeClosed(1, 90).mapToObj(i -> "line-" + i)
                .collect(Collectors.joining("\n"));
        String actual = TerminalOutputExcerpt.tail(transcript + "\n\n");
        assertEquals(60, actual.split("\n").length);
        assertTrue(actual.startsWith("line-31\n"));
        assertTrue(actual.endsWith("line-90"));
    }

    @Test public void capsUtf8WithoutSplittingSupplementaryCharacters() {
        String result = TerminalOutputExcerpt.tail("😀".repeat(3000) + "a");
        assertEquals("😀".repeat(2047) + "a", result);
        assertTrue(result.getBytes(StandardCharsets.UTF_8).length <= 8192);
    }

    @Test public void doesNotOfferBlankScreen() {
        assertEquals("", TerminalOutputExcerpt.tail("  \n\n "));
    }

    @Test public void readsOnlyTheSuppliedTabIncludingItsLastRowAndColumn() {
        TerminalBuffer tabA = new TerminalBuffer(12, 100, 25);
        TerminalBuffer tabB = new TerminalBuffer(12, 100, 25);
        tabA.setChar(0, 0, 'A', 0);
        tabA.setChar(11, 24, 'Z', 0);
        tabB.setChar(0, 0, 'B', 0);
        assertTrue(TerminalOutputExcerpt.capture(tabA, 12, 25).startsWith("A"));
        assertTrue(TerminalOutputExcerpt.capture(tabA, 12, 25).endsWith("Z"));
        assertEquals("B", TerminalOutputExcerpt.capture(tabB, 12, 25));
    }

    @Test public void computesBoundedStartForHistoryAndTallScreens() {
        assertEquals(-35, TerminalOutputExcerpt.firstRow(25, 2000));
        assertEquals(-5, TerminalOutputExcerpt.firstRow(25, 5));
        assertEquals(40, TerminalOutputExcerpt.firstRow(100, 0));
    }
    @Test public void ignoresMissingOrUnmeasuredTerminalSurface() {
        assertEquals("", TerminalOutputExcerpt.capture(null, 12, 25));
        TerminalBuffer screen = new TerminalBuffer(12, 100, 25);
        assertEquals("", TerminalOutputExcerpt.capture(screen, 0, 25));
        assertEquals("", TerminalOutputExcerpt.capture(screen, 12, 0));
    }

}
