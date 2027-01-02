//! Phase 3 row backend. Ordinals are authoritative; native IDs are not unique.
//! The caller must hold the existing session persistence shard and retire the
//! legacy file before admitting writes. Do not enable until all cold readers
//! use the same backend.
use crate::session_runtime::types::{RunPhase, SessionDelta, SessionKey, SessionMessage, SessionSnapshot};
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use std::{collections::BTreeSet, fs, io, path::{Path, PathBuf}};

fn sql(e: rusqlite::Error) -> io::Error { io::Error::other(e) }
fn json(e: serde_json::Error) -> io::Error { io::Error::other(e) }
fn invalid(s: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData,s) }
pub(super) fn schema(conn: &Connection) -> io::Result<()> {
    conn.execute_batch("CREATE TABLE IF NOT EXISTS runtime_snapshot(
        profile TEXT NOT NULL,provider TEXT NOT NULL,conversation TEXT NOT NULL,
        revision BLOB NOT NULL,message_count INTEGER NOT NULL CHECK(message_count>=0),header TEXT NOT NULL,recovery TEXT,
        PRIMARY KEY(profile,provider,conversation)) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS runtime_message(
        profile TEXT NOT NULL,provider TEXT NOT NULL,conversation TEXT NOT NULL,
        ordinal INTEGER NOT NULL CHECK(ordinal>=0),payload TEXT NOT NULL,
        PRIMARY KEY(profile,provider,conversation,ordinal)) WITHOUT ROWID;").map_err(sql)
}

#[derive(Default)]
pub(super) struct Dirty { all: bool, ordinals: BTreeSet<usize> }
impl Dirty {
    pub(super) fn all() -> Self { Self { all:true,ordinals:BTreeSet::new() } }
    pub(super) fn merge(&mut self, other: Self) {
        self.all |= other.all;
        if self.all { self.ordinals.clear(); } else { self.ordinals.extend(other.ordinals); }
    }
    pub(super) fn replacement(old:&SessionSnapshot,new:&SessionSnapshot)->Self {
        Self::replacement_messages(&old.messages,&new.messages)
    }
    pub(super) fn replacement_messages(old:&[SessionMessage],new:&[SessionMessage])->Self{
        let mut dirty=Self::default();
        for (i,message) in new.iter().enumerate(){if old.get(i)!=Some(message){dirty.ordinals.insert(i);}}
        dirty
    }
    // Call BEFORE the existing reducer. Use the same first-match semantics;
    // terminal transitions seal every streaming occurrence in the same commit.
    pub(super) fn mark_rows(&mut self,rows:impl IntoIterator<Item=usize>){
        if !self.all { self.ordinals.extend(rows); }
    }
    pub(super) fn mark_delta(&mut self, old:&SessionSnapshot, delta:&SessionDelta) {
        if self.all { return; }
        let mark_first=|id:&str,add:bool| old.messages.iter().position(|m|m.id==id)
            .or_else(||add.then_some(old.messages.len()));
        let index=match delta {
            SessionDelta::MessageUpsert{message}=>mark_first(&message.id,true),
            SessionDelta::MessageAppend{message_id,..}|SessionDelta::ThoughtAppend{message_id,..}|
            SessionDelta::ToolRecordUpsert{message_id,..}=>mark_first(message_id,true),
            SessionDelta::MessageFinish{message_id,..}=>mark_first(message_id,false),
            SessionDelta::ToolOutputAppend{message_id,tool_id,..}=>mark_first(message_id,false)
                .filter(|i|old.messages[*i].tool_calls.iter().any(|t|t.id==*tool_id)),
            SessionDelta::RunStateChanged{run_state}=>{
                if matches!(run_state.phase,RunPhase::Idle|RunPhase::Error)&&run_state.active_turn_id.is_none(){
                    self.ordinals.extend(old.messages.iter().enumerate().filter_map(|(i,m)|m.streaming.then_some(i)));
                }
                None
            }
            // Replacement normalization can alter blocks, so compare the actual
            // normalized before/after snapshots wherever possible. This fallback
            // is only for existing reducer's full replacement variant.
            SessionDelta::SnapshotReplaced{..}=>{self.merge(Self::all());None}
            _=>None,
        };
        if let Some(index)=index{self.ordinals.insert(index);}
    }
}

fn encoded_header(s:&SessionSnapshot)->io::Result<String>{
    // Exhaustive destructure intentionally fails compilation when a new
    // persisted snapshot field is added. No message vector clone/serialization.
    let SessionSnapshot{key,bridge_epoch,revision,messages:_,history_window,run_state,context_state,
        usage,pending_approvals,config_options,slash_commands,plans,subagents,canonical_meta,native_ext,updated_at_ms}=s;
    Ok(serde_json::json!({"key":key,"bridgeEpoch":bridge_epoch,"revision":revision,"messages":[],
        "historyWindow":history_window,"runState":run_state,"contextState":context_state,"usage":usage,
        "pendingApprovals":pending_approvals,"configOptions":config_options,"slashCommands":slash_commands,
        "plans":plans,"subagents":subagents,"canonicalMeta":canonical_meta,"nativeExt":native_ext,
        "updatedAtMs":updated_at_ms}).to_string())
}

fn valid_key(key:&SessionKey)->io::Result<()> {
    if SessionKey::validated(&key.profile,key.provider,&key.conversation_id).ok().as_ref()!=Some(key)
        ||matches!(key.profile.as_str(),"."|"..") {return Err(invalid("runtime SQL owner invalid"));}
    Ok(())
}
pub(super) fn profile_root(home:&Path,key:&SessionKey)->io::Result<PathBuf>{
    valid_key(key)?;
    Ok(home.join("agent-data").join("profiles").join(&key.profile))
}
pub(super) fn revision(conn:&Connection,key:&SessionKey)->io::Result<Option<(u64,usize)>>{
    let row=conn.query_row("SELECT revision,message_count FROM runtime_snapshot WHERE profile=?1 AND provider=?2 AND conversation=?3",
        params![&key.profile,key.provider.as_str(),&key.conversation_id], |r| Ok((r.get::<_,Vec<u8>>(0)?,r.get::<_,i64>(1)?))).optional().map_err(sql)?;
    row.map(|(rev,count)|Ok((u64::from_be_bytes(rev.try_into().map_err(|_|invalid("runtime SQL revision invalid"))?),
        usize::try_from(count).map_err(|_|invalid("runtime SQL count invalid"))?))).transpose()
}
#[derive(Default,Debug)]
pub(super) struct Writes { pub(super) messages_written:usize,pub(super) message_payload_bytes:usize }

// Capture under the map lock; IO only after releasing it. The existing
// per-session persistence shard serializes commits/deletes. The caller may
// move its dirty set into this capture and merge it back on any failure;
// deltas arriving after capture retain their own fresh dirty set.
pub(super) struct Checkpoint {
    pub(super) key:SessionKey,pub(super) revision:u64,pub(super) expected:Option<u64>,count:usize,header:String,recovery:Option<String>,
    rows:Vec<(usize,String)>,
}
impl Checkpoint {
    pub(super) fn capture(s:&SessionSnapshot,expected:Option<u64>,dirty:&Dirty)->io::Result<Self>{
        valid_key(&s.key)?;
        let count=s.messages.len();
        let mut rows=Vec::new();
        let mut encode=|i:usize|->io::Result<()> {
            rows.push((i,serde_json::to_string(&s.messages[i]).map_err(json)?)); Ok(())
        };
        if dirty.all||expected.is_none(){for i in 0..count{encode(i)?;}}
        else{for i in dirty.ordinals.iter().copied().filter(|i|*i<count){encode(i)?;}}
        let recovery=super::cold_history::RecoveryHeader::from_snapshot(s);
        let recovery=if recovery.fits_budget(){Some(serde_json::to_string(&recovery).map_err(json)?)}else{None};
        Ok(Self{key:s.key.clone(),revision:s.revision,expected,count,header:encoded_header(s)?,recovery,rows})
    }
}

pub(super) fn commit(conn:&mut Connection,s:&SessionSnapshot,expected:Option<u64>,dirty:&Dirty)->io::Result<Writes>{
    commit_batch(conn,&Checkpoint::capture(s,expected,dirty)?)
}
pub(super) fn commit_batch(conn:&mut Connection,batch:&Checkpoint)->io::Result<Writes>{
    schema(conn)?;
    commit_existing(conn,batch)
}
fn apply_checkpoint_in_tx(tx:&rusqlite::Transaction<'_>,batch:&Checkpoint)->io::Result<Writes>{
    let Checkpoint{key,revision:next,expected,count,header,recovery,rows}=batch;
    let old=revision(tx,key)?;
    if old.map(|(rev,_)|rev)!=*expected||expected.is_some_and(|rev|*next<=rev){return Err(invalid("runtime SQL stale checkpoint"));}
    let old_count=old.map_or(0,|(_,count)|count);
    // A missing new ordinal would corrupt an otherwise valid snapshot. Rows
    // are ordered and unique by construction, so inspect only the appended tail.
    if *count>old_count && rows.iter().rev().take(*count-old_count)
        .map(|(i,_)|*i).ne((old_count..*count).rev()) {return Err(invalid("runtime SQL uncaptured appended rows"));}
    let mut writes=Writes::default();
    if !rows.is_empty() {
        let mut stmt=tx.prepare("INSERT INTO runtime_message(profile,provider,conversation,ordinal,payload) VALUES(?1,?2,?3,?4,?5)
          ON CONFLICT(profile,provider,conversation,ordinal) DO UPDATE SET payload=excluded.payload WHERE payload!=excluded.payload").map_err(sql)?;
        for (i,payload) in rows {
            writes.message_payload_bytes+=payload.len();
            writes.messages_written+=stmt.execute(params![&key.profile,key.provider.as_str(),&key.conversation_id,*i as i64,payload]).map_err(sql)?;
        }
    }
    if *count<old_count {
        tx.execute("DELETE FROM runtime_message WHERE profile=?1 AND provider=?2 AND conversation=?3 AND ordinal>=?4",
            params![&key.profile,key.provider.as_str(),&key.conversation_id,*count as i64]).map_err(sql)?;
    }
    tx.execute("INSERT INTO runtime_snapshot(profile,provider,conversation,revision,message_count,header,recovery) VALUES(?1,?2,?3,?4,?5,?6,?7)
        ON CONFLICT(profile,provider,conversation) DO UPDATE SET revision=excluded.revision,message_count=excluded.message_count,header=excluded.header,recovery=excluded.recovery",
        params![&key.profile,key.provider.as_str(),&key.conversation_id,&next.to_be_bytes()[..],*count as i64,header,recovery]).map_err(sql)?;
    Ok(writes)
}
pub(super) fn commit_existing(conn:&mut Connection,batch:&Checkpoint)->io::Result<Writes>{
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    let writes=apply_checkpoint_in_tx(&tx,batch)?;
    tx.commit().map_err(sql)?;
    Ok(writes)
}
/// Commit multiple ready checkpoints for the same profile in one immediate
/// transaction. If any checkpoint in the batch fails, callers fall back to
/// per-session commits so one invalid session cannot block healthy ones.
pub(super) fn commit_existing_many(conn:&mut Connection,batches:&[&Checkpoint])->io::Result<()>{
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    for batch in batches {
        apply_checkpoint_in_tx(&tx,batch)?;
    }
    tx.commit().map_err(sql)
}

pub(super) fn read(conn:&Connection,key:&SessionKey)->io::Result<Option<SessionSnapshot>>{
    valid_key(key)?;
    // Read header and ordered messages in the same deferred read transaction.
    // Do not repeat header payload once per message in a JOIN result.
    let tx=conn.unchecked_transaction().map_err(sql)?;
    let header=tx.query_row("SELECT revision,message_count,header FROM runtime_snapshot WHERE profile=?1 AND provider=?2 AND conversation=?3",
        params![&key.profile,key.provider.as_str(),&key.conversation_id], |r| Ok((r.get::<_,Vec<u8>>(0)?,r.get::<_,i64>(1)?,r.get::<_,String>(2)?))).optional().map_err(sql)?;
    let Some((rev,count,header))=header else{return Ok(None)};
    let count=usize::try_from(count).map_err(|_|invalid("runtime SQL count invalid"))?;
    let mut value:SessionSnapshot=serde_json::from_str(&header).map_err(json)?;
    if value.key!=*key||rev.as_slice()!=value.revision.to_be_bytes()||!value.messages.is_empty(){return Err(invalid("runtime SQL header mismatch"));}
    {
        let mut stmt=tx.prepare("SELECT ordinal,payload FROM runtime_message WHERE profile=?1 AND provider=?2 AND conversation=?3 ORDER BY ordinal").map_err(sql)?;
        let mut rows=stmt.query(params![&key.profile,key.provider.as_str(),&key.conversation_id]).map_err(sql)?;
        while let Some(row)=rows.next().map_err(sql)?{
            let i=row.get::<_,i64>(0).map_err(sql)?;
            if usize::try_from(i).ok()!=Some(value.messages.len()){return Err(invalid("runtime SQL message ordinal gap"));}
            value.messages.push(serde_json::from_str(&row.get::<_,String>(1).map_err(sql)?).map_err(json)?);
        }
    }
    if value.messages.len()!=count{return Err(invalid("runtime SQL message count mismatch"));}
    tx.commit().map_err(sql)?;
    Ok(Some(value))
}

pub(super) fn remove(conn:&mut Connection,key:&SessionKey,expected:Option<u64>)->io::Result<()> {
    valid_key(key)?; schema(conn)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    if revision(&tx,key)?.map(|(rev,_)|rev)!=expected{return Err(invalid("runtime SQL stale delete"));}
    tx.execute("DELETE FROM runtime_message WHERE profile=?1 AND provider=?2 AND conversation=?3",params![&key.profile,key.provider.as_str(),&key.conversation_id]).map_err(sql)?;
    tx.execute("DELETE FROM runtime_snapshot WHERE profile=?1 AND provider=?2 AND conversation=?3",params![&key.profile,key.provider.as_str(),&key.conversation_id]).map_err(sql)?;
    tx.commit().map_err(sql)
}

// Per-session migration, retaining the original JSON under a non-discoverable
// name. A crash after SQL COMMIT but before durable retirement cannot lose a
// mutation: the caller is forbidden to begin one until retirement returns.
// A retired backup is never a fallback source, even if the database is absent.
pub(super) fn migrate_legacy(home:&Path,key:&SessionKey)->io::Result<Option<SessionSnapshot>>{
    let root=profile_root(home,key)?;
    let dir=home.join(".agclio").join("session_runtime");
    let source=super::snapshot_file_path(&dir,key);
    let backup=source.with_extension("json.sqlite-migrated-v1");
    let file=match fs::symlink_metadata(&source){
        Ok(meta) if meta.is_file()=>fs::File::open(&source)?,
        Ok(_)=>return Err(invalid("runtime legacy snapshot not regular")),
        Err(e) if e.kind()==io::ErrorKind::NotFound=>{
            let retired=match fs::symlink_metadata(&backup){
                Ok(meta) if meta.is_file()=>true,
                Ok(_)=>return Err(invalid("runtime retired legacy path invalid")),
                Err(e) if e.kind()==io::ErrorKind::NotFound=>false,
                Err(e)=>return Err(e),
            };
            let stored=if let Some(conn)=crate::services::app_db::open_read(&root)?{
                let exists=conn.query_row("SELECT 1 FROM sqlite_master WHERE type='table' AND name='runtime_snapshot'",[],|r|r.get::<_,i64>(0)).optional().map_err(sql)?;
                if exists.is_some(){read(&conn,key)?}else{None}
            }else{None};
            if retired {
                // Complete a possibly interrupted retirement directory fsync
                // before admitting any later durable write. A missing SQL row
                // with a retained backup is uncertain, never a fresh session.
                fs::File::open(&dir)?.sync_all()?;
                if stored.is_none(){return Err(invalid("runtime SQL missing retired legacy owner"));}
            }
            return Ok(stored);
        }
        Err(e)=>return Err(e),
    };
    if backup.exists(){return Err(invalid("runtime legacy snapshot already retired"));}
    let legacy:SessionSnapshot=serde_json::from_reader(io::BufReader::new(file)).map_err(json)?;
    if legacy.key!=*key{return Err(invalid("runtime legacy owner mismatch"));}
    let mut conn=crate::services::app_db::open_write(&root)?;
    schema(&conn)?;
    let stored=read(&conn,key)?;
    if let Some(stored)=stored{
        if stored!=legacy{return Err(invalid("runtime SQL/legacy migration mismatch"));}
    }else{commit(&mut conn,&legacy,None,&Dirty::all())?;}
    fs::rename(&source,&backup)?;
    fs::File::open(&dir)?.sync_all()?;
    Ok(Some(legacy))
}

#[cfg(test)]
#[path="sqlite_rows_tests.rs"]
mod tests;
