package ai.antigem.ui.chat

/**
 * Tracks which [ChatFeedItem.User] rows in the active conversation were newly sent
 * so enter animations only play once for live sends—never on history load,
 * conversation switch, Paseo pending->canonical ID swaps, or LazyColumn item recycling.
 */
internal class ChatUserEnterTracker {
    private var lastConversationKey: String? = null
    private var lastFeedRef: List<ChatFeedItem>? = null
    private var lastFeedWasEmpty = false
    private var initialized = false
    private var waitingForInitialHistory = false
    private val seenKeys = HashSet<String>()
    private val animatingKeys = HashSet<String>()
    private var lastUserByKey: Map<String, Fingerprint> = emptyMap()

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
            lastConversationKey = conversationKey
            seenKeys.clear()
            animatingKeys.clear()
            animatingKeys.addAll(preservedAnimating)
            lastUserByKey = emptyMap()
            waitingForInitialHistory = false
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
                return
            }
            // First non-empty snapshot for an existing or loading conversation is history.
            initialized = true
            waitingForInitialHistory = false
            recordAllAsSeen(currentUsers)
            return
        }

        if (waitingForInitialHistory) {
            if (currentUsers.isNotEmpty()) {
                waitingForInitialHistory = false
                recordAllAsSeen(currentUsers)
            }
            return
        }

        val currentByKey = LinkedHashMap<String, Fingerprint>(currentUsers.size)
        for (item in currentUsers) {
            currentByKey[item.key] = fingerprintOf(item)
        }

        val added = currentUsers.filter { it.key !in seenKeys }
        if (added.isEmpty()) {
            lastUserByKey = currentByKey
            return
        }

        // Bulk history insertions (e.g. pagination / reconnect resync) never animate.
        if (added.size > MAX_LIVE_SEND_BATCH) {
            recordAllAsSeen(currentUsers)
            return
        }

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
            }
        }

        lastUserByKey = currentByKey
    }

    fun shouldAnimate(key: String): Boolean = key in animatingKeys

    fun markFinished(key: String) {
        animatingKeys.remove(key)
    }

    private fun recordAllAsSeen(users: List<ChatFeedItem.User>) {
        val map = LinkedHashMap<String, Fingerprint>(users.size)
        for (item in users) {
            seenKeys.add(item.key)
            map[item.key] = fingerprintOf(item)
        }
        lastUserByKey = map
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
    }
}
