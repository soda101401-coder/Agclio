package ai.antigem.data.local

/** Read the package's declared engines through npm; do not substitute an App version range. */
internal object DshNpmInstall {
    val engineOptions = listOf("--engine-strict", "--force=false", "--color=false")
    val relaxedEngineOptions = listOf("--engine-strict=false", "--color=false")

    private val errorCode = Regex("npm (?:ERR!|error) code EBADENGINE")
    private val engineDetail = Regex("npm (?:ERR!|error) notsup ((?:Required|Actual):.*)")

    /** Null for non-engine failures. Use npm's own required/actual values when it prints them. */
    fun engineMismatchDetails(output: String): String? {
        val lines = output.lineSequence().map(String::trim)
        if (lines.none(errorCode::matches)) return null
        return lines.mapNotNull { engineDetail.matchEntire(it)?.groupValues?.get(1) }
            .distinct()
            .take(2)
            .joinToString("\n") { it.take(240) }
    }
}
