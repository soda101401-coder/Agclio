//! App-owned offline transcript rows. Native CLI stores remain authoritative.
use super::{ThreadIndex, UnifiedThread, UnifiedThreadSummary, native_history_key, native_product_id, summarize_thread, read_legacy_index, read_legacy_thread, thread_file_key};
use crate::services::app_db;
use rusqlite::{Connection, OptionalExtension, Transaction, params};
use std::{collections::HashSet, fs, io, path::Path, time::{SystemTime, UNIX_EPOCH}};
fn err(e: rusqlite::Error) -> io::Error { io::Error::other(e) }
fn json_err(e: serde_json::Error) -> io::Error { io::Error::new(io::ErrorKind::InvalidData,e) }
fn dir(root: &Path) -> io::Result<&Path> {
    root.parent().ok_or_else(||io::Error::other("missing history profile"))
}
fn now() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis().min(i64::MAX as u128) as i64
}
fn initialized(conn: &Connection) -> io::Result<bool> {
    let exists:bool=conn.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='history_migrated')",[], |r|r.get(0)).map_err(err)?;
    if !exists{return Ok(false)}
    let version=conn.query_row("SELECT version FROM history_migrated",[],|r|r.get::<_,i64>(0)).optional().map_err(err)?;
    if version==Some(1){Ok(true)}else{Err(io::Error::new(io::ErrorKind::InvalidData,"invalid history migration version"))}
}
fn setup(conn: &mut Connection, root: &Path) -> io::Result<()> {
    if initialized(conn)? { return Ok(()); }
    super::cleanup::finish_pending(root)?;
    let tx = conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate).map_err(err)?;
    if initialized(&tx)? { return Ok(()); }
    tx.execute_batch("CREATE TABLE history_threads (
        id TEXT PRIMARY KEY NOT NULL, native_id TEXT, updated_ms INTEGER NOT NULL, modified_ms INTEGER NOT NULL,
        summary TEXT NOT NULL, metadata TEXT, indexed INTEGER NOT NULL);
        CREATE INDEX history_recency ON history_threads(indexed,updated_ms DESC,id);
        CREATE INDEX history_native ON history_threads(indexed,native_id);
        CREATE TABLE history_messages (
        thread_id TEXT NOT NULL, ordinal INTEGER NOT NULL, payload TEXT NOT NULL,
        PRIMARY KEY(thread_id,ordinal));
        CREATE TABLE history_migrated(version INTEGER PRIMARY KEY);").map_err(err)?;
    let mut indexed_files=HashSet::new();
    for summary in read_legacy_index(root)?.threads {
        indexed_files.insert(thread_file_key(&summary.id)?);
        let thread = read_legacy_thread(root,&summary.id)?;
        let modified = std::fs::metadata(root.join("threads").join(thread_file_key(&summary.id)?))
            .and_then(|m|m.modified()).ok().and_then(|m|m.duration_since(UNIX_EPOCH).ok())
            .map(|d|d.as_millis().min(i64::MAX as u128) as i64).unwrap_or(summary.updated_at);
        if summary.native_key.as_ref().is_some_and(|key|
            native_history_key(root,key.provider,&key.conversation_id).ok().as_ref()!=Some(key)
                || native_product_id(key)!=summary.id)
            || thread.as_ref().is_some_and(|t| t.native_key != summary.native_key) {
            return Err(io::Error::new(io::ErrorKind::InvalidData,"history migration owner mismatch"));
        }
        write(&tx,&summary,thread.as_ref(),modified,true)?;
    }
    // Legacy GET(provider,id) could access a native-v2 file before its
    // separately committed index update, or when the old index was missing.
    // Preserve only that exact, verified owner path, without publishing it
    // to list/search/catalog or reattaching an orphan legacy group.
    let entries=match fs::read_dir(root.join("threads")) {
        Ok(entries)=>Some(entries),
        Err(e) if e.kind()==io::ErrorKind::NotFound=>None,
        Err(e)=>return Err(e),
    };
    for entry in entries.into_iter().flatten() {
        let entry=entry?;
        if !entry.file_type()?.is_file(){continue}
        let filename=entry.file_name();
        let Some(name)=filename.to_str() else{continue};
        if !name.starts_with("session-v2-") || !name.ends_with(".json") || indexed_files.contains(name){continue}
        let bytes=fs::read(entry.path())?;
        let Ok(thread)=serde_json::from_slice::<UnifiedThread>(&bytes) else{continue};
        let Some(key)=thread.native_key.as_ref() else{continue};
        if native_history_key(root,key.provider,&key.conversation_id).ok().as_ref()!=Some(key)
            || thread.id!=native_product_id(key)
            || thread_file_key(&thread.id).ok().as_deref()!=Some(name){continue}
        let modified=entry.metadata()?.modified()?.duration_since(UNIX_EPOCH).ok()
            .map(|d|d.as_millis().min(i64::MAX as u128) as i64).unwrap_or(thread.updated_at);
        write(&tx,&summarize_thread(&thread),Some(&thread),modified,false)?;
    }
    tx.execute("INSERT INTO history_migrated VALUES(1)",[]).map_err(err)?;
    tx.commit().map_err(err)
}
fn open(root: &Path) -> io::Result<Option<Connection>> {
    if let Some(conn)=app_db::open_read(dir(root)?)? {
        if initialized(&conn)? { return Ok(Some(conn)); }
    }
    match std::fs::symlink_metadata(root.join("index.json")) {
        Ok(_) => {},
        Err(e) if e.kind()==io::ErrorKind::NotFound => {
            // No index does not imply no native history. Avoid creating an
            // empty database on a genuinely empty profile.
            let mut entries=match fs::read_dir(root.join("threads")) {
                Ok(entries)=>entries,
                Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(None),
                Err(e)=>return Err(e),
            };
            if !entries.any(|entry|entry.map(|e|e.file_name().to_string_lossy().starts_with("session-v2-")).unwrap_or(true)){return Ok(None)}
        },
        Err(e)=>return Err(e),
    }
    let mut conn=app_db::open_write(dir(root)?)?;
    setup(&mut conn,root)?;
    Ok(Some(conn))
}
fn writable(root: &Path) -> io::Result<app_db::PooledWriteConn> {
    let mut conn=app_db::checkout_write(dir(root)?)?;
    setup(&mut conn,root)?;
    Ok(conn)
}
fn read_index(conn:&Connection) -> io::Result<ThreadIndex> {
    let mut stmt=conn.prepare("SELECT summary FROM history_threads WHERE indexed=1 ORDER BY updated_ms DESC,id").map_err(err)?;
    let rows=stmt.query_map([],|r|r.get::<_,String>(0)).map_err(err)?;
    let mut threads=Vec::new();
    for row in rows { threads.push(serde_json::from_str(&row.map_err(err)?).map_err(json_err)?); }
    Ok(ThreadIndex{threads})
}
pub(super) fn index(root: &Path) -> io::Result<ThreadIndex> {
    let Some(conn)=open(root)? else {return Ok(ThreadIndex::default())};
    read_index(&conn)
}
pub(super) fn identity_index(root:&Path,id:&str) -> io::Result<ThreadIndex> {
    let Some(conn)=open(root)? else{return Ok(ThreadIndex::default())};
    // OR + ORDER BY selected the recency index and scanned all visible rows.
    // Split into two point lookups under the same snapshot; exclude duplicate
    // product/native identity and keep the exact previous ordering.
    let tx=conn.unchecked_transaction().map_err(err)?;
    let mut threads:Vec<UnifiedThreadSummary>=Vec::new();
    for query in [
        "SELECT summary FROM history_threads WHERE indexed=1 AND id=?1",
        "SELECT summary FROM history_threads WHERE indexed=1 AND native_id=?1 AND id<>?1",
    ] {
        let mut stmt=tx.prepare(query).map_err(err)?;
        for row in stmt.query_map([id],|r|r.get::<_,String>(0)).map_err(err)? {
            threads.push(serde_json::from_str(&row.map_err(err)?).map_err(json_err)?);
        }
    }
    threads.sort_by(|a,b|b.updated_at.cmp(&a.updated_at).then_with(||a.id.cmp(&b.id)));
    Ok(ThreadIndex{threads})
}
pub(super) fn recent(root:&Path,limit:usize)->io::Result<Vec<UnifiedThreadSummary>> {
    let Some(conn)=open(root)? else{return Ok(Vec::new())};
    let mut stmt=conn.prepare("SELECT summary FROM history_threads WHERE indexed=1 ORDER BY updated_ms DESC,id LIMIT ?1").map_err(err)?;
    let mut rows=Vec::new();
    for row in stmt.query_map([i64::try_from(limit).map_err(io::Error::other)?],|r|r.get::<_,String>(0)).map_err(err)? {
        rows.push(serde_json::from_str(&row.map_err(err)?).map_err(json_err)?);
    }
    Ok(rows)
}
/// Apply the exact Rust summary predicate in recency order, stopping the
/// SQLite cursor after the requested number of matches. SQLite NOCASE/LIKE is
/// not equivalent to Rust Unicode lowercasing, and LIMIT before filtering
/// would drop older matches; neither is used here.
pub(super) fn recent_matching(root:&Path,limit:usize,mut matches:impl FnMut(&UnifiedThreadSummary)->bool)->io::Result<Vec<UnifiedThreadSummary>> {
    if limit==0 {return Ok(Vec::new())}
    let Some(conn)=open(root)? else{return Ok(Vec::new())};
    let mut stmt=conn.prepare("SELECT summary FROM history_threads WHERE indexed=1 ORDER BY updated_ms DESC,id").map_err(err)?;
    let mut rows=Vec::new();
    for row in stmt.query_map([],|r|r.get::<_,String>(0)).map_err(err)? {
        let summary:UnifiedThreadSummary=serde_json::from_str(&row.map_err(err)?).map_err(json_err)?;
        if matches(&summary) {
            rows.push(summary);
            if rows.len()==limit {break;}
        }
    }
    Ok(rows)
}
// Catalog may call this while holding a write transaction in the shared database.
// Never migrate, acquire a Rust history lock or change any SQLite state here.
pub(super) fn existing_index(root:&Path) -> io::Result<Option<ThreadIndex>> {
    let Some(conn)=app_db::open_read(dir(root)?)? else{return Ok(None)};
    if !initialized(&conn)? {return Ok(None)}
    read_index(&conn).map(Some)
}
/// Cold catalog ownership depends only on the legacy metadata's binding,
/// never on message contents. Keep it read-only even when another subsystem
/// holds an IMMEDIATE transaction on the shared database.
pub(super) fn existing_thread_metadata(root:&Path,id:&str) -> io::Result<Option<UnifiedThread>> {
    let Some(conn)=app_db::open_read(dir(root)?)? else{return Ok(None)};
    if !initialized(&conn)? {return Ok(None)}
    read_thread_metadata(&conn,id)
}
pub(super) fn thread(root: &Path, id: &str) -> io::Result<Option<UnifiedThread>> {
    let Some(conn)=open(root)? else {return Ok(None)};
    read_thread(&conn,id)
}
fn read_thread_metadata(conn:&Connection,id:&str) -> io::Result<Option<UnifiedThread>> {
    let metadata: Option<Option<String>>=conn.query_row("SELECT metadata FROM history_threads WHERE id=?1",[id],|r|r.get(0)).optional().map_err(err)?;
    let Some(Some(metadata))=metadata else {return Ok(None)};
    let thread: UnifiedThread=serde_json::from_str(&metadata).map_err(json_err)?;
    if thread.id != id {return Err(io::Error::new(io::ErrorKind::InvalidData,"history row identity mismatch"));}
    Ok(Some(thread))
}
fn read_thread(conn:&Connection,id:&str) -> io::Result<Option<UnifiedThread>> {
    let tx=conn.unchecked_transaction().map_err(err)?;
    let Some(mut thread)=read_thread_metadata(&tx,id)? else{return Ok(None)};
    let mut stmt=tx.prepare("SELECT payload FROM history_messages WHERE thread_id=?1 ORDER BY ordinal").map_err(err)?;
    for payload in stmt.query_map([id],|r|r.get::<_,String>(0)).map_err(err)? {
        thread.messages.push(serde_json::from_str(&payload.map_err(err)?).map_err(json_err)?);
    }
    Ok(Some(thread))
}
fn write(tx: &Transaction<'_>, summary: &UnifiedThreadSummary, thread: Option<&UnifiedThread>, modified: i64, indexed:bool) -> io::Result<()> {
    let metadata = thread.map(|t| {
        serde_json::to_string(&UnifiedThread {
            id:t.id.clone(), native_key:t.native_key.clone(), title:t.title.clone(),
            primary_agent:t.primary_agent.clone(), workspace_uri:t.workspace_uri.clone(),
            created_at:t.created_at, updated_at:t.updated_at, engine_bindings:t.engine_bindings.clone(),
            messages:Vec::new(),
        })
    }).transpose().map_err(json_err)?;
    let summary_json=serde_json::to_string(summary).map_err(json_err)?;
    tx.execute("INSERT INTO history_threads(id,native_id,updated_ms,modified_ms,summary,metadata,indexed) VALUES(?1,?2,?3,?4,?5,?6,?7)
        ON CONFLICT(id) DO UPDATE SET native_id=excluded.native_id,updated_ms=excluded.updated_ms,modified_ms=excluded.modified_ms,summary=excluded.summary,metadata=excluded.metadata,indexed=excluded.indexed",
        params![summary.id,summary.native_key.as_ref().map(|k|k.conversation_id.as_str()),summary.updated_at,modified,summary_json,metadata,indexed]).map_err(err)?;
    if let Some(thread)=thread {
        let mut stmt=tx.prepare("INSERT INTO history_messages(thread_id,ordinal,payload) VALUES(?1,?2,?3)
            ON CONFLICT(thread_id,ordinal) DO UPDATE SET payload=excluded.payload WHERE payload IS NOT excluded.payload").map_err(err)?;
        for (i,msg) in thread.messages.iter().enumerate() {
            stmt.execute(params![thread.id,i64::try_from(i).map_err(io::Error::other)?,serde_json::to_string(msg).map_err(json_err)?]).map_err(err)?;
        }
        tx.execute("DELETE FROM history_messages WHERE thread_id=?1 AND ordinal>=?2",params![thread.id,i64::try_from(thread.messages.len()).map_err(io::Error::other)?]).map_err(err)?;
    }
    Ok(())
}
fn delete(tx: &Transaction<'_>, id: &str) -> io::Result<()> {
    tx.execute("DELETE FROM history_messages WHERE thread_id=?1",[id]).map_err(err)?;
    tx.execute("DELETE FROM history_threads WHERE id=?1",[id]).map_err(err)?;
    Ok(())
}
pub(super) fn upsert(root:&Path, summary:&UnifiedThreadSummary, thread:&UnifiedThread, migrated:Option<&str>) -> io::Result<()> {
    let mut conn=writable(root)?;
    let tx=conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate).map_err(err)?;
    write(&tx,summary,Some(thread),now(),true)?;
    if let Some(old)=migrated.filter(|old|*old!=thread.id.as_str()) {delete(&tx,old)?;}
    tx.commit().map_err(err)
}
pub(super) fn remove(root:&Path,id:&str) -> io::Result<()> {
    let mut conn=writable(root)?;
    let tx=conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate).map_err(err)?;
    delete(&tx,id)?;
    tx.commit().map_err(err)
}
pub(super) fn cleanup(root: &Path, cutoff: Option<u64>) -> io::Result<u64> {
    let read = if cutoff.is_none() {
        let Some(read)=app_db::open_read(dir(root)?)? else{return Ok(0)};
        if !initialized(&read)? { return Ok(0); }
        read
    } else {
        let Some(read)=open(root)? else{return Ok(0)};
        read
    };
    drop(read);
    app_db::evict_cached(dir(root)?);
    let mut conn=writable(root)?;
    let tx=conn.transaction_with_behavior(rusqlite::TransactionBehavior::Immediate).map_err(err)?;
    let cutoff=cutoff.and_then(|c|i64::try_from(c).ok()).unwrap_or(i64::MAX);
    let mut stmt=tx.prepare("SELECT id FROM history_threads WHERE modified_ms < ?1").map_err(err)?;
    let rows=stmt.query_map([cutoff],|r|r.get::<_,String>(0)).map_err(err)?
        .collect::<Result<Vec<_>,_>>().map_err(err)?;
    drop(stmt);
    for id in &rows { delete(&tx,id)?; }
    tx.commit().map_err(err)?;
    if rows.is_empty(){return Ok(0)}
    // Explicit user cleanup may reclaim shared db free pages; don't report
    // logical payload lengths as actual disk space. A busy reader or lack of
    // disk space can prevent compaction but must not undo committed deletion.
    let db_path=app_db::path(dir(root)?);
    let bytes=||std::fs::metadata(&db_path).map(|m|m.len()).unwrap_or(0);
    let before=bytes();
    if let Err(e)=conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE); VACUUM; PRAGMA wal_checkpoint(TRUNCATE);"){
        eprintln!("agclio: history cleanup compaction unavailable: {e}");
    }
    Ok(before.saturating_sub(bytes()))
}
