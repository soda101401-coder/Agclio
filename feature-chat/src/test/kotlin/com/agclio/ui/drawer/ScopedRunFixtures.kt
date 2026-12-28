package com.agclio.ui.drawer
import com.agclio.data.session.*
import com.agclio.domain.model.*
internal fun fixtureRunDirectory(vararg pairs: Pair<Conversation, AgentRunSnapshot>): SessionRunDirectory {
    val hosts = ProviderId.entries.associateWith { SessionRunHost("host", "generation") }
    return SessionRunDirectory("work", hosts, pairs.map { (c, snapshot) ->
        ScopedSessionRun(SessionRunOwner(SessionKey("work", c.toProviderId(), c.id), hosts.getValue(c.toProviderId())), snapshot)
    })
}
