package com.agclio.data.session

import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** One explicitly opted-in private Dot user turn, never inherited by another native owner. */
class TeamDotMemoryDispatch(
    private val owner: SessionKey,
    private val intent: JsonObject,
    private val isCurrent: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TeamDotMemoryDispatch>
    private val consumed = AtomicBoolean(false)

    internal fun take(key: SessionKey): JsonObject? =
        intent.takeIf { owner == key && isCurrent() && consumed.compareAndSet(false, true) }
}
