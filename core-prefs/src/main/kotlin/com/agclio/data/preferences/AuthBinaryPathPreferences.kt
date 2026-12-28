package com.agclio.data.preferences

import androidx.datastore.preferences.core.edit

fun AuthPreferences.getDefaultAgyBinaryPath(): String =
    AuthPreferences.DEFAULT_AuthPreferences.AGY_BINARY_PATH

fun AuthPreferences.getAgyBinaryPathSync(): String =
    syncPrefs.getString("agy_binary_path", getDefaultAgyBinaryPath()) ?: getDefaultAgyBinaryPath()

suspend fun AuthPreferences.saveAgyBinaryPath(path: String) {
    val trimmed = path.trim().ifBlank { getDefaultAgyBinaryPath() }
    commitSyncPrefs { putString("agy_binary_path", trimmed) }
    context.dataStore.edit { it[AuthPreferences.AGY_BINARY_PATH] = trimmed }
}

fun AuthPreferences.getDefaultClaudeBinaryPath(): String =
    AuthPreferences.DEFAULT_AuthPreferences.CLAUDE_BINARY_PATH

fun AuthPreferences.getClaudeBinaryPathSync(): String =
    syncPrefs.getString("claude_binary_path", getDefaultClaudeBinaryPath()) ?: getDefaultClaudeBinaryPath()

suspend fun AuthPreferences.saveClaudeBinaryPath(path: String) {
    val trimmed = path.trim().ifBlank { getDefaultClaudeBinaryPath() }
    commitSyncPrefs { putString("claude_binary_path", trimmed) }
    context.dataStore.edit { it[AuthPreferences.CLAUDE_BINARY_PATH] = trimmed }
}

fun AuthPreferences.getDefaultOpenCodeBinaryPath(): String =
    AuthPreferences.DEFAULT_OPENCODE_BINARY_PATH

fun AuthPreferences.getOpenCodeBinaryPathSync(): String =
    syncPrefs.getString("opencode_binary_path", getDefaultOpenCodeBinaryPath()) ?: getDefaultOpenCodeBinaryPath()

fun AuthPreferences.saveOpenCodeBinaryPath(path: String) {
    syncPrefs.edit().putString("opencode_binary_path", path.trim().ifBlank { getDefaultOpenCodeBinaryPath() }).apply()
}

fun AuthPreferences.getDefaultCodexBinaryPath(): String =
    AuthPreferences.DEFAULT_CODEX_BINARY_PATH

fun AuthPreferences.getCodexBinaryPathSync(): String =
    syncPrefs.getString("codex_binary_path", getDefaultCodexBinaryPath()) ?: getDefaultCodexBinaryPath()

fun AuthPreferences.saveCodexBinaryPath(path: String) {
    syncPrefs.edit().putString("codex_binary_path", path.trim().ifBlank { getDefaultCodexBinaryPath() }).apply()
}
