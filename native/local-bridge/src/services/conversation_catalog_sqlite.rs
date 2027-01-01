//! Incremental profile-local catalog storage. Callers own the SQLite transaction.
use super::{catalog_key,CatalogTombstone,ConversationCatalogRow,ConversationCatalogSnapshot,ProviderId};
use rusqlite::{Connection,OptionalExtension,params};
use std::{collections::{BTreeMap,HashSet},io};

pub(super) fn sql(error:rusqlite::Error)->io::Error{io::Error::other(error)}
fn invalid(message:&str)->io::Error{io::Error::new(io::ErrorKind::InvalidData,message)}
fn schema(conn:&Connection)->io::Result<()>{
    conn.execute_batch("
        CREATE TABLE IF NOT EXISTS catalog_meta(
            profile TEXT PRIMARY KEY,updated_at_ms INTEGER NOT NULL,revision INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS catalog_rows(
            provider_key TEXT NOT NULL,id TEXT NOT NULL,updated_at_ms INTEGER NOT NULL,
            is_running INTEGER NOT NULL,row_json TEXT NOT NULL,PRIMARY KEY(provider_key,id)) WITHOUT ROWID;
        CREATE INDEX IF NOT EXISTS catalog_rows_order
            ON catalog_rows(updated_at_ms DESC,is_running DESC,id,provider_key);
        CREATE TABLE IF NOT EXISTS catalog_tombstones(
            provider_key TEXT NOT NULL,id TEXT NOT NULL,PRIMARY KEY(provider_key,id)) WITHOUT ROWID;
    ").map_err(sql)
}
pub(super) fn read(conn:&Connection,profile:&str)->io::Result<Option<ConversationCatalogSnapshot>>{
    let present=conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='catalog_meta')",
        [],|r|r.get::<_,bool>(0)).map_err(sql)?;
    if !present{return Ok(None);}
    let meta=conn.query_row("SELECT profile,updated_at_ms,revision FROM catalog_meta",[],
        |r|Ok((r.get::<_,String>(0)?,r.get::<_,i64>(1)?,r.get::<_,i64>(2)?))).optional().map_err(sql)?;
    let Some((actual,updated_at_ms,revision))=meta else{return Err(invalid("catalog initialization marker missing"));};
    if actual!=profile{return Err(invalid("catalog profile mismatch"));}
    let mut rows=Vec::new();
    let mut stmt=conn.prepare("SELECT provider_key,id,row_json FROM catalog_rows ORDER BY updated_at_ms DESC,is_running DESC,id,provider_key").map_err(sql)?;
    let iter=stmt.query_map([],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?))).map_err(sql)?;
    for result in iter{
        let (provider,id,json)=result.map_err(sql)?;
        let row:ConversationCatalogRow=serde_json::from_str(&json).map_err(io::Error::other)?;
        if catalog_key(&row)!=(provider,id){return Err(invalid("catalog row key mismatch"));}
        rows.push(row);
    }
    let mut tombstones=Vec::new();
    let mut stmt=conn.prepare("SELECT provider_key,id FROM catalog_tombstones ORDER BY provider_key,id").map_err(sql)?;
    let iter=stmt.query_map([],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?))).map_err(sql)?;
    for result in iter{
        let (provider,id)=result.map_err(sql)?;
        let provider=ProviderId::parse(&provider).ok_or_else(||invalid("invalid catalog tombstone provider"))?;
        tombstones.push(CatalogTombstone{provider,id});
    }
    rows.retain(|row|!super::tombstoned(&tombstones,row));
    Ok(Some(ConversationCatalogSnapshot{profile:actual,updated_at_ms,revision:u64::try_from(revision).map_err(io::Error::other)?,rows,tombstones}))
}
pub(super) fn save(conn:&Connection,old:Option<&ConversationCatalogSnapshot>,next:&ConversationCatalogSnapshot)->io::Result<()>{
    if old.is_none(){schema(conn)?;}
    let previous:BTreeMap<_,_>=old.into_iter().flat_map(|s|s.rows.iter()).map(|r|(catalog_key(r),r)).collect();
    let current:BTreeMap<_,_>=next.rows.iter().map(|r|(catalog_key(r),r)).collect();
    for key in previous.keys().filter(|key|!current.contains_key(*key)){
        conn.execute("DELETE FROM catalog_rows WHERE provider_key=?1 AND id=?2",params![key.0,key.1]).map_err(sql)?;
    }
    for (key,row) in current{
        if previous.get(&key).is_some_and(|prev|*prev==row){continue;}
        let json=serde_json::to_string(row).map_err(io::Error::other)?;
        conn.execute("INSERT INTO catalog_rows(provider_key,id,updated_at_ms,is_running,row_json)
            VALUES(?1,?2,?3,?4,?5) ON CONFLICT(provider_key,id) DO UPDATE SET
                updated_at_ms=excluded.updated_at_ms,is_running=excluded.is_running,row_json=excluded.row_json",
            params![key.0,key.1,row.updated_at_ms,row.is_running,json]).map_err(sql)?;
    }
    let previous:HashSet<_>=old.into_iter().flat_map(|s|s.tombstones.iter()).map(|t|(t.provider.as_str(),t.id.as_str())).collect();
    let current:HashSet<_>=next.tombstones.iter().map(|t|(t.provider.as_str(),t.id.as_str())).collect();
    for key in current.difference(&previous){
        conn.execute("INSERT INTO catalog_tombstones(provider_key,id) VALUES(?1,?2)",params![key.0,key.1]).map_err(sql)?;
    }
    if !previous.is_subset(&current){return Err(invalid("catalog tombstone removal"));}
    if old.is_none_or(|s|s.updated_at_ms!=next.updated_at_ms||s.revision!=next.revision){
        conn.execute("INSERT INTO catalog_meta(profile,updated_at_ms,revision) VALUES(?1,?2,?3)
            ON CONFLICT(profile) DO UPDATE SET updated_at_ms=excluded.updated_at_ms,revision=excluded.revision",
            params![next.profile,next.updated_at_ms,i64::try_from(next.revision).map_err(io::Error::other)?]).map_err(sql)?;
    }
    Ok(())
}
