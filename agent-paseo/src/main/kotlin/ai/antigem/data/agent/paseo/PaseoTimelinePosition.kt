package ai.antigem.data.agent.paseo

internal data class PaseoTimelinePosition(val epoch: String, val seq: Long) {
    fun classify(next: PaseoTimelinePosition): TimelineDelivery = when {
        epoch != next.epoch -> TimelineDelivery.RECOVER
        next.seq <= seq -> TimelineDelivery.DUPLICATE
        next.seq == seq + 1 -> TimelineDelivery.APPLY
        else -> TimelineDelivery.RECOVER
    }
}

internal enum class TimelineDelivery { APPLY, DUPLICATE, RECOVER }
