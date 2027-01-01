//! Host-owned durable memory admission/terminal receipts. No model RPC or
//! Markdown write occurs within a SQLite transaction.
use super::*;
use crate::services::app_db;
use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};

const KIND: &str = "memory-jobs";
fn sql(e: rusqlite::Error) -> io::Error { io::Error::other(e) }
fn invalid(s: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, s) }
fn encode(job: &Job) -> io::Result<String> {
    let text = serde_json::to_string(job).map_err(io::Error::other)?;
    if text.len() as u64 > MAX_JOB_BYTES { return Err(invalid("Memory job exceeds bound")); }
    Ok(text)
}
fn decode(text: &str, key: &str) -> io::Result<Job> {
    if text.len() as u64 > MAX_JOB_BYTES { return Err(invalid("Memory job exceeds bound")); }
    let job: Job = serde_json::from_str(text).map_err(io::Error::other)?;
    if !job.config.valid() || SessionKey::validated(&job.key.profile,job.key.provider,&job.key.conversation_id).ok().as_ref()!=Some(&job.key)
        || id_for(&job)? != key {
        return Err(invalid("Invalid persisted memory job"));
    }
    Ok(job)
}
fn read_legacy(path: &Path) -> io::Result<String> {
    if !fs::symlink_metadata(path)?.is_file(){return Err(invalid("Unsafe memory legacy row"));}
    let f = fs::OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW).open(path)?;
    let mut bytes = Vec::new();
    f.take(MAX_JOB_BYTES+1).read_to_end(&mut bytes)?;
    if bytes.len() as u64 > MAX_JOB_BYTES { return Err(invalid("Memory legacy row exceeds bound")); }
    String::from_utf8(bytes).map_err(io::Error::other)
}
fn legacy_rows(root: &Path, kind: &str) -> io::Result<Vec<(String,PathBuf)>> {
    let dir = root.join(kind);
    match fs::symlink_metadata(&dir) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Vec::new()),
        Err(e) => return Err(e),
        Ok(meta) if !meta.is_dir() || dir.canonicalize()?!=dir => return Err(invalid("Unsafe memory job store")),
        _ => {}
    }
    let mut rows = Vec::new();
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let path = entry.path();
        if path.extension().and_then(|s|s.to_str()) != Some("json") { continue; }
        let Some(name) = path.file_stem().and_then(|s|s.to_str()) else { continue; };
        let valid = if kind == "status" { super::super::types::valid_profile(name) } else {
            name.len()==64 && name.bytes().all(|b|b.is_ascii_hexdigit())
        };
        if valid { rows.push((name.to_owned(),path)); }
    }
    Ok(rows)
}
fn migration_ready(conn: &Connection) -> io::Result<bool> {
    let exists: bool = conn.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE name='memory_job_migration' AND type='table')",[],|r|r.get(0)).map_err(sql)?;
    if !exists { return Ok(false); }
    let version=conn.query_row("SELECT version FROM memory_job_migration WHERE id=1",[],|r|r.get::<_,i64>(0)).optional().map_err(sql)?;
    match version { None=>Ok(false),Some(1)=>Ok(true),_=>Err(invalid("Unknown memory job migration")) }
}
fn import(conn: &Connection, legacy: &Path) -> io::Result<()> {
    // Finished wins over pending even if a legacy cleanup was interrupted.
    for kind in ["finished","pending","status","interval"] {
        for (key,path) in legacy_rows(legacy,kind)? {
            // Validate before SQL writes: only invalid legacy records are
            // quarantined; a SQLite failure must abort the entire migration.
            let row=read_legacy(&path).and_then(|text|{
                match kind {
                    "finished"|"pending"=>{
                        let job=decode(&text,&key)?;
                        if kind=="finished"&&!matches!(job.state,JobState::Finished{..}){return Err(invalid("Invalid finished memory receipt"));}
                        Ok((encode(&job)?,Some(job)))
                    }
                    "status"|"interval"=>{
                        let value:Value=serde_json::from_str(&text).map_err(io::Error::other)?;
                        if kind=="status"&&!value.is_object(){return Err(invalid("Invalid memory status"));}
                        if kind=="interval"&&!value["recent"].is_array(){return Err(invalid("Invalid memory interval state"));}
                        Ok((text,None))
                    }
                    _=>unreachable!()
                }
            });
            match row {
                Ok((payload,Some(job)))=>{
                    let terminal=matches!(job.state,JobState::Finished{..});
                    conn.execute("INSERT OR IGNORE INTO memory_jobs(id,profile,terminal,payload) VALUES(?1,?2,?3,?4)",
                        params![key,job.key.profile,terminal,payload]).map_err(sql)?;

                }
                Ok((payload,None))=>{
                    if kind=="status" {conn.execute("INSERT OR REPLACE INTO memory_job_status(profile,payload) VALUES(?1,?2)",params![key,payload]).map_err(sql)?;}
                    else {conn.execute("INSERT INTO memory_job_interval(key,payload) VALUES(?1,?2)",params![key,payload]).map_err(sql)?;}
                }
                Err(e)=>{
                    // Never silently accept a new admission with a corrupt
                    // legacy id. Quarantine identifiable bad rows only.
                    conn.execute("INSERT OR REPLACE INTO memory_job_import_errors(kind,key,error) VALUES(?1,?2,?3)",
                        params![kind,key,e.to_string()]).map_err(sql)?;
                }
            }
        }
    }
    // A damaged finished receipt cannot safely authorize a pending duplicate.
    conn.execute("DELETE FROM memory_jobs WHERE terminal=0 AND id IN
                  (SELECT key FROM memory_job_import_errors WHERE kind IN ('finished','pending'))",[]).map_err(sql)?;
    Ok(())
}
pub(super) fn open(legacy: &Path, write: bool) -> io::Result<Connection> {
    let home=legacy.ancestors().nth(3).ok_or_else(||invalid("Missing memory job home"))?;
    let dir=home.join("agent-data");
    let marked=app_db::migration_recorded(&dir,KIND)?;
    if marked {
        // A missing migrated database is not permission to create a new queue.
        // Opening for write only after existence check avoids an extra read
        // connection per transition. A missing schema remains fail-closed.
        if !app_db::path(&dir).is_file(){return Err(invalid("Migrated memory job database missing; legacy backups cannot be replayed"));}
        let db=if write {app_db::open_write(&dir)?}else{app_db::open_read(&dir)?.ok_or_else(||invalid("Migrated memory job database missing"))?};
        if !migration_ready(&db)?{return Err(invalid("Migrated memory job schema missing; legacy backups cannot be replayed"));}
        return Ok(db)
    }
    if let Some(db)=app_db::open_read(&dir)? {
        if migration_ready(&db)? {
            app_db::record_migration(&dir,KIND)?;
            if !write {return Ok(db);}
            return app_db::open_write(&dir);
        }
    }
    let mut db=app_db::open_write(&dir)?;
    let tx=db.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    if !migration_ready(&tx)? {
        tx.execute_batch("CREATE TABLE IF NOT EXISTS memory_job_migration(id INTEGER PRIMARY KEY CHECK(id=1),version INTEGER NOT NULL);
            CREATE TABLE IF NOT EXISTS memory_jobs(id TEXT PRIMARY KEY,profile TEXT NOT NULL,terminal INTEGER NOT NULL,payload TEXT NOT NULL);
            CREATE INDEX IF NOT EXISTS memory_jobs_pending ON memory_jobs(terminal,id);
            CREATE TABLE IF NOT EXISTS memory_job_interval(key TEXT PRIMARY KEY,payload TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS memory_job_status(profile TEXT PRIMARY KEY,payload TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS memory_job_import_errors(kind TEXT NOT NULL,key TEXT NOT NULL,error TEXT NOT NULL,PRIMARY KEY(kind,key));").map_err(sql)?;
        import(&tx,legacy)?;
        tx.execute("INSERT INTO memory_job_migration VALUES(1,1)",[]).map_err(sql)?;
    }
    tx.commit().map_err(sql)?;
    app_db::record_migration(&dir,KIND)?;
    Ok(db)
}

#[derive(Clone,Debug)]
pub(in crate::session_runtime) struct JobRef { pub(super) legacy:PathBuf, pub(super) id:String, pub(super) terminal:bool }
impl JobRef {
    #[cfg(test)]
    pub(super) fn exists(&self)->bool { read(self).is_ok() }
}
pub(super) fn read(path:&JobRef)->io::Result<Job> {
    let db=open(&path.legacy,false)?;
    let text:String=db.query_row("SELECT payload FROM memory_jobs WHERE id=?1 AND terminal=?2",params![path.id,path.terminal],|r|r.get(0)).map_err(sql)?;
    decode(&text,&path.id)
}
pub(super) fn insert(path:&JobRef,job:&Job)->io::Result<bool> {
    let mut db=open(&path.legacy,true)?;
    let tx=db.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    let inserted=tx.execute("INSERT OR IGNORE INTO memory_jobs(id,profile,terminal,payload)
        SELECT ?1,?2,0,?3 WHERE (SELECT COUNT(*) FROM memory_jobs WHERE terminal=0)<?4
        AND NOT EXISTS(SELECT 1 FROM memory_job_import_errors WHERE key=?1 AND kind IN ('finished','pending'))",
        params![path.id,job.key.profile,encode(job)?,MAX_PENDING as i64]).map_err(sql)?>0;
    tx.commit().map_err(sql)?;
    Ok(inserted)
}
fn replace(conn:&Connection,path:&JobRef,previous:&Job,next:&Job)->io::Result<()>{
    let terminal=matches!(next.state,JobState::Finished{..});
    if id_for(previous)?!=path.id || id_for(next)?!=path.id || previous.key!=next.key {return Err(invalid("Memory job owner changed"));}
    let n=conn.execute("UPDATE memory_jobs SET terminal=?1,payload=?2 WHERE id=?3 AND profile=?4 AND terminal=0 AND payload=?5",
        params![terminal,encode(next)?,path.id,next.key.profile,encode(previous)?]).map_err(sql)?;
    if n!=1 {return Err(io::Error::new(io::ErrorKind::WouldBlock,"Memory job state changed"));}
    if let JobState::Finished{status,saved}=&next.state {
        let value=json!({"jobId":path.id,"status":status,"saved":saved,"at":now_ms()});
        conn.execute("INSERT INTO memory_job_status(profile,payload) VALUES(?1,?2)
                      ON CONFLICT(profile) DO UPDATE SET payload=excluded.payload",params![next.key.profile,value.to_string()]).map_err(sql)?;
    }
    Ok(())
}
pub(super) fn put(path:&JobRef,previous:&Job,next:&Job)->io::Result<()> {
    let mut db=open(&path.legacy,true)?;
    let tx=db.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    replace(&tx,path,previous,next)?;
    tx.commit().map_err(sql)
}
pub(super) fn remove_reserved(path:&JobRef,job:&Job)->io::Result<()> {
    if !matches!(job.state,JobState::Reserved){return Ok(());}
    open(&path.legacy,true)?.execute("DELETE FROM memory_jobs WHERE id=?1 AND terminal=0 AND payload=?2",
        params![path.id,encode(job)?]).map_err(sql)?;
    Ok(())
}
pub(super) fn finished(job:&mut Job,status:&str,saved:usize) {
    job.state=JobState::Finished{status:status.into(),saved};
    job.baseline.clear(); job.personal_text=None;
}
pub(super) fn accept_extract(path:&JobRef,job:&mut Job,transcript:String,project:String,reply:String)->io::Result<()> {
    let previous=job.clone();
    let key=digest(&serde_json::to_vec(&(&job.key,&job.config.namespace)).map_err(io::Error::other)?);
    let mut db=open(&path.legacy,true)?;
    let tx=db.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    if tx.query_row("SELECT EXISTS(SELECT 1 FROM memory_job_import_errors WHERE kind='interval' AND key=?1)",[&key],|r|r.get::<_,bool>(0)).map_err(sql)? {
        return Err(invalid("Corrupt legacy memory interval"));
    }
    let raw:Option<String>=tx.query_row("SELECT payload FROM memory_job_interval WHERE key=?1",[&key],|r|r.get(0)).optional().map_err(sql)?;
    let mut entry:Value=raw.map(|r|serde_json::from_str(&r)).transpose().map_err(io::Error::other)?.unwrap_or_else(||json!({"count":0,"recent":[]}));
    let recent=entry["recent"].as_array().ok_or_else(||invalid("Invalid memory interval state"))?;
    let due=if let Some(prev)=recent.iter().find(|v|v["reply"].as_str()==Some(reply.as_str())) {
        prev["txn"]==job.txn && prev["due"]==true
    } else {
        let count=entry["count"].as_u64().unwrap_or(0).saturating_add(1);
        let due=count>=u64::from(job.config.interval);
        let recent=entry["recent"].as_array_mut().unwrap();
        recent.push(json!({"reply":reply,"txn":job.txn,"due":due})); if recent.len()>128{recent.remove(0);}
        entry["count"]=json!(if due{0}else{count});
        tx.execute("INSERT INTO memory_job_interval(key,payload) VALUES(?1,?2)
                    ON CONFLICT(key) DO UPDATE SET payload=excluded.payload",params![key,entry.to_string()]).map_err(sql)?;
        due
    };
    if due {job.state=JobState::Ready{transcript,project,reply_digest:reply};}
    else {finished(job,"interval",0);}
    replace(&tx,path,&previous,job)?;
    tx.commit().map_err(sql)
}
pub(super) fn paths(legacy:&Path)->io::Result<Vec<JobRef>>{
    let db=open(legacy,false)?;
    let mut stmt=db.prepare("SELECT id FROM memory_jobs WHERE terminal=0 ORDER BY id LIMIT ?1").map_err(sql)?;
    let rows=stmt.query_map([MAX_PENDING as i64],|r|r.get::<_,String>(0)).map_err(sql)?;
    rows.map(|r|r.map(|id|JobRef{legacy:legacy.to_owned(),id,terminal:false}).map_err(sql)).collect()
}
pub(super) fn status(legacy:&Path,profile:&str)->io::Result<Option<Value>>{
    let db=open(legacy,false)?;
    let raw:Option<String>=db.query_row("SELECT payload FROM memory_job_status WHERE profile=?1",[profile],|r|r.get(0)).optional().map_err(sql)?;
    raw.map(|r|serde_json::from_str(&r).map_err(io::Error::other)).transpose()
}

#[cfg(test)]
mod tests {
    use super::*;
    fn job(profile:&str,txn:&str)->Job {
        Job{
            key:SessionKey::validated(profile,ProviderId::Codex,"fixture").unwrap(),
            txn:txn.into(),config:Config{runtime_id:"app:linux:debian".into(),namespace:"default".into(),
                agent:"codex".into(),models:vec!["fixture".into()],interval:2,explicit_write:false},
            stamp:Value::Null,epoch:7,baseline:vec!["baseline".into()],user_digest:"fixture".into(),
            created:1,turn_id:Some("native-turn".into()),agy_generation:None,personal_text:None,state:JobState::Waiting,
        }
    }
    fn path(home:&Path,job:&Job)->JobRef {
        JobRef{legacy:home.join(".agclio/session_runtime/memory_jobs_v1"),id:id_for(job).unwrap(),terminal:false}
    }
    #[test]
    fn migration_preserves_terminal_and_interval_never_replays_old_files(){
        let home=tempfile::tempdir().unwrap();
        let prior=job("default","prior");
        let mut done=prior.clone();finished(&mut done,"complete",1);
        let current=job("default","current");
        let corrupt=job("default","corrupt");
        let reference=path(home.path(),&current);
        for kind in ["pending","finished","interval","status"] {fs::create_dir_all(reference.legacy.join(kind)).unwrap();}
        fs::write(reference.legacy.join("pending").join(format!("{}.json",reference.id)),encode(&current).unwrap()).unwrap();
        fs::write(reference.legacy.join("finished").join(format!("{}.json",id_for(&done).unwrap())),encode(&done).unwrap()).unwrap();
        fs::write(reference.legacy.join("pending").join(format!("{}.json",id_for(&corrupt).unwrap())),"not json").unwrap();
        let interval=digest(&serde_json::to_vec(&(&current.key,&current.config.namespace)).unwrap());
        fs::write(reference.legacy.join("interval").join(format!("{interval}.json")),r#"{"count":1,"recent":[]}"#).unwrap();
        assert_eq!(paths(&reference.legacy).unwrap().len(),1);
        assert!(!insert(&path(home.path(),&prior),&prior).unwrap());
        assert!(!insert(&path(home.path(),&corrupt),&corrupt).unwrap());
        let mut actual=read(&reference).unwrap();
        accept_extract(&reference,&mut actual,"transcript".into(),"project".into(),"reply".into()).unwrap();
        assert!(matches!(actual.state,JobState::Ready{..}));
        assert_eq!(read(&reference).unwrap().epoch,7);
        let before=actual.clone();finished(&mut actual,"complete",1);put(&reference,&before,&actual).unwrap();
        assert!(paths(&reference.legacy).unwrap().is_empty());
        assert!(reference.legacy.join("pending").join(format!("{}.json",reference.id)).exists());
        assert_eq!(status(&reference.legacy,"default").unwrap().unwrap()["jobId"],reference.id);
        assert!(status(&reference.legacy,"other").unwrap().is_none());
        fs::remove_file(app_db::path(&home.path().join("agent-data"))).unwrap();
        assert!(open(&reference.legacy,true).is_err());
    }
    #[test]
    fn interval_and_transition_are_atomic_and_stale_claim_fails(){
        let home=tempfile::tempdir().unwrap();
        let mut first=job("default","a");first.config.interval=1;
        let a=path(home.path(),&first);
        assert!(insert(&a,&first).unwrap());
        let stale=read(&a).unwrap();
        accept_extract(&a,&mut first,"first".into(),"project".into(),"same-reply".into()).unwrap();
        let mut stale_claim=stale.clone();
        assert!(accept_extract(&a,&mut stale_claim,"stale".into(),"project".into(),"unrelated".into()).is_err());
        let ready=first.clone();first.state=JobState::Dispatching;
        put(&a,&ready,&first).unwrap();
        assert!(put(&a,&ready,&first).is_err());
        let mut second=job("default","b");second.config.interval=1;
        let b=path(home.path(),&second);assert!(insert(&b,&second).unwrap());
        accept_extract(&b,&mut second,"duplicate".into(),"project".into(),"same-reply".into()).unwrap();
        assert!(matches!(second.state,JobState::Finished{ref status,..} if status=="interval"));
        let mut other=job("other","a");other.config.interval=1;
        let p=path(home.path(),&other);assert!(insert(&p,&other).unwrap());
        accept_extract(&p,&mut other,"other".into(),"project".into(),"same-reply".into()).unwrap();
        assert!(matches!(other.state,JobState::Ready{..}));
    }
}
