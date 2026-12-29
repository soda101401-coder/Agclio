package com.agclio.data.local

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

/** Exact one-shot memory extraction overrides, including the same loader compatibility as serve. */
internal fun openCodeExtractionEnvironment(
    runtimeType: RuntimeEnvironmentType,
    xdgEnvironment: Map<String, String>,
    configPath: String?,
): Map<String, String> = xdgEnvironment +
    openCodeStandaloneEnvironment("opencode", runtimeType) +
    mapOf("OPENCODE_DISABLE_AUTOUPDATE" to "1") +
    (configPath?.let { mapOf("OPENCODE_CONFIG" to it) } ?: emptyMap())
