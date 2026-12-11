package ai.antigem.data.agent.acp

/** A local credential check can confirm login but may not know where an Agent stores it. */
internal suspend fun refreshAcpAuthStatus(
    cached: AcpChatBackend.Probe?,
    checkCli: suspend () -> AcpCliAuthProbe.CliAuthStatus?,
    checkNative: suspend () -> AcpChatBackend.Probe,
): AcpChatBackend.Probe {
    if (cached != null && !cached.supportsProtocolAuthStatus) {
        val status = checkCli()
        if (status != null && status.state.equals("authenticated", ignoreCase = true)) {
            return cached.copy(authState = status.state, accountLabel = status.accountLabel)
        }
    }
    return checkNative()
}
