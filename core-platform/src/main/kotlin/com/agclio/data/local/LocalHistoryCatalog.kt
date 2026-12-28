package com.agclio.data.local

import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Identity of the local, Rust-owned, profile-wide history projection; not a live CLI binding. */
data class LocalHistoryCatalogOwner(val profile: String, val endpoint: String, val runtimeId: String)

fun currentLocalHistoryCatalogOwner(context: Context): LocalHistoryCatalogOwner? {
    if (AuthPreferences.isRemoteEndpoint()) return null
    return runCatching { LocalHistoryCatalogOwner(
        AgentPersistentStorage.configuredProfile(context),
        AuthPreferences.currentBridgeHttpUrl.trimEnd('/'),
        RuntimeEnvironments.current(context).id,
    ) }.getOrNull()
}

/** Rust writes this exact file atomically. Android reads summaries only and never mutates it. */
suspend fun readLocalHistoryCatalog(context: Context, owner: LocalHistoryCatalogOwner): String? =
    withContext(Dispatchers.IO) {
        if (currentLocalHistoryCatalogOwner(context) != owner) return@withContext null
        val home = runCatching { context.applicationContext.filesDir.canonicalFile }.getOrNull() ?: return@withContext null
        val profile = File(home, "agent-data/profiles/${owner.profile}").absoluteFile.normalize()
        val file = File(profile, "conversation_catalog.json")
        val valid = runCatching { profile.canonicalFile == profile && file.canonicalFile == file && file.isFile }.getOrDefault(false)
        if (!valid) return@withContext null
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        raw.takeIf { currentLocalHistoryCatalogOwner(context) == owner }
    }
