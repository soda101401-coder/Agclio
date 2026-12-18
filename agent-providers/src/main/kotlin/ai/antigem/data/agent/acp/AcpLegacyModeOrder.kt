package ai.antigem.data.agent.acp

/** Empty mode ACKs are fallback evidence; an explicit Agent update after dispatch takes precedence. */
internal class AcpLegacyModeOrder {
    private var nativeRevision = 0L

    fun beforeWrite(): Long = nativeRevision
    fun onNativeUpdate() { nativeRevision++ }
    fun canApplyAck(revision: Long): Boolean = nativeRevision == revision
}
