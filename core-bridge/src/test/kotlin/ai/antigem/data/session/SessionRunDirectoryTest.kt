package ai.antigem.data.session
import ai.antigem.domain.model.*
import org.junit.Assert.*
import org.junit.Test
class SessionRunDirectoryTest {
    private val host=SessionRunHost("A", "epoch1")
    private val hosts=ProviderId.entries.associateWith { host }
    private val native=Conversation(id="same", agent=AgentKind.AGY)
    private val acp=native.copy(acpProvider="different")
    private val codex=native.copy(agent=AgentKind.CODEX)
    private fun run(profile:String, provider:ProviderId, phase:AgentRunPhase, host:SessionRunHost=this.host)=
        ScopedSessionRun(SessionRunOwner(SessionKey(profile, provider, "same"),host),AgentRunSnapshot(conversationId="same",agent=AgentKind.AGY,phase=phase))
    @Test fun sameNativeIdNeverCrossesProvider() {
        val d=SessionRunDirectory("work",hosts,listOf(run("work",ProviderId.AGY,AgentRunPhase.GENERATING),run("work",ProviderId.ACP,AgentRunPhase.WAITING_INPUT),run("work",ProviderId.CODEX,AgentRunPhase.FAILED)))
        assertEquals(AgentRunPhase.GENERATING,d[native]?.phase)
        assertEquals(AgentRunPhase.WAITING_INPUT,d[acp]?.phase)
        assertEquals(AgentRunPhase.FAILED,d[codex]?.phase)
    }
    @Test fun movedProfileAndHostEpochRejectLateObservation() {
        val old=run("work",ProviderId.AGY,AgentRunPhase.WAITING_APPROVAL)
        val profile=SessionRunDirectory("personal",hosts,listOf(old))
        assertNull(profile[native]);assertFalse(profile.isCurrent(old.owner))
        val nextHost=SessionRunHost("A","epoch2")
        val replaced=SessionRunDirectory("work",hosts+(ProviderId.AGY to nextHost),listOf(old,run("work",ProviderId.AGY,AgentRunPhase.IDLE,nextHost)))
        assertNull(replaced[old.owner]);assertEquals(AgentRunPhase.IDLE,replaced[native]?.phase)
    }
}
