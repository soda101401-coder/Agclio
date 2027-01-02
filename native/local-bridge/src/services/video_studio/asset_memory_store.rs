//! Cross-project visual memory, scoped to the existing video-studio directory.
//! Only the selected fingerprints are decoded; the existing merge contract remains authoritative.
use super::*;
use crate::services::app_db;
use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};

fn sql(error: rusqlite::Error) -> io::Error { io::Error::other(error) }
fn invalid(msg: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, msg) }

fn initialized(conn: &Connection) -> io::Result<bool> {
    let exists = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE type='table' AND name='video_asset_memory_migrations')",
        [], |row| row.get::<_, bool>(0),
    ).map_err(sql)?;
    if !exists { return Ok(false); }
    match conn.query_row("SELECT version FROM video_asset_memory_migrations WHERE id=1",
        [], |row| row.get::<_, i64>(0)).optional().map_err(sql)? {
        Some(1) => Ok(true),
        Some(_) => Err(invalid("unsupported visual asset memory schema")),
        None => Err(invalid("missing visual asset memory migration version")),
    }
}

fn write_entry(conn: &Connection, key: &str, entry: &AssetMemoryEntry) -> io::Result<()> {
    let payload = serde_json::to_vec(entry).map_err(io::Error::other)?;
    conn.execute(
        "INSERT INTO video_asset_memory (fingerprint, updated_at_ms, payload) VALUES (?1,?2,?3)
         ON CONFLICT(fingerprint) DO UPDATE SET updated_at_ms=excluded.updated_at_ms,payload=excluded.payload",
        params![key, entry.updated_at_ms, payload],
    ).map_err(sql)?;
    Ok(())
}

fn read_entry(conn: &Connection, key: &str) -> io::Result<Option<AssetMemoryEntry>> {
    let payload = conn.query_row("SELECT payload FROM video_asset_memory WHERE fingerprint=?1",
        [key], |row| row.get::<_, Vec<u8>>(0)).optional().map_err(sql)?;
    payload.map(|bytes| serde_json::from_slice(&bytes).map_err(io::Error::other)).transpose()
}

fn open(dir: &Path) -> io::Result<Connection> {
    let mut db = app_db::open_write(dir)?;
    if initialized(&db)? { return Ok(db); }
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    if !initialized(&tx)? {
        tx.execute_batch(
            "CREATE TABLE IF NOT EXISTS video_asset_memory_migrations(id INTEGER PRIMARY KEY CHECK(id=1), version INTEGER NOT NULL);
             CREATE TABLE IF NOT EXISTS video_asset_memory(
                 fingerprint TEXT PRIMARY KEY NOT NULL, updated_at_ms INTEGER NOT NULL, payload BLOB NOT NULL);
             CREATE INDEX IF NOT EXISTS video_asset_memory_by_age ON video_asset_memory(updated_at_ms,fingerprint);"
        ).map_err(sql)?;
        match fs::read(dir.join(ASSET_MEMORY_FILE)) {
            Ok(bytes) => {
                // An unreadable or invalid legacy file must never be treated as an empty store.
                let legacy: AssetMemoryStore = serde_json::from_slice(&bytes).map_err(io::Error::other)?;
                for (key, entry) in legacy.entries {
                    write_entry(&tx, &key, &entry)?;
                }
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
        // Keep the original file as a recovery copy; the marker prevents subsequent re-import.
        tx.execute("INSERT INTO video_asset_memory_migrations(id,version) VALUES(1,1)", []).map_err(sql)?;
    }
    tx.commit().map_err(sql)?;
    Ok(db)
}

pub(super) fn open_lookup(dir: &Path) -> io::Result<Option<Connection>> {
    if let Some(db) = app_db::open_read(dir)? {
        if initialized(&db)? { return Ok(Some(db)); }
    }
    // Empty installations do not create a database on an ordinary brief read.
    match fs::metadata(dir.join(ASSET_MEMORY_FILE)) {
        Ok(_) => open(dir).map(Some),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(None),
        Err(e) => Err(e),
    }
}

pub(super) fn lookup(conn: &Connection, primary: &str, legacy: &str) -> io::Result<Option<(String, AssetMemoryEntry)>> {
    if let Some(entry) = read_entry(conn, primary)? { return Ok(Some((primary.to_owned(), entry))); }
    if primary != legacy {
        if let Some(entry) = read_entry(conn, legacy)? { return Ok(Some((legacy.to_owned(), entry))); }
    }
    Ok(None)
}

pub(super) fn record(dir: &Path, updates: Vec<(String, String, AssetMemoryEntry)>) -> io::Result<()> {
    let mut db = open(dir)?;
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    for (fp, legacy_fp, entry) in updates {
        let mut selected = AssetMemoryStore::default();
        if let Some(previous) = read_entry(&tx, &fp)? {
            selected.entries.insert(fp.clone(), previous);
        }
        if legacy_fp != fp {
            if let Some(previous) = read_entry(&tx, &legacy_fp)? {
                selected.entries.insert(legacy_fp.clone(), previous);
            }
        }
        upsert_memory_entry(&mut selected, fp.clone(), legacy_fp.clone(), entry);
        let merged = selected.entries.get(&fp).ok_or_else(|| invalid("missing merged asset"))?;
        write_entry(&tx, &fp, merged)?;
        if legacy_fp != fp {
            tx.execute("DELETE FROM video_asset_memory WHERE fingerprint=?1", [&legacy_fp]).map_err(sql)?;
        }
    }
    let count = tx.query_row("SELECT COUNT(*) FROM video_asset_memory", [], |row| row.get::<_, i64>(0)).map_err(sql)?;
    let excess = (count - MAX_ASSET_MEMORY_ENTRIES as i64).max(0);
    if excess > 0 {
        tx.execute("DELETE FROM video_asset_memory WHERE fingerprint IN (
            SELECT fingerprint FROM video_asset_memory ORDER BY updated_at_ms,fingerprint LIMIT ?1)", [excess]).map_err(sql)?;
    }
    tx.commit().map_err(sql)
}

pub(super) fn list_all(dir: &Path) -> io::Result<Vec<AssetMemoryEntry>> {
    let Some(conn) = open_lookup(dir)? else {
        return Ok(Vec::new());
    };
    let mut stmt = conn
        .prepare("SELECT payload FROM video_asset_memory ORDER BY updated_at_ms DESC, fingerprint ASC")
        .map_err(sql)?;
    let rows = stmt
        .query_map([], |row| row.get::<_, Vec<u8>>(0))
        .map_err(sql)?;
    let mut entries = Vec::new();
    for row in rows {
        let bytes = row.map_err(sql)?;
        if let Ok(entry) = serde_json::from_slice::<AssetMemoryEntry>(&bytes) {
            entries.push(entry);
        }
    }
    Ok(entries)
}

pub(super) fn delete_entry(dir: &Path, fingerprint: &str) -> io::Result<bool> {
    if open_lookup(dir)?.is_none() {
        return Ok(false);
    }
    let db = open(dir)?;
    let deleted = db
        .execute("DELETE FROM video_asset_memory WHERE fingerprint=?1", [fingerprint])
        .map_err(sql)?;
    Ok(deleted > 0)
}

pub(super) fn clear_all(dir: &Path) -> io::Result<usize> {
    if open_lookup(dir)?.is_none() {
        return Ok(0);
    }
    let db = open(dir)?;
    let deleted = db
        .execute("DELETE FROM video_asset_memory", [])
        .map_err(sql)?;
    Ok(deleted)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn entry(key: &str, age: i64, shot: &str, start: u64) -> AssetMemoryEntry {
        AssetMemoryEntry {
            fingerprint: key.to_owned(), file_name: key.to_owned(), duration_ms: 10000,
            width: 1080, height: 1920, has_audio: true, updated_at_ms: age, hit_count: 1,
            shots: vec![serde_json::from_value(json!({"shotId":shot,"assetId":"a","startMs":start,
                "endMs":start+500,"keyframeMs":start+250,"summary":shot})).unwrap()],
        }
    }

    #[test]
    fn migrate_legacy_then_merge_and_never_reimport() {
        let root = tempfile::tempdir().unwrap();
        let other = tempfile::tempdir().unwrap();
        assert!(open_lookup(other.path()).unwrap().is_none());
        assert!(!app_db::path(other.path()).exists());
        let old = AssetMemoryStore { entries: BTreeMap::from([("v1".into(), entry("v1", 1, "old", 1000))]) };
        fs::write(root.path().join(ASSET_MEMORY_FILE), serde_json::to_vec(&old).unwrap()).unwrap();
        let conn = open_lookup(root.path()).unwrap().unwrap();
        assert_eq!(lookup(&conn,"v2","v1").unwrap().unwrap().0, "v1");
        drop(conn);
        record(root.path(), vec![("v2".into(),"v1".into(),entry("v2",2,"new",4000))]).unwrap();
        let conn = open_lookup(root.path()).unwrap().unwrap();
        assert!(lookup(&conn,"v1","v1").unwrap().is_none());
        let (_, merged) = lookup(&conn,"v2","v1").unwrap().unwrap();
        assert_eq!(merged.hit_count,2);
        assert_eq!(merged.shots.len(),2);
        assert!(root.path().join(ASSET_MEMORY_FILE).exists());
        assert!(open_lookup(other.path()).unwrap().is_none());
    }

    #[test]
    fn prunes_oldest_exactly_and_failed_import_preserves_legacy() {
        let root = tempfile::tempdir().unwrap();
        let path = root.path().join(ASSET_MEMORY_FILE);
        fs::write(&path,b"not json").unwrap();
        assert!(open_lookup(root.path()).is_err());
        assert_eq!(fs::read(&path).unwrap(), b"not json");
        let old = AssetMemoryStore::default();
        fs::write(&path,serde_json::to_vec(&old).unwrap()).unwrap();
        let updates = (0..MAX_ASSET_MEMORY_ENTRIES+2).map(|i| {
            let key = format!("k{i:04}");
            (key.clone(),key.clone(),entry(&key,1,"shot",1000))
        }).collect();
        record(root.path(),updates).unwrap();
        let conn = open_lookup(root.path()).unwrap().unwrap();
        assert!(lookup(&conn,"k0000","k0000").unwrap().is_none());
        assert!(lookup(&conn,"k0001","k0001").unwrap().is_none());
        assert!(lookup(&conn,"k0002","k0002").unwrap().is_some());
        assert_eq!(conn.query_row("SELECT COUNT(*) FROM video_asset_memory",[],|r|r.get::<_,i64>(0)).unwrap(),512);
    }

    #[test]
    fn list_delete_and_clear_entries() {
        let root = tempfile::tempdir().unwrap();
        assert!(list_all(root.path()).unwrap().is_empty());
        assert!(!delete_entry(root.path(), "missing").unwrap());
        assert_eq!(clear_all(root.path()).unwrap(), 0);
        assert!(!app_db::path(root.path()).exists());

        record(
            root.path(),
            vec![
                ("fp_old".into(), "fp_old".into(), entry("fp_old", 10, "s1", 0)),
                ("fp_new".into(), "fp_new".into(), entry("fp_new", 20, "s2", 500)),
            ],
        )
        .unwrap();
        let listed = list_all(root.path()).unwrap();
        assert_eq!(listed.len(), 2);
        assert_eq!(listed[0].fingerprint, "fp_new");
        assert!(delete_entry(root.path(), "fp_old").unwrap());
        assert!(!delete_entry(root.path(), "fp_old").unwrap());
        assert_eq!(list_all(root.path()).unwrap().len(), 1);
        assert_eq!(clear_all(root.path()).unwrap(), 1);
        assert!(list_all(root.path()).unwrap().is_empty());
    }
}
