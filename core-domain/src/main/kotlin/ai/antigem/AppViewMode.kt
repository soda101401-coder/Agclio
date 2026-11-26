package ai.antigem

enum class AppViewMode {
    CHAT,
    IDE,
    TERMINAL,
    BROWSER,
    NOTES,
    FILES,
    /** The Run screen: a folder's commands and their live output (runs keep going on other screens) */
    RUN
}
