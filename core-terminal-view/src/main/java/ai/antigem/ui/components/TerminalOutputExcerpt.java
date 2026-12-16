package ai.antigem.ui.components;

import com.termux.terminal.TerminalBuffer;

/** Bounds a plain-text excerpt without reading the terminal's full transcript. */
final class TerminalOutputExcerpt {
    private static final int MAX_ROWS = 60;
    private static final int MAX_BYTES = 8 * 1024;

    private TerminalOutputExcerpt() {}

    static String capture(TerminalBuffer screen, int columns, int rows) {
        if (screen == null || columns <= 0 || rows <= 0) return "";
        int first = firstRow(rows, screen.getActiveTranscriptRows());
        return tail(screen.getSelectedText(0, first, columns - 1, rows - 1));
    }

    static int firstRow(int screenRows, int scrollbackRows) {
        return Math.max(-scrollbackRows, screenRows - MAX_ROWS);
    }

    static String tail(String text) {
        if (text.isBlank()) return "";
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '\n') end--;
        int start = end;
        int bytes = 0;
        int lines = 1;
        while (start > 0) {
            int codePoint = text.codePointBefore(start);
            if (codePoint == '\n' && ++lines > MAX_ROWS) break;
            int width = codePoint <= 0x7f ? 1 : codePoint <= 0x7ff ? 2 : codePoint <= 0xffff ? 3 : 4;
            if (bytes + width > MAX_BYTES) break;
            start -= Character.charCount(codePoint);
            bytes += width;
        }
        return text.substring(start, end);
    }
}
