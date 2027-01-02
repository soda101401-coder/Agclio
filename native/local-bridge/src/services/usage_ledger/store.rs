//! Profile-local usage ledger. JSON files are read only for the initial import.
use super::{UsageSummary, read_summary_file, scoped_usage_key};
use crate::session_runtime::types::ProviderId;
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use std::{fs, io, path::Path};
use crate::services::app_db;

fn sql(error: rusqlite::Error) -> io::Error {
    io::Error::other(error)
}

fn provider_key(provider: Option<ProviderId>) -> &'static str {
    provider.map_or("", |p| p.as_str())
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

fn initialized(conn: &Connection) -> io::Result<bool> {
    // Do not use user_version: other app modules share this database.
    let exists = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE type='table' AND name='usage_migrations')",
        [], |r| r.get::<_, bool>(0),
    ).map_err(sql)?;
    if !exists { return Ok(false); }
    let version = conn.query_row("SELECT version FROM usage_migrations WHERE id=1", [],
        |r| r.get::<_, i64>(0)).optional().map_err(sql)?;
    match version {
        Some(1) => Ok(true),
        Some(_) => Err(invalid("unsupported usage schema version")),
        None => Err(invalid("missing usage migration version")),
    }
}

pub(super) fn open_read(dir: &Path) -> io::Result<Connection> {
    let root = dir.parent().ok_or_else(|| invalid("missing usage profile root"))?;
    if let Some(conn) = app_db::open_read(root)? {
        if initialized(&conn)? { return Ok(conn); }
    }
    // First access is the only time reading requires an import transaction.
    let conn = open(dir)?;
    drop(conn);
    app_db::open_read(root)?.ok_or_else(|| invalid("missing initialized usage database"))
}

pub(super) fn open(dir: &Path) -> io::Result<app_db::PooledWriteConn> {
    let root = dir.parent().ok_or_else(|| invalid("missing usage profile root"))?;
    let mut conn = app_db::checkout_write(root)?;
    if initialized(&conn)? {
        return Ok(conn);
    }

    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    if !initialized(&tx)? {
    tx.execute_batch(
        "CREATE TABLE IF NOT EXISTS usage_migrations(id INTEGER PRIMARY KEY CHECK(id=1), version INTEGER NOT NULL);
         CREATE TABLE IF NOT EXISTS usage_summaries (
             provider TEXT NOT NULL, conversation_id TEXT NOT NULL,
             updated_at_ms INTEGER NOT NULL, payload TEXT NOT NULL,
             PRIMARY KEY(provider, conversation_id)
         );
         CREATE INDEX IF NOT EXISTS usage_summaries_by_id ON usage_summaries(conversation_id);
         CREATE INDEX IF NOT EXISTS usage_summaries_by_time ON usage_summaries(updated_at_ms DESC);"
    ).map_err(sql)?;
            // A missing directory is an empty installation; invalid records are not.
            let entries = match fs::read_dir(dir) {
                Ok(entries) => Some(entries),
                Err(err) if err.kind() == io::ErrorKind::NotFound => None,
                Err(err) => return Err(err),
            };
            if let Some(entries) = entries {
                for entry in entries {
                    let path = entry?.path();
                    if path.extension().and_then(|s| s.to_str()) != Some("json") {
                        continue;
                    }
                    let summary = read_summary_file(&path)?.ok_or_else(|| invalid("missing import record"))?;
                    let name = scoped_usage_key(&summary.conversation_id, summary.provider)?;
                    if summary.conversation_id.trim() != summary.conversation_id
                        || path.file_name().and_then(|s| s.to_str()) != Some(name.as_str()) {
                        return Err(invalid("usage import owner mismatch"));
                    }
                    let payload = encode(&summary)?;
                    tx.execute(
                        "INSERT INTO usage_summaries(provider,conversation_id,updated_at_ms,payload) VALUES (?1,?2,?3,?4)",
                        params![provider_key(summary.provider), summary.conversation_id, summary.updated_at_ms, payload],
                    ).map_err(sql)?;
                }
            }
            tx.execute("INSERT INTO usage_migrations(id,version) VALUES (1,1)", []).map_err(sql)?;
    }
    tx.commit().map_err(sql)?;
    Ok(conn)
}

fn encode(summary: &UsageSummary) -> io::Result<String> {
    serde_json::to_string(summary).map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err))
}

fn decode(provider: String, id: String, timestamp: i64, payload: String) -> io::Result<UsageSummary> {
    let s: UsageSummary = serde_json::from_str(&payload)
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidData, err))?;
    if provider_key(s.provider) != provider || s.conversation_id != id || s.updated_at_ms != timestamp {
        return Err(invalid("usage owner mismatch"));
    }
    Ok(s)
}

pub(super) fn read(conn: &Connection, id: &str, provider: Option<ProviderId>) -> io::Result<Option<UsageSummary>> {
    let row = conn.query_row(
        "SELECT updated_at_ms,payload FROM usage_summaries WHERE provider=?1 AND conversation_id=?2",
        params![provider_key(provider), id],
        |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)),
    ).optional().map_err(sql)?;
    row.map(|(ts, payload)| decode(provider_key(provider).into(), id.into(), ts, payload)).transpose()
}

pub(super) fn has_native(conn: &Connection, id: &str) -> io::Result<bool> {
    conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM usage_summaries WHERE conversation_id=?1 AND provider<>'')",
        [id], |r| r.get(0),
    ).map_err(sql)
}

pub(super) fn unique(conn: &Connection, id: &str) -> io::Result<Option<UsageSummary>> {
    let mut stmt = conn.prepare(
        "SELECT provider,conversation_id,updated_at_ms,payload FROM usage_summaries WHERE conversation_id=?1 LIMIT 2"
    ).map_err(sql)?;
    let mut rows = stmt.query([id]).map_err(sql)?;
    let result = rows.next().map_err(sql)?.map(read_row).transpose()?;
    if rows.next().map_err(sql)?.is_some() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "ambiguous usage; select provider or legacy"));
    }
    Ok(result)
}

fn read_row(row: &rusqlite::Row<'_>) -> io::Result<UsageSummary> {
    decode(row.get(0).map_err(sql)?, row.get(1).map_err(sql)?, row.get(2).map_err(sql)?, row.get(3).map_err(sql)?)
}

pub(super) fn list(conn: &Connection) -> io::Result<Vec<UsageSummary>> {
    let mut stmt = conn.prepare(
        "SELECT provider,conversation_id,updated_at_ms,payload FROM usage_summaries ORDER BY updated_at_ms DESC"
    ).map_err(sql)?;
    let mut rows = stmt.query([]).map_err(sql)?;
    let mut result = Vec::new();
    while let Some(row) = rows.next().map_err(sql)? {
        result.push(read_row(row)?);
    }
    Ok(result)
}

pub(super) fn save(conn: &Connection, summary: &UsageSummary) -> io::Result<()> {
    conn.execute(
        "INSERT INTO usage_summaries(provider,conversation_id,updated_at_ms,payload) VALUES (?1,?2,?3,?4)
         ON CONFLICT(provider,conversation_id) DO UPDATE SET updated_at_ms=excluded.updated_at_ms,payload=excluded.payload",
        params![provider_key(summary.provider), summary.conversation_id, summary.updated_at_ms, encode(summary)?],
    ).map_err(sql)?;
    Ok(())
}

pub(super) fn delete(conn: &Connection, id: &str, provider: Option<ProviderId>) -> io::Result<bool> {
    // Preserve the owner consistency validation on deletion.
    if read(conn, id, provider)?.is_none() {
        return Ok(false);
    }
    conn.execute(
        "DELETE FROM usage_summaries WHERE provider=?1 AND conversation_id=?2",
        params![provider_key(provider), id],
    ).map(|n| n != 0).map_err(sql)
}

pub(super) fn transaction(conn: &mut Connection) -> io::Result<rusqlite::Transaction<'_>> {
    conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)
}

pub(super) fn commit(tx: rusqlite::Transaction<'_>) -> io::Result<()> {
    tx.commit().map_err(sql)
}
