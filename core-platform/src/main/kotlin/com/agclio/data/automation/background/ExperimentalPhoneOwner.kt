package com.agclio.data.automation.background

internal data class ExperimentalPhoneOwner(
    val profile: String, val provider: String, val conversationId: String,
    val runtimeId: String, val nativeGeneration: String, val turnId: String,
)

/** Only the creating native session can use or release its agent-started display.
 * The current turn still needs a fresh authenticated request and its own binding. */
internal class AgentDisplayLease(val socket: PhoneDisplayTurnBinding, private val owner: ExperimentalPhoneOwner) {
    fun belongsTo(connection: PhoneDisplayTurnBinding, caller: ExperimentalPhoneOwner): Boolean =
        socket === connection && caller.profile == owner.profile && caller.provider == owner.provider &&
            caller.conversationId == owner.conversationId && caller.runtimeId == owner.runtimeId &&
            caller.nativeGeneration == owner.nativeGeneration
}

/** A previously dispatched turn cannot change screens just because the mode switch changed.
 * The authenticated socket owns this map; it dies with that socket. */
internal class PhoneDisplayTurnBinding {
    private val generations = mutableMapOf<ExperimentalPhoneOwner, Long>()

    fun bind(owner: ExperimentalPhoneOwner, generation: Long): Boolean =
        generations.getOrPut(owner) { generation } == generation

    // Called only after one confirmed, explicit display transition by this turn.
    fun switched(owner: ExperimentalPhoneOwner, before: Long, after: Long): Boolean {
        if (after != before + 1 || generations[owner] != before) return false
        generations[owner] = after
        return true
    }
}
