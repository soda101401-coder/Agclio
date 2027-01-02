//! Single authoritative at-rest snapshot resolver. Legacy JSON is read lazily,
//! retired on first mutation, and never rewritten after promotion.
use super::{cold_history::{self,RecoveryHeader},sqlite_rows::{self,Checkpoint},snapshot_file_path};
use crate::{services::app_db,session_runtime::types::{ProviderId,SessionKey,SessionSnapshot}};
use rusqlite::{Connection,OptionalExtension,params};
use std::{collections::HashSet,fs,io,path::{Path,PathBuf}};
fn invalid(s:&str)->io::Error{io::Error::new(io::ErrorKind::InvalidData,s)}
fn home(dir:&Path)->&Path{dir.parent().and_then(Path::parent).expect("session runtime directory layout")}
fn table(conn:&Connection)->io::Result<bool>{Ok(conn.query_row("SELECT 1 FROM sqlite_master WHERE type='table' AND name='runtime_snapshot'",[],|r|r.get::<_,i64>(0)).optional().map_err(io::Error::other)?.is_some())}
fn open(dir:&Path,key:&SessionKey)->io::Result<Option<Connection>>{
    let root=sqlite_rows::profile_root(home(dir),key)?;
    let Some(conn)=app_db::open_read(&root)? else{return Ok(None)};
    if table(&conn)?{Ok(Some(conn))}else{Ok(None)}
}
fn regular(path:&Path)->io::Result<bool>{match fs::symlink_metadata(path){Ok(meta) if meta.is_file()=>Ok(true),Ok(_)=>Err(invalid("runtime snapshot path not a regular file")),Err(e) if e.kind()==io::ErrorKind::NotFound=>Ok(false),Err(e)=>Err(e)}}
fn source(dir:&Path,key:&SessionKey)->(PathBuf,PathBuf){let path=snapshot_file_path(dir,key);let backup=path.with_extension("json.sqlite-migrated-v1");(path,backup)}
fn read_legacy(path:&Path,key:&SessionKey)->io::Result<SessionSnapshot>{
    let row:SessionSnapshot=serde_json::from_reader(io::BufReader::new(fs::File::open(path)?)).map_err(io::Error::other)?;
    if row.key!=*key{return Err(invalid("runtime legacy snapshot owner mismatch"))} Ok(row)
}
// Read the raw epoch and native receipts; callers own recovery normalization.
pub(super) fn read(dir:&Path,key:&SessionKey)->io::Result<Option<SessionSnapshot>>{
    if let Some(conn)=open(dir,key)?{if let Some(row)=sqlite_rows::read(&conn,key)?{return Ok(Some(row));}}
    let (path,backup)=source(dir,key);
    if regular(&backup)?{return Err(invalid("runtime SQL missing retired legacy owner"));}
    if regular(&path)?{return read_legacy(&path,key).map(Some)}
    Ok(None)
}
// Hold the existing persistence shard across legacy retirement + SQL commit.
// Hot SQL checkpoint performs no legacy body decode or full SQLite read.
pub(super) fn persist(dir:&Path,batch:&Checkpoint,ready:bool)->io::Result<()> {
    if !ready {
    let (path,backup)=source(dir,&batch.key);
    // Continue to detect a broken legacy directory: otherwise a failure to
    // retire an older source could masquerade as a missing session.
    match fs::metadata(dir){Ok(m) if m.is_dir()=>{},Ok(_)=>return Err(invalid("runtime snapshot directory invalid")),Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Err(e)=>return Err(e)}
    if regular(&path)? { sqlite_rows::migrate_legacy(home(dir),&batch.key)?; }
    else if regular(&backup)?{fs::File::open(dir)?.sync_all()?;if batch.expected.is_none(){return Err(invalid("runtime retired legacy owner not loaded"));}}
    }
    let root=sqlite_rows::profile_root(home(dir),&batch.key)?;
    let mut conn=app_db::checkout_write(&root)?;
    if ready{sqlite_rows::commit_existing(&mut conn,batch)}else{sqlite_rows::commit_batch(&mut conn,batch)}.map(|_|())
}
pub(super) fn persist_ready_batch(root:&Path,batches:&[&Checkpoint])->io::Result<()> {
    let mut conn=app_db::checkout_write(root)?;
    sqlite_rows::commit_existing_many(&mut conn,batches)
}

// One exact read transaction for SQL search. Decoding into the caller's
// public TextMessage projection skips tool/reasoning payloads row-by-row.
pub(super) fn search<T>(dir:&Path,key:&SessionKey,sql:impl FnOnce(&str,&mut dyn Iterator<Item=io::Result<String>>)->io::Result<(T,bool)>,legacy:impl FnOnce(&Path)->io::Result<T>)->io::Result<Option<T>>{
    if let Some(conn)=open(dir,key)?{
        let tx=conn.unchecked_transaction().map_err(io::Error::other)?;
        let row=tx.query_row("SELECT header,message_count FROM runtime_snapshot WHERE profile=?1 AND provider=?2 AND conversation=?3",params![&key.profile,key.provider.as_str(),&key.conversation_id],|r|Ok((r.get::<_,String>(0)?,r.get::<_,i64>(1)?))).optional().map_err(io::Error::other)?;
        if let Some((header,count))=row{
            let mut stmt=tx.prepare("SELECT ordinal,payload FROM runtime_message WHERE profile=?1 AND provider=?2 AND conversation=?3 ORDER BY ordinal").map_err(io::Error::other)?;
            let mut rows=stmt.query(params![&key.profile,key.provider.as_str(),&key.conversation_id]).map_err(io::Error::other)?;
            let mut ordinal=0i64;
            let mut failed=false;
            let mut iter=std::iter::from_fn(||{
                if failed{return None;}
                match rows.next(){
                    Ok(Some(row))=>{let actual=row.get::<_,i64>(0).map_err(io::Error::other); if actual.ok()!=Some(ordinal){failed=true;return Some(Err(invalid("runtime SQL message ordinal gap")))} ordinal+=1;Some(row.get(1).map_err(io::Error::other))},
                    Ok(None)=>None,Err(e)=>{failed=true;Some(Err(io::Error::other(e)))}
                }
            });
            let (value,inspected_body)=sql(&header,&mut iter)?;
            // A denied header is authoritative for search visibility. Do not
            // step the message cursor (even to count): private payloads need
            // neither decoding nor budget consumption. Public readers must
            // consume every row themselves so their byte accounting is exact.
            if !inspected_body{return Ok(Some(value));}
            if iter.next().is_some(){return Err(invalid("runtime SQL search reader did not consume the body"));}
            drop(iter);
            if failed||ordinal!=count{return Err(invalid("runtime SQL message count mismatch"))}
            return Ok(Some(value));
        }
    }
    let (path,backup)=source(dir,key);
    if regular(&backup)?{return Err(invalid("runtime SQL missing retired legacy owner"));}
    if regular(&path)?{legacy(&path).map(Some)}else{Ok(None)}
}

pub(super) enum Entry{Sql(SessionKey,Option<RecoveryHeader>),Legacy(SessionKey,Option<RecoveryHeader>)}
impl Entry{pub(super) fn parts(self)->(SessionKey,Option<RecoveryHeader>){match self{Self::Sql(k,h)|Self::Legacy(k,h)=>(k,h)}}}
fn profile_entries(dir:&Path,root:&Path,profile:&str)->io::Result<Vec<Entry>>{
    let Some(conn)=app_db::open_read(root)? else{return Ok(Vec::new())};
    if !table(&conn)?{return Ok(Vec::new());}
    let mut stmt=conn.prepare("SELECT provider,conversation,recovery,revision FROM runtime_snapshot WHERE profile=?1").map_err(io::Error::other)?;
    let mut query=stmt.query([profile]).map_err(io::Error::other)?;
    let mut output=Vec::new();
    while let Some(row)=query.next().map_err(io::Error::other)?{
        let raw:String=row.get(0).map_err(io::Error::other)?;
        let provider=ProviderId::parse(&raw).filter(|p|p.as_str()==raw).ok_or_else(||invalid("runtime SQL provider invalid"))?;
        let id:String=row.get(1).map_err(io::Error::other)?;
        let key=SessionKey::validated(profile,provider,&id).map_err(|_|invalid("runtime SQL owner invalid"))?;
        if key.conversation_id!=id{return Err(invalid("runtime SQL owner invalid"))}
        let header:Option<String>=row.get(2).map_err(io::Error::other)?;
        let rev:Vec<u8>=row.get(3).map_err(io::Error::other)?;
        let header=header.and_then(|v|serde_json::from_str::<RecoveryHeader>(&v).ok()).filter(|h|h.key==key && h.valid_for(&snapshot_file_path(dir,&key)) && rev.as_slice()==h.revision.to_be_bytes());
        output.push(Entry::Sql(key,header));
    }
    Ok(output)
}
// Collect each independent source; one corrupt profile must not obscure other
// valid directory rows. Workspace deletion treats any error conservatively.
pub(super) fn entries(dir:&Path)->Vec<io::Result<Entry>>{
    let mut rows=Vec::new();let mut covered=HashSet::new();let mut backups=HashSet::new();
    let profiles=home(dir).join("agent-data/profiles");
    match fs::read_dir(profiles){Ok(entries)=>for entry in entries{
        let result=(||->io::Result<Vec<Entry>>{let entry=entry?;if !entry.file_type()?.is_dir(){return Ok(Vec::new())}let name=entry.file_name();let Some(profile)=name.to_str().filter(|p|crate::session_runtime::types::valid_profile(p))else{return Ok(Vec::new())};profile_entries(dir,&entry.path(),profile)})();
        match result{Ok(entries)=>for entry in entries{if let Entry::Sql(key,_)=&entry{let (path,backup)=source(dir,key);covered.insert(path);backups.insert(backup);}rows.push(Ok(entry));},Err(e)=>rows.push(Err(e))}
    },Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Err(e)=>rows.push(Err(e))}
    match fs::read_dir(dir){Ok(entries)=>for entry in entries{
        let result=(||->io::Result<Option<Entry>>{let path=entry?.path();
            if path.extension().and_then(|s|s.to_str())==Some("sqlite-migrated-v1")&&!backups.contains(&path){return Err(invalid("runtime SQL missing retired legacy backup"));}
            if path.extension().and_then(|s|s.to_str())!=Some("json")||covered.contains(&path){return Ok(None)}
            if let Some(header)=cold_history::read_header(&path){return Ok(Some(Entry::Legacy(header.key.clone(),Some(header))))}
            let raw:SessionSnapshot=serde_json::from_reader(io::BufReader::new(fs::File::open(&path)?)).map_err(io::Error::other)?;
            if snapshot_file_path(dir,&raw.key)!=path{return Err(invalid("runtime legacy snapshot owner mismatch"))}Ok(Some(Entry::Legacy(raw.key,None)))})();
        match result{Ok(Some(entry))=>rows.push(Ok(entry)),Ok(None)=>{},Err(e)=>rows.push(Err(e))}
    },Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Err(e)=>rows.push(Err(e))}
    rows
}

// Remove all exact-owner sources. Remove/flush legacy backup BEFORE SQL delete
// so a failed final commit leaves the still-authoritative SQL row recoverable.
// For a legacy-only row, remove the exact file and fsync its directory.
pub(super) fn remove(dir:&Path,key:&SessionKey)->io::Result<()> {
    let (path,backup)=source(dir,key);
    if regular(&path)? {read_legacy(&path,key)?;}
    if regular(&backup)? {read_legacy(&backup,key)?;}
    if let Some(conn)=open(dir,key)?{
        let current=sqlite_rows::revision(&conn,key)?;drop(conn);
        for file in [&path,&backup]{if regular(file)?{fs::remove_file(file)?;fs::File::open(dir)?.sync_all()?;}}
        let root=sqlite_rows::profile_root(home(dir),key)?;
        let mut conn=app_db::checkout_write(&root)?;
        return sqlite_rows::remove(&mut conn,key,current.map(|(r,_)|r));
    }
    if regular(&backup)?{return Err(invalid("runtime SQL missing retired legacy owner"));}
    if regular(&path)?{fs::remove_file(path)?;fs::File::open(dir)?.sync_all()?;}
    Ok(())
}
