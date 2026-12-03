package ai.antigem.data.local

/** A renderer attachment to a terminal already owned by a native service.
 * Cancelling attach must only detach; never terminate the server's terminal.
 * Events are delivered serially, and Ready follows all retained replay bytes. */
interface ExternalPtyTransport {
    suspend fun attach(consume: suspend (ExternalPtyEvent) -> Unit)
    suspend fun write(bytes: ByteArray)
    suspend fun resize(rows: Int, cols: Int)
}

sealed interface ExternalPtyEvent {
    data class Output(val bytes: ByteArray) : ExternalPtyEvent
    data class Ready(val historyTruncated: Boolean) : ExternalPtyEvent
    data class Exited(val code: Int?) : ExternalPtyEvent
}
