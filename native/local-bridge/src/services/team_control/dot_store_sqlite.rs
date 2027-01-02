//! Storage-only migration for host-global Dot documents. Legacy files remain
//! untouched until an explicitly requested room deletion. A committed document
//! row is the migration marker, so stale legacy files never override new data.
use super::{HistoryDocument, read_legacy_document};
use crate::services::app_db;
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::{Value, json};
use std::{collections::BTreeMap, fs, io, path::{Path, PathBuf}};

fn location(path: &Path) -> io::Result<(PathBuf, String)> {
    let parent = path.parent().ok_or_else(|| io::Error::other("Dot path missing parent"))?;
    let (root, scope) = if parent.file_name().is_some_and(|v| v == "threads") {
        let name = path.file_stem().and_then(|v| v.to_str()).ok_or_else(|| io::Error::other("Invalid Dot room name"))?;
        (parent.parent().ok_or_else(|| io::Error::other("Missing Dot root"))?, format!("room:{name}"))
    } else {
        (parent, "index".to_owned())
    };
    let home = root.ancestors().nth(3).ok_or_else(|| io::Error::other("Missing Dot home"))?;
    Ok((home.join("agent-data"), scope))
}

fn has_schema(db: &Connection) -> io::Result<bool> {
    db.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='dot_documents')", [], |r| r.get(0)).map_err(io::Error::other)
}

fn create_schema(db: &Connection) -> io::Result<()> {
    db.execute_batch("
        CREATE TABLE IF NOT EXISTS dot_documents (
            scope TEXT PRIMARY KEY, scalar_json TEXT, queue_json TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0
        ) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS dot_messages (
            scope TEXT NOT NULL, position INTEGER NOT NULL, row_json TEXT NOT NULL,
            PRIMARY KEY(scope, position)
        ) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS dot_writer_receipts (
            scope TEXT NOT NULL, writer TEXT NOT NULL, accepted TEXT NOT NULL,
            PRIMARY KEY(scope, writer)
        ) WITHOUT ROWID;
    ").map_err(io::Error::other)
}

fn decode<T: serde::de::DeserializeOwned>(s: &str) -> io::Result<T> {
    serde_json::from_str(s).map_err(io::Error::other)
}
fn encode<T: serde::Serialize>(value: &T) -> io::Result<String> {
    serde_json::to_string(value).map_err(io::Error::other)
}

fn load_db(db: &Connection, scope: &str, default: Value) -> io::Result<Option<(HistoryDocument, bool)>> {
    let meta = db.query_row("SELECT scalar_json, queue_json, deleted FROM dot_documents WHERE scope=?1", [scope],
        |r| Ok((r.get::<_,Option<String>>(0)?,r.get::<_,String>(1)?,r.get::<_,bool>(2)?)))
        .optional().map_err(io::Error::other)?;
    let Some((scalar, queue, deleted)) = meta else { return Ok(None); };
    let value = if deleted { default } else if let Some(scalar) = scalar { decode(&scalar)? } else {
        let mut q = db.prepare("SELECT row_json FROM dot_messages WHERE scope=?1 ORDER BY position").map_err(io::Error::other)?;
        let rows = q.query_map([scope], |r| r.get::<_,String>(0)).map_err(io::Error::other)?;
        Value::Array(rows.map(|row|decode(&row.map_err(io::Error::other)?)).collect::<io::Result<Vec<_>>>()?)
    };
    let mut q = db.prepare("SELECT writer, accepted FROM dot_writer_receipts WHERE scope=?1").map_err(io::Error::other)?;
    let rows = q.query_map([scope], |r| Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?))).map_err(io::Error::other)?;
    let mut accepted = BTreeMap::new();
    for row in rows { let (writer, seq) = row.map_err(io::Error::other)?; accepted.insert(writer, seq.parse().map_err(io::Error::other)?); }
    Ok(Some((HistoryDocument {value, accepted, group_queue:decode(&queue)?}, deleted)))
}

pub(super) fn read_document(path: &Path, default: Value) -> io::Result<HistoryDocument> {
    let (dir, scope) = location(path)?;
    if let Some(db) = app_db::open_read(&dir)? {
        if has_schema(&db)? {
            // Snapshot protects reads outside the TeamControl lock as well.
            let tx = db.unchecked_transaction().map_err(io::Error::other)?;
            if let Some((doc, _)) = load_db(&tx, &scope, default.clone())? { return Ok(doc); }
        }
    }
    read_legacy_document(path, default)
}

pub(super) fn document_exists(path: &Path) -> io::Result<bool> {
    let (dir, scope) = location(path)?;
    if let Some(db) = app_db::open_read(&dir)? {
        if has_schema(&db)? {
            if let Some(deleted) = db.query_row("SELECT deleted FROM dot_documents WHERE scope=?1",[scope],|r|r.get::<_,bool>(0)).optional().map_err(io::Error::other)? {
                return Ok(!deleted);
            }
        }
    }
    Ok(path.exists())
}

pub(super) fn save_document(path: &Path, doc: &HistoryDocument) -> io::Result<()> {
    let (dir, scope) = location(path)?;
    let mut db = app_db::open_write_durable(&dir)?;
    create_schema(&db)?;
    let tx = db.transaction().map_err(io::Error::other)?;
    let rows = doc.value.as_array();
    let scalar = if rows.is_none() { Some(encode(&doc.value)?) } else { None };
    tx.execute("INSERT INTO dot_documents(scope,scalar_json,queue_json,deleted) VALUES(?1,?2,?3,0)
        ON CONFLICT(scope) DO UPDATE SET scalar_json=excluded.scalar_json,queue_json=excluded.queue_json,deleted=0
        WHERE scalar_json IS NOT excluded.scalar_json OR queue_json IS NOT excluded.queue_json OR deleted<>0",
        params![scope,scalar,encode(&doc.group_queue)?]).map_err(io::Error::other)?;
    // Rows are independent; unchanged bubbles are not rewritten.
    tx.execute("DELETE FROM dot_messages WHERE scope=?1 AND position>=?2",
        params![scope,i64::try_from(rows.map_or(0,Vec::len)).map_err(io::Error::other)?]).map_err(io::Error::other)?;
    if let Some(rows) = rows {
        let mut put = tx.prepare("INSERT INTO dot_messages(scope,position,row_json) VALUES(?1,?2,?3)
            ON CONFLICT(scope,position) DO UPDATE SET row_json=excluded.row_json WHERE row_json<>excluded.row_json").map_err(io::Error::other)?;
        for (position,row) in rows.iter().enumerate() { put.execute(params![scope,i64::try_from(position).map_err(io::Error::other)?,encode(row)?]).map_err(io::Error::other)?; }
    }
    // u64 writer sequences use decimal TEXT, not limited signed SQLite INTEGER.
    {
        let mut put = tx.prepare("INSERT INTO dot_writer_receipts(scope,writer,accepted) VALUES(?1,?2,?3)
            ON CONFLICT(scope,writer) DO UPDATE SET accepted=excluded.accepted WHERE accepted<>excluded.accepted").map_err(io::Error::other)?;
        for (writer, seq) in &doc.accepted { put.execute(params![scope,writer,seq.to_string()]).map_err(io::Error::other)?; }
    }
    tx.commit().map_err(io::Error::other)
}

// Only called after the existing, user-requested room-deletion tombstone.
pub(super) fn delete_document(path: &Path) -> io::Result<()> {
    let (dir,scope)=location(path)?;
    let mut db=app_db::open_write_durable(&dir)?;
    create_schema(&db)?;
    let tx=db.transaction().map_err(io::Error::other)?;
    tx.execute("INSERT INTO dot_documents(scope,scalar_json,queue_json,deleted) VALUES(?1,NULL,?2,1)
        ON CONFLICT(scope) DO UPDATE SET scalar_json=NULL,queue_json=excluded.queue_json,deleted=1",
        params![scope,encode(&super::GroupQueue::default())?]).map_err(io::Error::other)?;
    tx.execute("DELETE FROM dot_messages WHERE scope=?1",[&scope]).map_err(io::Error::other)?;
    tx.execute("DELETE FROM dot_writer_receipts WHERE scope=?1",[&scope]).map_err(io::Error::other)?;
    tx.commit().map_err(io::Error::other)?;
    match fs::remove_file(path) { Ok(())=>Ok(()), Err(e) if e.kind()==io::ErrorKind::NotFound=>Ok(()), Err(e)=>Err(e) }
}

/// Read both committed product history and any still-unmigrated legacy
/// documents. One read transaction prevents cleanup from overlooking a
/// concurrent import. Never scan stale legacy copies of migrated documents.
pub(crate) fn persisted_room_values(home:&Path) -> io::Result<Vec<Value>> {
    let mut migrated = std::collections::BTreeSet::new();
    let mut values = Vec::new();
    let db = app_db::open_read(&home.join("agent-data"))?;
    if let Some(db) = db.as_ref() {
        if has_schema(db)? {
            let tx = db.unchecked_transaction().map_err(io::Error::other)?;
            let mut query = tx.prepare("SELECT scope,deleted FROM dot_documents WHERE scope LIKE 'room:%'").map_err(io::Error::other)?;
            for row in query.query_map([],|r| Ok((r.get::<_,String>(0)?,r.get::<_,bool>(1)?))).map_err(io::Error::other)? {
                let (scope,deleted) = row.map_err(io::Error::other)?;
                migrated.insert(scope.clone());
                if !deleted { if let Some((doc,_))=load_db(&tx,&scope,json!([]))? { values.push(doc.value); } }
            }
            // Scan legacy only while DB snapshot is held. Also read an import
            // race conservatively: a file whose row is not yet visible is kept.
            scan_unmigrated(home,&migrated,&mut values)?;
            return Ok(values);
        }
    }
    scan_unmigrated(home,&migrated,&mut values)?;
    Ok(values)
}

fn scan_unmigrated(home:&Path,migrated:&std::collections::BTreeSet<String>,values:&mut Vec<Value>) -> io::Result<()> {
    match fs::read_dir(super::dot_root(home).join(super::THREADS_DIR_NAME)) {
        Ok(files)=>for entry in files {
            let entry=entry?;
            let path=entry.path();
            if entry.file_type()?.is_file() && path.extension().is_some_and(|e|e=="json") {
                let (_,scope)=location(&path)?;
                if !migrated.contains(&scope) { values.push(read_legacy_document(&path,json!([]))?.value); }
            }
        },
        Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
        Err(e)=>return Err(e),
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn migration_replays_authority_without_reimporting_stale_backup() {
        let home=tempfile::tempdir().unwrap();
        let path=super::super::thread_path(home.path(),"room");
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        let original=json!({"value":[{"id":"m","text":"old"}],"accepted":{"app":"7"}});
        // Legacy receipt sequences really are JSON integers.
        let mut original=original;original["accepted"]["app"]=json!(7);
        fs::write(&path,encode(&original).unwrap()).unwrap();
        assert_eq!(read_document(&path,json!([])).unwrap().accepted["app"],7);
        let mut doc=read_document(&path,json!([])).unwrap();
        doc.value[0]["text"]=json!("new");doc.accepted.insert("app".into(),8);
        save_document(&path,&doc).unwrap();
        assert_eq!(decode::<Value>(&fs::read_to_string(&path).unwrap()).unwrap(),original);
        let again=read_document(&path,json!([])).unwrap();
        assert_eq!(again.value[0]["text"],"new");assert_eq!(again.accepted["app"],8);
        assert_eq!(persisted_room_values(home.path()).unwrap(),vec![again.value]);
    }
    #[test]
    fn aborted_transaction_leaves_queue_rows_and_receipts_unchanged() {
        let home=tempfile::tempdir().unwrap();
        let path=super::super::thread_path(home.path(),"room");
        let mut doc=read_document(&path,json!([])).unwrap();
        doc.value=json!([{"id":"first"}]);doc.accepted.insert("app".into(),1);
        save_document(&path,&doc).unwrap();
        let (dir,scope)=location(&path).unwrap();
        let mut db=app_db::open_write(&dir).unwrap();
        let tx=db.transaction().unwrap();
        tx.execute("DELETE FROM dot_messages WHERE scope=?1",[&scope]).unwrap();
        tx.execute("UPDATE dot_writer_receipts SET accepted='2' WHERE scope=?1",[&scope]).unwrap();
        drop(tx);drop(db);
        let recovered=read_document(&path,json!([])).unwrap();
        assert_eq!(recovered.value,json!([{"id":"first"}]));
        assert_eq!(recovered.accepted["app"],1);
    }
}
