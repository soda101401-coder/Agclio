package com.agclio.ui.chat


/**
 * Tracks which [ChatFeedItem.User] rows and live [ChatFeedItem.AssistantThinking] blocks in the
 * active conversation belong to a live send so enter animations play once purely visually—never
 * blocking scrolling or status rows, and never replaying on history load, conversation switch,
 * pending->canonical ID swaps, or LazyColumn item recycling.
 */
internal class ChatUserEnterTracker {
    private var lastConversationKey: String? = null
    private var lastFeedRef: List<ChatFeedItem>? = null
    private var lastFeedWasEmpty = false
    private var initialized = false
    private var waitingForInitialHistory = false
    private val seenKeys = HashSet<String>()
    private val animatingKeys = HashSet<String>()
    private var lastUsers = emptyList<ChatFeedItem.User>()
    private var lastUserByKey: Map<String, ChatFeedItem.User> = emptyMap()

    private val seenThinkingKeys = HashSet<String>()
    private val animatingThinkingKeys = HashSet<String>()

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

        val switchedConversation = lastConversationKey != conversationKey
        val previousUsers = if (switchedConversation) emptyList() else lastUsers
        var matchingUsers = 0
        var changedUsers: ArrayList<ChatFeedItem.User>? = null
        val trackAllThinking = switchedConversation || !initialized || waitingForInitialHistory
        val currentThinking = ArrayList<ChatFeedItem.AssistantThinking>()
        for (item in feedItems) {
            when (item) {
                is ChatFeedItem.User -> {
                    val changed = changedUsers
                    if (changed != null) {
                        changed.add(item)
                    } else if (previousUsers.getOrNull(matchingUsers) == item) {
                        matchingUsers++
                    } else {
                        changedUsers = ArrayList<ChatFeedItem.User>(previousUsers.size).apply {
                            addAll(previousUsers.subList(0, matchingUsers))
                            add(item)
                        }
                    }
                }
                is ChatFeedItem.AssistantThinking -> if (trackAllThinking || item.key !in seenThinkingKeys) {
                    currentThinking.add(item)
                }
                else -> Unit
            }
        }

        val currentUsers = changedUsers ?: if (matchingUsers == previousUsers.size) previousUsers
            else previousUsers.subList(0, matchingUsers).toList()

        if (switchedConversation) {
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
            lastConversationKey = conversationKey
            seenKeys.clear()
            animatingKeys.clear()
            animatingKeys.addAll(preservedAnimating)
            lastUsers = emptyList()
            lastUserByKey = emptyMap()
            waitingForInitialHistory = false
            if (preservedAnimating.isNotEmpty()) {
                val liveThinkingKeys = currentThinking.mapTo(HashSet()) { it.key }
                seenThinkingKeys.retainAll(liveThinkingKeys)
                animatingThinkingKeys.retainAll(liveThinkingKeys)
            } else {
                seenThinkingKeys.clear()
                animatingThinkingKeys.clear()
            }
            // When sending the first message in a brand-new chat, the draft key ("new")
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

        // Reuse the ordered, equal user rows without allocating another list on each assistant delta.
        // Thinking rows still need to be processed below on every new feed.
        if (currentUsers !== lastUsers) updateUserRows(currentUsers)

        val addedThinking = if (trackAllThinking) currentThinking.filter { it.key !in seenThinkingKeys } else currentThinking
        if (addedThinking.isNotEmpty()) {
            if (addedThinking.size > MAX_LIVE_SEND_BATCH) {
                recordAllThinkingAsSeen(currentThinking)
            } else {
                for (item in addedThinking) {
                    seenThinkingKeys.add(item.key)
                    if (item.isStreaming) {
                        animatingThinkingKeys.add(item.key)
                    }
                }
            }
        }
    }

    private fun updateUserRows(currentUsers: List<ChatFeedItem.User>) {
        lastUsers = currentUsers
        val currentByKey = currentUsers.associateBy { it.key }

        val added = currentUsers.filter { it.key !in seenKeys }
        if (added.isNotEmpty()) {
            // Bulk history insertions (e.g. pagination / reconnect resync) never animate.
            if (added.size > MAX_LIVE_SEND_BATCH) {
                recordAllAsSeen(currentUsers)
            } else {
                // Fingerprints of user items removed in this exact diff (e.g. pending.id -> canonical.id).
                val removedFingerprints = HashSet<Fingerprint>()
                for ((oldKey, oldItem) in lastUserByKey) {
                    if (oldKey !in currentByKey) {
                        removedFingerprints.add(fingerprintOf(oldItem))
                    }
                }

                // Only newly appended tail user items (not prepended older history) are eligible to animate.
                val lastSeenIndex = currentUsers.indexOfLast { it.key in seenKeys }
                for ((index, item) in currentUsers.withIndex()) {
                    if (item.key in seenKeys) continue
                    seenKeys.add(item.key)
                    val isTailAppend = index > lastSeenIndex
                    val isIdSwapReplacement = removedFingerprints.isNotEmpty() &&
                        fingerprintOf(currentByKey.getValue(item.key)) in removedFingerprints
                    if (isTailAppend && !isIdSwapReplacement) {
                        animatingKeys.add(item.key)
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

    fun shouldAnimateThinking(key: String): Boolean = key in animatingThinkingKeys

    fun markThinkingFinished(key: String) {
        animatingThinkingKeys.remove(key)
    }

    /** Record that this turn's execution slot is already visible (e.g. via the live startup row)
     * so handing off the same key to AssistantThinking updates in place without re-entering. */
    fun markExecutionSlotVisible(key: String) {
        seenThinkingKeys.add(key)
        animatingThinkingKeys.remove(key)
    }

    private fun recordAllAsSeen(users: List<ChatFeedItem.User>) {
        val map = LinkedHashMap<String, ChatFeedItem.User>(users.size)
        for (item in users) {
            seenKeys.add(item.key)
            map[item.key] = item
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
        key == "new"

    private companion object {
        const val MAX_LIVE_SEND_BATCH = 2
        const val FRESH_SEND_WINDOW_MS = 5_000L
    }
}
