//! Team-owned orchestration receipts, not native conversation histories.
//! All tables are host-global and committed with the single metadata row;
//! its presence marks migration. No state is read from stale JSON afterwards.
use super::PersistedControlState;
use crate::services::app_db;
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Serialize, de::DeserializeOwned};
use std::{collections::{BTreeMap, BTreeSet}, io, path::Path};

fn schema(db: &Connection) -> io::Result<()> {
    db.execute_batch("
        CREATE TABLE IF NOT EXISTS team_control_meta (
            id INTEGER PRIMARY KEY CHECK(id=1), schema_version INTEGER NOT NULL, updated_at_ms TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS team_nodes (id TEXT PRIMARY KEY, payload TEXT NOT NULL) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS team_roots (id TEXT PRIMARY KEY, payload TEXT NOT NULL) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS team_attempts (id TEXT PRIMARY KEY, payload TEXT NOT NULL) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS team_mailbox (position INTEGER PRIMARY KEY, payload TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS team_wakeups (id TEXT PRIMARY KEY, payload TEXT NOT NULL) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS team_subscriptions (position INTEGER PRIMARY KEY, payload TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS team_tasks (id TEXT PRIMARY KEY, payload TEXT NOT NULL) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS team_legacy_room_configs (id TEXT PRIMARY KEY, payload TEXT NOT NULL) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS team_legacy_room_messages (id TEXT PRIMARY KEY, payload TEXT NOT NULL) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS team_legacy_member_cursors (id TEXT PRIMARY KEY, payload TEXT NOT NULL) WITHOUT ROWID;
    ").map_err(io::Error::other)
}

fn load_map<T: DeserializeOwned>(db: &Connection, table: &str) -> io::Result<BTreeMap<String,T>> {
    let mut query=db.prepare(&format!("SELECT id,payload FROM {table}")).map_err(io::Error::other)?;
    let rows=query.query_map([], |r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?))).map_err(io::Error::other)?;
    rows.map(|r| {
        let (id,payload)=r.map_err(io::Error::other)?;
        Ok((id,serde_json::from_str(&payload).map_err(io::Error::other)?))
    }).collect()
}

fn load_ordered<T: DeserializeOwned>(db: &Connection, table: &str) -> io::Result<Vec<T>> {
    let mut query=db.prepare(&format!("SELECT payload FROM {table} ORDER BY position")).map_err(io::Error::other)?;
    let rows=query.query_map([],|r|r.get::<_,String>(0)).map_err(io::Error::other)?;
    rows.map(|r|serde_json::from_str(&r.map_err(io::Error::other)?).map_err(io::Error::other)).collect()
}

pub(super) fn load(dir: &Path) -> io::Result<Option<PersistedControlState>> {
    let Some(db)=app_db::open_read(dir)? else {return Ok(None)};
    let tx=db.unchecked_transaction().map_err(io::Error::other)?;
    let present: bool=tx.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='team_control_meta')",[],|r|r.get(0)).map_err(io::Error::other)?;
    if !present { return Ok(None); }
    let meta=tx.query_row("SELECT schema_version,updated_at_ms FROM team_control_meta WHERE id=1",[],|r|Ok((r.get::<_,u32>(0)?,r.get::<_,String>(1)?))).optional().map_err(io::Error::other)?;
    let Some((schema_version,updated_at_ms))=meta else {return Err(io::Error::new(io::ErrorKind::InvalidData,"Team SQLite initialization marker missing"))};
    Ok(Some(PersistedControlState{
        schema_version,updated_at_ms:updated_at_ms.parse().map_err(io::Error::other)?,
        nodes:load_map(&tx,"team_nodes")?,
        roots:load_map(&tx,"team_roots")?,
        attempts:load_map(&tx,"team_attempts")?,
        mailbox:load_ordered(&tx,"team_mailbox")?,
        pending_wakeups:load_map(&tx,"team_wakeups")?,
        subscriptions:load_ordered(&tx,"team_subscriptions")?,
        tasks:load_map(&tx,"team_tasks")?,
        room_configs:load_map(&tx,"team_legacy_room_configs")?,
        room_messages:load_map(&tx,"team_legacy_room_messages")?,
        member_read_cursors:load_map(&tx,"team_legacy_member_cursors")?,
    }))
}

// These names are compile-time internal call sites; payload remains the existing
// typed serde contract, including future provider fields and exact u64 values.
fn save_map<T:Serialize>(db:&Connection,table:&str,values:&BTreeMap<String,T>)->io::Result<()> {
    let existing:BTreeSet<String>={
        let mut query=db.prepare(&format!("SELECT id FROM {table}")).map_err(io::Error::other)?;
        let rows=query.query_map([],|r|r.get::<_,String>(0)).map_err(io::Error::other)?;
        rows.collect::<Result<_,_>>().map_err(io::Error::other)?
    };
    let mut del=db.prepare(&format!("DELETE FROM {table} WHERE id=?1")).map_err(io::Error::other)?;
    for id in existing.iter().filter(|id| !values.contains_key(*id)) {
        del.execute([id]).map_err(io::Error::other)?;
    }
    let mut put=db.prepare(&format!("INSERT INTO {table}(id,payload) VALUES(?1,?2)
        ON CONFLICT(id) DO UPDATE SET payload=excluded.payload WHERE payload<>excluded.payload")).map_err(io::Error::other)?;
    for (id,value) in values {
        let payload=serde_json::to_string(value).map_err(io::Error::other)?;
        put.execute(params![id,payload]).map_err(io::Error::other)?;
    }
    Ok(())
}

fn save_ordered<T:Serialize>(db:&Connection,table:&str,values:&[T])->io::Result<()> {
    db.execute(&format!("DELETE FROM {table} WHERE position>=?1"),[i64::try_from(values.len()).map_err(io::Error::other)?]).map_err(io::Error::other)?;
    let mut put=db.prepare(&format!("INSERT INTO {table}(position,payload) VALUES(?1,?2)
        ON CONFLICT(position) DO UPDATE SET payload=excluded.payload WHERE payload<>excluded.payload")).map_err(io::Error::other)?;
    for (position,value) in values.iter().enumerate() {
        let payload=serde_json::to_string(value).map_err(io::Error::other)?;
        put.execute(params![i64::try_from(position).map_err(io::Error::other)?,payload]).map_err(io::Error::other)?;
    }
    Ok(())
}

pub(super) fn save(dir:&Path,state:&PersistedControlState)->io::Result<()> {
    let mut db=app_db::open_write_durable(dir)?;
    let tx=db.transaction().map_err(io::Error::other)?;
    schema(&tx)?;
    save_map(&tx,"team_nodes",&state.nodes)?;
    save_map(&tx,"team_roots",&state.roots)?;
    save_map(&tx,"team_attempts",&state.attempts)?;
    save_ordered(&tx,"team_mailbox",&state.mailbox)?;
    save_map(&tx,"team_wakeups",&state.pending_wakeups)?;
    save_ordered(&tx,"team_subscriptions",&state.subscriptions)?;
    save_map(&tx,"team_tasks",&state.tasks)?;
    save_map(&tx,"team_legacy_room_configs",&state.room_configs)?;
    save_map(&tx,"team_legacy_room_messages",&state.room_messages)?;
    save_map(&tx,"team_legacy_member_cursors",&state.member_read_cursors)?;
    tx.execute("INSERT INTO team_control_meta(id,schema_version,updated_at_ms) VALUES(1,?1,?2)
        ON CONFLICT(id) DO UPDATE SET schema_version=excluded.schema_version,updated_at_ms=excluded.updated_at_ms
        WHERE schema_version<>excluded.schema_version OR updated_at_ms<>excluded.updated_at_ms",
        params![state.schema_version,state.updated_at_ms.to_string()]).map_err(io::Error::other)?;
    tx.commit().map_err(io::Error::other)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::team_control::store::ControlStore;
    #[test]
    fn empty_db_does_not_resurrect_legacy_state_and_backup_survives() {
        let home=tempfile::tempdir().unwrap();
        let store=ControlStore::new(home.path());
        let path=store.state_path();
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        let mut original=PersistedControlState::default();
        original.member_read_cursors.insert("legacy".into(),u64::MAX);
        let bytes=serde_json::to_vec(&original).unwrap();
        std::fs::write(&path,&bytes).unwrap();
        let (migrated,_)=store.load_and_recover(1).unwrap();
        assert_eq!(migrated.member_read_cursors["legacy"],u64::MAX);
        store.save(&PersistedControlState::default()).unwrap();
        let (after,_)=store.load_and_recover(2).unwrap();
        assert!(after.member_read_cursors.is_empty());
        assert_eq!(std::fs::read(path).unwrap(),bytes);
    }

    #[test]
    fn failed_transaction_preserves_every_prior_record() {
        let home=tempfile::tempdir().unwrap();
        let dir=home.path().join("agent-data");
        let mut original=PersistedControlState::default();
        original.member_read_cursors.insert("kept".into(),7);
        save(&dir,&original).unwrap();
        // Force a late transaction error after the earlier row changes.
        let db=app_db::open_write(&dir).unwrap();
        db.execute_batch("CREATE TRIGGER reject_team_meta BEFORE UPDATE ON team_control_meta BEGIN SELECT RAISE(ABORT,'forced failure'); END;").unwrap();
        drop(db);
        let mut next=PersistedControlState::default();
        next.updated_at_ms=10;
        assert!(save(&dir,&next).is_err());
        let recovered=load(&dir).unwrap().unwrap();
        assert_eq!(recovered.member_read_cursors["kept"],7);
        assert_eq!(recovered.updated_at_ms,0);
    }
}
