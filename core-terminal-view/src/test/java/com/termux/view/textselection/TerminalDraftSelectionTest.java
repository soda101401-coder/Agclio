package com.termux.view.textselection;

import org.junit.Test;
import static org.junit.Assert.*;

public class TerminalDraftSelectionTest {
    @Test public void selectionBoundsAreCheckedBeforeReading() {
        assertTrue(TerminalDraftSelection.fits(2, -3, 4, -2, 80));
        assertTrue(TerminalDraftSelection.fits(0, 0, 7999, 0, 8000));
        assertFalse(TerminalDraftSelection.fits(0, -1000, 79, 0, 80));
        assertFalse(TerminalDraftSelection.fits(3, 0, 2, 0, 80));
        assertFalse(TerminalDraftSelection.fits(-1, 0, 2, 0, 80));
        assertFalse(TerminalDraftSelection.fits(0, Integer.MIN_VALUE, 3, Integer.MAX_VALUE, 80));
    }
}
