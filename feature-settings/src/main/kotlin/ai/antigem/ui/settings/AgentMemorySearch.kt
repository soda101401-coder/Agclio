package ai.antigem.ui.settings

/** A search result belongs to the normalized query currently shown in the field. */
internal data class AgentMemorySearch<T>(
    val input: String = "",
    val response: Result<T>? = null
) {
    val query: String get() = input.trim()
    val pending: Boolean get() = query.isNotEmpty() && response == null

    fun withInput(input: String): AgentMemorySearch<T> =
        if (input.trim() == query) copy(input = input) else AgentMemorySearch(input)

    fun finish(query: String, response: Result<T>): AgentMemorySearch<T> =
        if (query.isNotEmpty() && query == this.query) copy(response = response) else this
}
