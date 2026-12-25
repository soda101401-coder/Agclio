package ai.antigem.ui.drawer
import ai.antigem.data.session.*
import ai.antigem.domain.model.*
internal fun fixtureRunDirectory(vararg pairs: Pair<Conversation, AgentRunSnapshot>): SessionRunDirectory {
    val hosts = ProviderId.entries.associateWith { SessionRunHost("host", "generation") }
    return SessionRunDirectory("work", hosts, pairs.map { (c, snapshot) ->
        ScopedSessionRun(SessionRunOwner(SessionKey("work", c.toProviderId(), c.id), hosts.getValue(c.toProviderId())), snapshot)
    })
}
