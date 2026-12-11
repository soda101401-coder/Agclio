package ai.antigem.data.agent.codex

internal fun isCodexPersistentEffort(effort: String): Boolean =
    effort.equals("persistent", ignoreCase = true)

/** The CLI advertises this mode in its effort catalog, but it is not an ordinary tier. */
internal class CodexPersistentModeOptions(advertised: List<String>) {
    val regularEfforts = advertised.filterNot(::isCodexPersistentEffort)
    val persistentEffort = advertised.firstOrNull(::isCodexPersistentEffort)
        ?.takeIf { regularEfforts.isNotEmpty() }

    fun regularEffort(vararg preferred: String?): String? =
        preferred.filterNotNull().firstOrNull { it in regularEfforts } ?: regularEfforts.firstOrNull()
}
