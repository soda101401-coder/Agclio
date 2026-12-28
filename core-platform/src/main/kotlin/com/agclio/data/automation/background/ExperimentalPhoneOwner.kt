package com.agclio.data.automation.background

internal data class ExperimentalPhoneOwner(
    val profile: String, val provider: String, val conversationId: String,
    val runtimeId: String, val nativeGeneration: String, val turnId: String,
)

/** A previously dispatched turn cannot change screens just because the mode switch changed.
 * The authenticated socket owns this map; it dies with that socket. */
internal class PhoneDisplayTurnBinding {
    private val generations = mutableMapOf<ExperimentalPhoneOwner, Long>()

    fun bind(owner: ExperimentalPhoneOwner, generation: Long): Boolean =
        generations.getOrPut(owner) { generation } == generation
}
