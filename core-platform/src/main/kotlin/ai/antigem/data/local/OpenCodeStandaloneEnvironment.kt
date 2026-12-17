package ai.antigem.data.local

/**
 * Independent Linux executors may load ELF segments into anonymous memory.
 * Bun's optional standalone page discard would zero embedded JS on those loaders.
 */
internal fun openCodeStandaloneEnvironment(
    toolId: String,
    runtimeType: RuntimeEnvironmentType,
): Map<String, String> = if (toolId == "opencode" && runtimeType == RuntimeEnvironmentType.INDEPENDENT_LINUX) {
    mapOf("BUN_FEATURE_FLAG_DISABLE_STANDALONE_MADVISE" to "1")
} else {
    emptyMap()
}
