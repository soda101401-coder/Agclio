package ai.antigem.data.agent.claude


/** Claude Code health and message availability. */
enum class ClaudeStatus(
    val label: String
) {
    /** First status check still running. */
    CHECKING("检查中…"),

    /** The bridge did not answer. */
    BRIDGE_OFFLINE("离线"),

    /** The running bridge cannot serve Claude (an older binary, or started with Claude turned off): restart it. */
    BRIDGE_OUTDATED("需要重启"),

    /** No `claude` binary on the device. */
    NOT_INSTALLED("找不到 Claude Code"),

    /** Installed but not signed in. */
    SIGNED_OUT("未登录"),

    /** OAuth sign-in in progress. */
    SIGNING_IN("登录中…"),

    READY("就绪"),

    /** The bridge answered but the check failed (e.g. `claude auth status` crashed). */
    ERROR("出错");


    /** Messages can go out; the CLI itself reports anything the status check could not see. */
    val canSend: Boolean
        get() = this == READY || this == CHECKING || this == ERROR

    /** Something on the device has to change first (bridge, install), so sending would only fail. */
    val isBlocking: Boolean
        get() = this == BRIDGE_OFFLINE || this == BRIDGE_OUTDATED || this == NOT_INSTALLED
}
