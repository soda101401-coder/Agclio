package com.agclio.ui.team

/** An inline Han sentence can adjoin @; a Latin/number/identifier or another @
 * cannot (for example email@address or @@escaped). Keep insertion canonical. */
private fun Char.isHan() = Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN

private fun isMentionStart(draft: String, at: Int): Boolean {
    val before = draft.getOrNull(at - 1) ?: return true
    return before.isHan() || !(before.isLetterOrDigit() || before == '_' || before == '@')
}

private fun activeMentionAt(draft: String): Int? {
    val at = draft.lastIndexOf('@')
    if (at < 0 || !isMentionStart(draft, at)) return null
    return at.takeIf { draft.substring(at + 1).none(Char::isWhitespace) }
}

internal fun activeMentionQuery(draft: String): String? =
    activeMentionAt(draft)?.let { draft.substring(it + 1) }

internal fun applyMentionSelection(draft: String, handle: String): String {
    val clean = handle.trim()
    if (clean.isEmpty()) return draft
    activeMentionAt(draft)?.let { return draft.substring(0, it) + "@$clean " }
    val sep = if (draft.isNotEmpty() && !draft.last().isWhitespace()) " " else ""
    return "$draft$sep@$clean "
}

internal fun appendAtTrigger(draft: String): String {
    if (activeMentionAt(draft) != null) return draft
    val sep = if (draft.isNotEmpty() && !draft.last().isWhitespace()) " " else ""
    return "$draft$sep@"
}

internal fun isMentionedInDraft(draft: String, handle: String): Boolean {
    if (handle.isBlank()) return false
    return draft.indices.any { at ->
        draft[at] == '@' && isMentionStart(draft, at) &&
            draft.regionMatches(at + 1, handle, 0, handle.length, ignoreCase = true) &&
            draft.getOrNull(at + 1 + handle.length).let { after ->
                after == null || (handle.last().isHan() && after.isHan()) ||
                    !(after.isLetterOrDigit() || after in "_-@")
            }
    }
}

internal fun filterMentionMembers(
    members: List<GroupMemberConfig>,
    query: String,
): List<GroupMemberConfig> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return members
    return members.filter { m ->
        m.displayName.lowercase().contains(q) ||
            m.mentionHandle.lowercase().contains(q) ||
            m.modelId.lowercase().contains(q) ||
            m.roleTitle.lowercase().contains(q) ||
            m.agentKind.name.lowercase().contains(q)
    }
}

/** A historical bubble from a removed member must not address a new member reusing its id. */
internal fun resolveDotBubbleMention(
    bubble: TeamDotThreadItem.DotBubble,
    member: GroupMemberConfig?,
): String? = member?.takeIf {
    bubble.groupMemberId == it.memberId &&
        bubble.senderAgent == it.agentKind &&
        bubble.senderMembershipId.orEmpty() == it.membershipId
}?.mentionHandle?.takeIf { it.isNotBlank() }
