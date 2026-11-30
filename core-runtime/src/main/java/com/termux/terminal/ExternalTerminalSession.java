package com.termux.terminal;

/**
 * Adapter for the pinned Termux terminal-emulator v0.118.3.
 * Only constructs the existing emulator; never initializes its JNI subprocess.
 * Package access avoids reflection into either Android or the dependency.
 */
public final class ExternalTerminalSession {
    private ExternalTerminalSession() {}

    public static TerminalSession create(String cwd, int cols, int rows, int cellWidth,
            int cellHeight, int transcriptRows, TerminalSessionClient client, TerminalOutput output) {
        TerminalSession session = new TerminalSession("/system/bin/sh", cwd,
                new String[0], new String[0], transcriptRows, client);
        session.mEmulator = new TerminalEmulator(output, cols, rows, cellWidth,
                cellHeight, transcriptRows, client);
        return session;
    }
}
