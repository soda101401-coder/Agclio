package ai.antigem.ui.drawer

import ai.antigem.data.agent.isPaseoDraftId

import ai.antigem.domain.model.Conversation

internal data class PaseoTeamMember(val conversation: Conversation, val depth: Int)
internal data class PaseoTeam(val root: Conversation, val members: List<PaseoTeamMember>)

/** Projects daemon-owned persisted relationships, never provider flags alone. */
internal fun buildPaseoTeams(agents: List<Conversation>): List<PaseoTeam> {
    val byId = agents.filter { it.paseo && it.id.isNotBlank() && !isPaseoDraftId(it.id) }
        .associateBy { it.id }
    val children = byId.values.filter {
        val parent = it.paseoParentAgentId
        !parent.isNullOrBlank() && parent != it.id && parent in byId
    }.groupBy { it.paseoParentAgentId }
    return byId.values.filter { it.paseoParentAgentId.isNullOrBlank() }
        .mapNotNull { root ->
            val members = mutableListOf<PaseoTeamMember>()
            val seen = mutableSetOf<String>()
            val pending = java.util.ArrayDeque<PaseoTeamMember>()
            pending.add(PaseoTeamMember(root, 0))
            while (pending.isNotEmpty()) {
                val member = pending.removeFirst()
                if (!seen.add(member.conversation.id)) continue
                members.add(member)
                children[member.conversation.id].orEmpty().sortedBy { it.createdAt }
                    .asReversed().forEach { pending.addFirst(PaseoTeamMember(it, member.depth + 1)) }
            }
            if (members.size > 1) PaseoTeam(root, members) else null
        }.sortedByDescending { team -> team.members.maxOf { it.conversation.updatedAt } }
}
