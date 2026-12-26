package ai.antigem.ui.chat

/** Android owns wake; only an exact, live Hub may proceed to its Rust native auth stream. */
internal suspend fun <T> admitNativeAgyLogin(
    local: Boolean,
    runtimeId: String?,
    stillCurrent: () -> Boolean,
    wakeHost: suspend () -> Unit,
    wakeHub: suspend (String) -> String?,
    dispatchNative: suspend () -> T,
): T {
    check(stillCurrent()) { "AGY 登录所属连接已变化，请重新登录。" }
    if (local) {
        val selected = checkNotNull(runtimeId) { "AGY 运行环境尚未选择。" }
        wakeHost()
        check(stillCurrent()) { "AGY 登录所属连接已变化，请重新登录。" }
        check(wakeHub(selected) == selected) { "AGY Hub 未确认所选运行环境。" }
    }
    check(stillCurrent()) { "AGY 登录所属连接已变化，请重新登录。" }
    return dispatchNative()
}
