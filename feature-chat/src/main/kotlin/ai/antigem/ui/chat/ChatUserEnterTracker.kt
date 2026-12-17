package ai.antigem.ui.chat

import ai.antigem.theme.AppMotion

/**
 * Tracks which [ChatFeedItem.User] rows, live [ChatFeedItem.AssistantThinking] blocks, and
 * tail working-status rows in the active conversation belong to a live send so enter animations
 * only play once for live sends—never on history load, conversation switch, Paseo
 * pending->canonical ID swaps, or LazyColumn item recycling.
 */
internal class ChatUserEnterTracker {
    data class StatusEnterSpec(
        val enterKey: String,
        val delayMs: Long
    )

    private var lastConversationKey: String? = null
    private var lastFeedRef: List<ChatFeedItem>? = null
    private var lastFeedWasEmpty = false
    private var initialized = false
    private var waitingForInitialHistory = false
    private val seenKeys = HashSet<String>()
    private val animatingKeys = HashSet<String>()
    private var lastUsers = emptyList<ChatFeedItem.User>()
    private var lastUserByKey: Map<String, Fingerprint> = emptyMap()

    private var workingRowRelayKey: String? = null
    private var workingRowRelayAtMs: Long = 0L
    private var workingRowFinishedKey: String? = null
    private val seenThinkingKeys = HashSet<String>()
    private val animatingThinkingDelays = HashMap<String, Long>()

    private data class Fingerprint(
        val isSupplement: Boolean,
        val normalizedContent: String
    )

    fun onFeedUpdated(
        conversationKey: String,
        feedItems: List<ChatFeedItem>,
        isExistingConversation: Boolean,
        isLoadingConversation: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (lastConversationKey == conversationKey &&
            lastFeedRef === feedItems &&
            initialized &&
            !waitingForInitialHistory
        ) {
            return
        }
        lastFeedRef = feedItems

        val currentUsers = feedItems.filterIsInstance<ChatFeedItem.User>()
        val currentThinking = feedItems.filterIsInstance<ChatFeedItem.AssistantThinking>()

        if (lastConversationKey != conversationKey) {
            val promotedFromEmptyDraft = lastConversationKey != null &&
                lastFeedWasEmpty &&
                isDraftConversationKey(lastConversationKey!!)
            // If a newly sent message is already mid-animation when the draft key promotes to a
            // real backend conversation ID (~40ms later), preserve its in-flight animation key so
            // it finishes smoothly instead of snapping to scale 1.0 mid-spring.
            val preservedAnimating = if (animatingKeys.isEmpty() ||
                lastConversationKey?.let(::isDraftConversationKey) != true ||
                isDraftConversationKey(conversationKey)
            ) emptySet() else {
                currentUsers.mapNotNullTo(HashSet()) { item ->
                    item.key.takeIf { it in animatingKeys && item.message.conversationId == conversationKey }
                }
            }
            val preserveRelay = workingRowRelayKey != null && workingRowRelayKey in preservedAnimating
            lastConversationKey = conversationKey
            seenKeys.clear()
            animatingKeys.clear()
            animatingKeys.addAll(preservedAnimating)
            lastUsers = emptyList()
            lastUserByKey = emptyMap()
            waitingForInitialHistory = false
            if (preserveRelay) {
                val liveThinkingKeys = currentThinking.mapTo(HashSet()) { it.key }
                seenThinkingKeys.retainAll(liveThinkingKeys)
                animatingThinkingDelays.keys.retainAll(liveThinkingKeys)
            } else {
                workingRowRelayKey = null
                workingRowRelayAtMs = 0L
                workingRowFinishedKey = null
                seenThinkingKeys.clear()
                animatingThinkingDelays.clear()
            }
            // When sending the first message in a brand-new chat, the draft key ("new" / "paseo-draft:*")
            // can flip to the newly created conversation ID in the same frame the first user message arrives.
            // Distinguish that from tapping an existing history chat from an empty draft by requiring
            // a single freshly created user message (or an unpersisted new conversation).
            val isFreshDraftSend = promotedFromEmptyDraft &&
                currentUsers.size == 1 &&
                (!isExistingConversation || (nowMs - currentUsers[0].message.createdAt) in 0..FRESH_SEND_WINDOW_MS)
            initialized = isFreshDraftSend
        }

        lastFeedWasEmpty = feedItems.isEmpty()

        if (!initialized) {
            if (currentUsers.isEmpty()) {
                if (isExistingConversation || isLoadingConversation) {
                    waitingForInitialHistory = true
                } else {
                    // Brand-new empty chat: ready immediately for the first live send.
                    initialized = true
                }
                recordAllThinkingAsSeen(currentThinking)
                return
            }
            // First non-empty snapshot for an existing or loading conversation is history.
            initialized = true
            waitingForInitialHistory = false
            recordAllAsSeen(currentUsers)
            recordAllThinkingAsSeen(currentThinking)
            return
        }

        if (waitingForInitialHistory) {
            if (currentUsers.isNotEmpty()) {
                waitingForInitialHistory = false
                recordAllAsSeen(currentUsers)
                recordAllThinkingAsSeen(currentThinking)
            }
            return
        }

        // Assistant stream updates do not change the user rows or their animation fingerprints.
        // Thinking rows still need to be processed below on every new feed.
        if (currentUsers != lastUsers) updateUserRows(currentUsers, nowMs)

        val addedThinking = currentThinking.filter { it.key !in seenThinkingKeys }
        if (addedThinking.isNotEmpty()) {
            if (addedThinking.size > MAX_LIVE_SEND_BATCH) {
                recordAllThinkingAsSeen(currentThinking)
            } else {
                for (item in addedThinking) {
                    seenThinkingKeys.add(item.key)
                    if (item.isStreaming) {
                        animatingThinkingDelays[item.key] = remainingRelayDelayMs(nowMs)
                    }
                }
            }
        }
    }

    private fun updateUserRows(currentUsers: List<ChatFeedItem.User>, nowMs: Long) {
        lastUsers = currentUsers
        val currentByKey = LinkedHashMap<String, Fingerprint>(currentUsers.size)
        for (item in currentUsers) {
            currentByKey[item.key] = fingerprintOf(item)
        }

        val added = currentUsers.filter { it.key !in seenKeys }
        if (added.isNotEmpty()) {
            // Bulk history insertions (e.g. pagination / reconnect resync) never animate.
            if (added.size > MAX_LIVE_SEND_BATCH) {
                recordAllAsSeen(currentUsers)
            } else {
                // Fingerprints of user items removed in this exact diff (e.g. Paseo pending.id -> canonical.id).
                val removedFingerprints = HashSet<Fingerprint>()
                for ((oldKey, oldFp) in lastUserByKey) {
                    if (oldKey !in currentByKey) {
                        removedFingerprints.add(oldFp)
                    }
                }

                // Only newly appended tail user items (not prepended older history) are eligible to animate.
                val lastSeenIndex = currentUsers.indexOfLast { it.key in seenKeys }
                for ((index, item) in currentUsers.withIndex()) {
                    if (item.key in seenKeys) continue
                    val fp = currentByKey.getValue(item.key)
                    seenKeys.add(item.key)
                    val isTailAppend = index > lastSeenIndex
                    val isIdSwapReplacement = fp in removedFingerprints
                    if (isTailAppend && !isIdSwapReplacement) {
                        animatingKeys.add(item.key)
                        if (!item.message.isSupplement) {
                            workingRowRelayKey = item.key
                            workingRowRelayAtMs = nowMs
                            if (workingRowFinishedKey == item.key) {
                                workingRowFinishedKey = null
                            }
                        }
                    }
                }
                lastUserByKey = currentByKey
            }
        } else {
            lastUserByKey = currentByKey
        }
    }

    fun shouldAnimate(key: String): Boolean = key in animatingKeys

    fun markFinished(key: String) {
        animatingKeys.remove(key)
    }

    fun workingRowEnterSpec(nowMs: Long = System.currentTimeMillis()): StatusEnterSpec? {
        val key = workingRowRelayKey ?: return null
        if (key == workingRowFinishedKey) return null
        val elapsed = (nowMs - workingRowRelayAtMs).coerceAtLeast(0L)
        if (elapsed > STATUS_RELAY_WINDOW_MS) return null
        return StatusEnterSpec(
            enterKey = key,
            delayMs = (AppMotion.MessageEnter.STATUS_RELAY_DELAY_MS - elapsed)
                .coerceIn(0L, AppMotion.MessageEnter.STATUS_RELAY_DELAY_MS)
        )
    }

    fun markWorkingRowFinished(enterKey: String) {
        if (workingRowRelayKey == enterKey) {
            workingRowFinishedKey = enterKey
        }
    }

    fun thinkingEnterDelayMs(key: String): Long? = animatingThinkingDelays[key]

    fun markThinkingFinished(key: String) {
        animatingThinkingDelays.remove(key)
    }

    private fun remainingRelayDelayMs(nowMs: Long): Long {
        if (workingRowRelayKey == null) return 0L
        val elapsed = (nowMs - workingRowRelayAtMs).coerceAtLeast(0L)
        return (AppMotion.MessageEnter.STATUS_RELAY_DELAY_MS - elapsed)
            .coerceIn(0L, AppMotion.MessageEnter.STATUS_RELAY_DELAY_MS)
    }

    private fun recordAllAsSeen(users: List<ChatFeedItem.User>) {
        val map = LinkedHashMap<String, Fingerprint>(users.size)
        for (item in users) {
            seenKeys.add(item.key)
            map[item.key] = fingerprintOf(item)
        }
        lastUsers = users
        lastUserByKey = map
    }

    private fun recordAllThinkingAsSeen(thinkingItems: List<ChatFeedItem.AssistantThinking>) {
        for (item in thinkingItems) {
            seenThinkingKeys.add(item.key)
        }
    }

    private fun fingerprintOf(item: ChatFeedItem.User): Fingerprint =
        Fingerprint(
            isSupplement = item.message.isSupplement,
            normalizedContent = item.message.content.trim()
        )

    private fun isDraftConversationKey(key: String): Boolean =
        key == "new" || key.startsWith("paseo-draft:")

    private companion object {
        const val MAX_LIVE_SEND_BATCH = 2
        const val FRESH_SEND_WINDOW_MS = 5_000L
        const val STATUS_RELAY_WINDOW_MS = 2_000L
    }
}
