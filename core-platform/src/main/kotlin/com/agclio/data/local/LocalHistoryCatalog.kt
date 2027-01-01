package com.agclio.data.local

import com.agclio.data.preferences.AuthPreferences
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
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

/** Rust owns catalog data. Android reads the same committed SQLite snapshot, never writes. */
suspend fun readLocalHistoryCatalog(context: Context, owner: LocalHistoryCatalogOwner): String? =
    withContext(Dispatchers.IO) {
        if (currentLocalHistoryCatalogOwner(context) != owner) return@withContext null
        val home = runCatching { context.applicationContext.filesDir.canonicalFile }.getOrNull() ?: return@withContext null
        val profile = File(home, "agent-data/profiles/${owner.profile}").absoluteFile.normalize()
        val db = File(profile, "app.sqlite3")
        val legacy = File(profile, "conversation_catalog.json")
        val valid = runCatching {
            profile.canonicalFile == profile && db.canonicalFile == db
        }.getOrDefault(false)
        if (!valid) return@withContext null
        val raw = runCatching {
            val snapshot = if (db.exists()) readSqlCatalog(db, owner.profile) else null
            if (snapshot != null) snapshot else {
                val old = legacy.takeIf { it.canonicalFile == it && it.isFile }?.readText(Charsets.UTF_8)
                // Migration may have committed while the legacy file was being read.
                if (db.exists()) readSqlCatalog(db, owner.profile) ?: old else old
            }
        }.getOrNull()
        raw.takeIf { currentLocalHistoryCatalogOwner(context) == owner }
    }

/** null means catalog not imported. SQL errors never fall back to an obsolete catalog. */
private fun readSqlCatalog(file: File, profile: String): String? =
    SQLiteDatabase.openDatabase(
        file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        { android.util.Log.e("AgclioHistoryCatalog", "Catalog database corrupt; preserved for recovery") },
    ).use { db ->
        val initialized = db.rawQuery(
            "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='catalog_meta')", null,
        ).use { cursor ->
            check(cursor.moveToFirst())
            cursor.getInt(0) != 0
        }
        if (!initialized) return@use null
        db.rawQuery(
            """SELECT m.profile,m.updated_at_ms,m.revision,r.row_json
                FROM catalog_meta m LEFT JOIN catalog_rows r ON NOT EXISTS
                    (SELECT 1 FROM catalog_tombstones t WHERE t.provider_key=r.provider_key AND t.id=r.id)
                ORDER BY r.updated_at_ms DESC,r.is_running DESC,r.id,r.provider_key""", null,
        ).use { cursor ->
            check(cursor.moveToFirst()) { "Catalog initialization marker missing" }
            check(cursor.getString(0) == profile) { "Catalog profile mismatch" }
            val result = JSONObject()
                .put("profile", profile)
                .put("updatedAtMs", cursor.getLong(1))
                .put("revision", cursor.getLong(2))
            val rows = JSONArray()
            do {
                check(cursor.getString(0) == profile)
                if (!cursor.isNull(3)) rows.put(JSONObject(cursor.getString(3)))
            } while (cursor.moveToNext())
            result.put("rows", rows).toString()
        }
    }
