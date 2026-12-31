package com.termux.view.textselection;

/** Bound the actual selected terminal cells before asking the emulator for their text. */
public final class TerminalDraftSelection {
    public static final int MAX_CHARACTERS = 8000;

    private TerminalDraftSelection() {}

    public static boolean fits(int x1, int y1, int x2, int y2, int columns) {
        if (columns <= 0 || x1 < 0 || x2 < 0 || x1 >= columns || x2 >= columns) return false;
        long cells = ((long) y2 - y1) * columns + x2 - x1 + 1;
        return cells > 0 && cells <= MAX_CHARACTERS;
    }
}
