package com.termux.terminal

/**
 * Adapter for the pinned Termux terminal-emulator v0.118.3.
 * Only constructs the existing emulator; never initializes its JNI subprocess.
 * Package access avoids reflection into either Android or the dependency.
 */
object ExternalTerminalSession {
    @JvmStatic
    fun create(
        cwd: String, cols: Int, rows: Int, cellWidth: Int, cellHeight: Int,
        transcriptRows: Int, client: TerminalSessionClient, output: TerminalOutput,
    ): TerminalSession {
        val session = TerminalSession("/system/bin/sh", cwd, emptyArray(), emptyArray(), transcriptRows, client)
        session.mEmulator = TerminalEmulator(output, cols, rows, cellWidth, cellHeight, transcriptRows, client)
        return session
    }
}
