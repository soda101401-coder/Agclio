package ai.antigem.data.agent.acp

import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole

private const val ALIGNMENT_WINDOW = 32

/** Keep server order, realigning after insertions or changed text before reusing local metadata. */
internal fun reconcileAcpHistory(local: List<ChatMessage>, replay: List<ChatMessage>): List<ChatMessage> {
    if (replay.isEmpty()) return local
    val restored = mutableListOf<ChatMessage>()
    var localIndex = 0
    var replayIndex = 0
    while (localIndex < local.size && replayIndex < replay.size) {
        val current = local[localIndex]
        val remote = replay[replayIndex]
        if (matches(current, remote)) {
            restored += restoreMessage(current, remote)
            localIndex++
            replayIndex++
            continue
        }

        val anchor = nextAnchor(local, replay, localIndex, replayIndex)
        val localEnd = anchor?.first ?: local.size
        val replayEnd = anchor?.second ?: replay.size
        val localGap = local.subList(localIndex, localEnd)
        val replayGap = replay.subList(replayIndex, replayEnd)
        val aligned = (localGap.size == replayGap.size || (anchor == null && localGap.size > replayGap.size)) &&
            replayGap.indices.all { localGap[it].role == replayGap[it].role }
        if (aligned) {
            for ((cached, official) in localGap.zip(replayGap)) {
                // Changed user text is ambiguous. Do not attach files from a different prompt.
                restored += when {
                    cached.role == MessageRole.ASSISTANT || replayedText(cached, official) != official.content ->
                        restoreMessage(cached, official)
                    cached.attachments.isEmpty() -> official.copy(id = cached.id, createdAt = cached.createdAt)
                    else -> official
                }
            }
        } else {
            restored += replayGap
        }
        localIndex = localEnd
        replayIndex = replayEnd
        if (anchor == null) {
            if (aligned) restored += localGap.drop(replayGap.size)
            return restored
        }
    }
    restored += replay.drop(replayIndex)
    if (replayIndex == replay.size) restored += local.drop(localIndex)
    return restored
}

private fun nextAnchor(
    local: List<ChatMessage>,
    replay: List<ChatMessage>,
    localIndex: Int,
    replayIndex: Int,
): Pair<Int, Int>? {
    val localLimit = minOf(ALIGNMENT_WINDOW, local.lastIndex - localIndex)
    val replayLimit = minOf(ALIGNMENT_WINDOW, replay.lastIndex - replayIndex)
    for (distance in 1..(localLimit + replayLimit)) {
        for (left in maxOf(0, distance - replayLimit)..minOf(localLimit, distance)) {
            val right = distance - left
            val cached = local[localIndex + left]
            val official = replay[replayIndex + right]
            // Empty assistant chunks are not useful anchors between unrelated turns.
            if (cached.role == MessageRole.ASSISTANT && (cached.content.isBlank() || official.content.isBlank())) continue
            if (matches(cached, official)) return (localIndex + left) to (replayIndex + right)
        }
    }
    return null
}

private fun matches(local: ChatMessage, remote: ChatMessage): Boolean {
    if (local.role != remote.role) return false
    val content = replayedText(local, remote)
    if (local.content == content) return true
    return local.role == MessageRole.ASSISTANT && content.startsWith(local.content)
}

private fun replayedText(local: ChatMessage, remote: ChatMessage): String {
    if (local.role != MessageRole.USER || local.attachments.isEmpty()) return remote.content
    var text = remote.content
    for (attachment in local.attachments.asReversed()) {
        val reference = "附件：${attachment.name} (${attachment.path})"
        if (text.trimEnd().endsWith(reference)) {
            text = text.trimEnd().removeSuffix(reference).trimEnd()
        }
    }
    return text
}

private fun restoreMessage(local: ChatMessage, remote: ChatMessage): ChatMessage = local.copy(
    content = replayedText(local, remote),
    thoughtText = remote.thoughtText ?: local.thoughtText,
    toolCalls = remote.toolCalls.ifEmpty { local.toolCalls },
    structuredBlocks = if (remote.structuredBlocks.isNotEmpty()) remote.structuredBlocks
        else local.structuredBlocks.takeIf { local.content == remote.content }.orEmpty(),
    nativeTurnId = remote.nativeTurnId ?: local.nativeTurnId,
    nativeEventId = remote.nativeEventId ?: local.nativeEventId?.takeUnless {
        ai.antigem.protocol.acp.isAgyForkStepId(it) && local.content != remote.content
    },
    isStreaming = false,
)
