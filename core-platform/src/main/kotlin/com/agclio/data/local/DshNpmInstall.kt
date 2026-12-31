package com.agclio.data.local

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

    /** A deployment receipt authorizes installed state only after native execution was verified.
     * A missing repository entry is the sole fallback to the npm download route. */
    fun verifiedImportPath(outcome: SharedTools.ImportOutcome, runtimeId: String): String? {
        check(outcome.toolId == "dsh" && outcome.environmentId == runtimeId) { "DSH 安装回执归属不一致" }
        if (!outcome.success && outcome.missingInStore) return null
        check(outcome.success) { outcome.message.ifBlank { "DSH 导入失败" } }
        check(outcome.executionVerified && !outcome.version.isNullOrBlank() &&
            !outcome.executablePath.isNullOrBlank()) { "DSH 安装尚未验证" }
        return outcome.executablePath
    }
}
