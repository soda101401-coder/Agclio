package com.agclio.data.memory

/** Missing, retired cloud, and unrecognized settings must never opt into extraction. */
internal fun normalizeMemoryExtractionMode(saved: String?): String = when (saved) {
    "opencode", "local" -> saved
    else -> "off"
}
