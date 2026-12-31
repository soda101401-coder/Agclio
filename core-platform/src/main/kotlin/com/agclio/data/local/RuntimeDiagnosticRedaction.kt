package com.agclio.data.local

/** Sensitive native startup/command error redaction shared by diagnostics and UI. */
private val TOKEN_QUERY_REGEX = Regex("""(\?token=)[^\s&]+""")
private val BEARER_REGEX = Regex("""(?i)(Bearer\s+)[A-Za-z0-9._~+/-]+=*""")
private val SECRET_KV_REGEX = Regex("""(?i)((?:token|secret|password|credential|api[_-]?key)\s*[:=]\s*)\S+""")

fun redactRuntimeDiagnostic(line: String): String = line
    .replace(TOKEN_QUERY_REGEX, "$1[REDACTED]")
    .replace(BEARER_REGEX, "$1[REDACTED]")
    .replace(SECRET_KV_REGEX, "$1[REDACTED]")
