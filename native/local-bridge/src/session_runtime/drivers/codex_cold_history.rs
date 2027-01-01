//! Read-only native Codex metadata: state_5.sqlite is a provider storage
//! authority, not a separate Agclio business database.
use rusqlite::{Connection,OpenFlags,TransactionBehavior};
use std::{collections::HashSet,fs,io,path::{Path,PathBuf},time::Duration};

#[derive(Debug,PartialEq,Eq)]
pub(super) struct ColdThread {
    pub id:String,
    pub cwd:String,
    pub title:String,
    pub preview:String,
    pub created_at_ms:Option<i64>,
    pub updated_at_ms:Option<i64>,
    pub archived:bool,
    pub pinned:bool,
    pub source:String,
    pub thread_source:Option<String>,
    pub model:Option<String>,
    pub hidden:bool,
}

fn invalid(message:&'static str)->io::Error { io::Error::new(io::ErrorKind::InvalidData,message) }
fn sqlite_error(error:rusqlite::Error)->io::Error { io::Error::other(error) }

/// Profile path is supplied only by trusted host storage selection. Never
/// accept a CLI's stored rollout path, HOME, cwd or SQLite path as an input.
fn database_path(files_dir:&Path,profile:&str)->io::Result<PathBuf> {
    if !crate::services::storage::shared_profile(profile){
        return Err(invalid("invalid storage profile"));
    }
    let mut dir=files_dir.canonicalize()?;
    for component in ["agent-data","profiles",profile,"codex"]{
        dir.push(component);
        if !fs::symlink_metadata(&dir)?.is_dir(){return Err(invalid("native profile storage is not a directory"));}
    }
    let db=dir.join("state_5.sqlite");
    if !fs::symlink_metadata(&db)?.is_file(){return Err(invalid("native state DB is not a file"));}
    // WAL/SHM can contain committed native data not checkpointed into the main file.
    // Do not read a symlink outside the same owned profile.
    for suffix in ["state_5.sqlite-wal","state_5.sqlite-shm"]{
        match fs::symlink_metadata(dir.join(suffix)){
            Ok(meta) if !meta.is_file()=>return Err(invalid("native state DB sidecar is not a file")),
            Ok(_)=>{},
            Err(error) if error.kind()==io::ErrorKind::NotFound=>{},
            Err(error)=>return Err(error),
        }
    }
    Ok(db)
}

fn timestamp(ms:Option<i64>,legacy:Option<i64>)->Option<i64>{
    ms.filter(|v|*v>0).or_else(|| {
        let value=legacy.filter(|v|*v>0)?;
        // Official migration 0025 repairs old second fields, preserving
        // already-millisecond values. Keep the same two units explicitly.
        if value<100_000_000_000 {value.checked_mul(1000)} else {Some(value)}
    })
}

fn hidden_source(source:&str,thread_source:Option<&str>)->bool {
    // The native metadata records background/subagent purpose explicitly.
    // All other (including unknown/custom) sources remain recoverable.
    source.starts_with("subagent_") || source.starts_with("internal_") ||
        matches!(thread_source,Some("subagent"|"guardian_review"|"memory_consolidation"))
}

/// Read a coherent snapshot without migration, creation, CLI wake or writes
/// to the native database. An absent/locked/incompatible DB is an error, never
/// evidence that its history is empty or deleted.
fn read_threads(path:&Path)->io::Result<Vec<ColdThread>> {
    let mut conn=Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX | OpenFlags::SQLITE_OPEN_NOFOLLOW).map_err(sqlite_error)?;
    conn.busy_timeout(Duration::from_millis(250)).map_err(sqlite_error)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Deferred).map_err(sqlite_error)?;
    let columns:HashSet<String>={
        let mut stmt=tx.prepare("PRAGMA table_info(threads)").map_err(sqlite_error)?;
        let rows=stmt.query_map([],|row|row.get::<_,String>(1)).map_err(sqlite_error)?;
        rows.collect::<Result<_,_>>().map_err(sqlite_error)?
    };
    if ["id","cwd","title","created_at","updated_at","archived","source"].iter().any(|name|!columns.contains(*name)){
        return Err(invalid("unsupported native Codex state database schema"));
    }
    // Every identifier is a literal known native column, never user input.
    let opt=|column:&'static str|if columns.contains(column){column}else{"NULL"};
    let sql=format!("SELECT id,cwd,title,{name},{preview},{first_user_message},        created_at,updated_at,{created_at_ms},{updated_at_ms},archived,{pinned},source,        {thread_source},{model} FROM threads",
        name=opt("name"),preview=opt("preview"),first_user_message=opt("first_user_message"),
        created_at_ms=opt("created_at_ms"),updated_at_ms=opt("updated_at_ms"),
        pinned=opt("is_pinned"),thread_source=opt("thread_source"),model=opt("model"));
    let mut result=Vec::new();
    {
        let mut stmt=tx.prepare(&sql).map_err(sqlite_error)?;
        let mut rows=stmt.query([]).map_err(sqlite_error)?;
        while let Some(row)=rows.next().map_err(sqlite_error)?{
            let get=|i|row.get::<_,Option<String>>(i).map_err(sqlite_error);
            let id:String=row.get(0).map_err(sqlite_error)?;
            let cwd:String=row.get(1).map_err(sqlite_error)?;
            let original_title:String=row.get(2).map_err(sqlite_error)?;
            let name=get(3)?.filter(|v|!v.trim().is_empty());
            let preview=get(4)?.filter(|v|!v.trim().is_empty()).or(get(5)?.filter(|v|!v.trim().is_empty())).unwrap_or_default();
            let title=name.or_else(||(!original_title.trim().is_empty()).then_some(original_title))
                .unwrap_or_else(||preview.clone());
            let raw_created=row.get(6).map_err(sqlite_error)?;
            let raw_updated=row.get(7).map_err(sqlite_error)?;
            let created_at_ms=timestamp(row.get(8).map_err(sqlite_error)?,raw_created);
            let updated_at_ms=timestamp(row.get(9).map_err(sqlite_error)?,raw_updated);
            let archived=row.get::<_,i64>(10).map_err(sqlite_error)?!=0;
            let pinned=row.get::<_,Option<i64>>(11).map_err(sqlite_error)?.unwrap_or(0)!=0;
            let source:String=row.get(12).map_err(sqlite_error)?;
            let thread_source=get(13)?;
            let model=get(14)?;
            let hidden=hidden_source(&source,thread_source.as_deref());
            result.push(ColdThread{id,cwd,title,preview,created_at_ms,updated_at_ms,archived,pinned,source,thread_source,model,hidden});
        }
    }
    tx.commit().map_err(sqlite_error)?;
    // Business timestamp, not DB read time or recency/pin write timestamp.
    result.sort_by(|a,b|b.updated_at_ms.cmp(&a.updated_at_ms).then_with(||a.id.cmp(&b.id)));
    Ok(result)
}

/// Only the Android host's verified profile owns this native database. A caller
/// cannot select an arbitrary path or revive an old unrelated CODEX_HOME.
pub(super) async fn read_profile(profile:&str)->io::Result<Vec<super::SessionSummary>>{
    let host=crate::bootstrap::android().ok_or_else(||io::Error::new(io::ErrorKind::NotFound,"native Android storage is unavailable"))?;
    let files=host.files_dir.clone();
    let profile=profile.to_owned();
    tokio::task::spawn_blocking(move|| {
        read_threads(&database_path(&files,&profile)?)?.into_iter().map(|row|into_summary(&profile,row)).collect()
    }).await.map_err(io::Error::other)?
}

/// A profile is shared across the runtime installations. Even when the
/// selected CLI sleeps, another exact runtime/generation can still own a
/// session. Reuse the host's existing current-generation receipt (no I/O or
/// wake) before allowing cold metadata to correct a persisted running flag.
pub(super) fn preserve_native_owner(host:&crate::codex_host::Host,store:&super::SessionStore,summary:&mut super::SessionSummary){
    preserve_native_owner_with(store, summary,
        |generation| host.runtime_for_generation(generation), |key| store.snapshot(key));
}

fn preserve_native_owner_with(
    store: &super::SessionStore,
    summary: &mut super::SessionSummary,
    runtime_for_generation: impl Fn(u64) -> Option<String>,
    restore: impl FnOnce(&super::SessionKey) -> Option<super::SessionSnapshot>,
) {
    // The native SQLite directory supplies display metadata already. For the
    // ordinary cold-history case the indexed owner receipt rules out a live
    // generation without reopening or decoding a transcript. Unknown index
    // entries retain the old read path; a positive hint is never authority.
    let hint = store.codex_history_owner_hint(&summary.key);
    let possibly_live = match hint {
        Some(Some((runtime, generation))) => runtime_for_generation(generation).as_deref() == Some(runtime.as_str()),
        Some(None) => false,
        None => true,
    };
    let live = if possibly_live {
        restore(&summary.key).and_then(|snapshot| {
            let owner = &snapshot.native_ext["codexOwner"];
            let generation = owner["generation"].as_u64()?;
            let runtime = owner["runtimeId"].as_str()?;
            (runtime_for_generation(generation).as_deref() == Some(runtime)).then_some(snapshot)
        })
    } else { None };
    summary.native_ext["catalogColdAtRest"]=serde_json::json!(live.is_none());
    if let Some(snapshot)=live{
        let archived=summary.canonical_meta.archived;
        summary.phase=snapshot.run_state.phase;
        summary.pending_approval_count=snapshot.pending_approvals.len().min(u32::MAX as usize) as u32;
        summary.canonical_meta=snapshot.canonical_meta.clone();
        summary.canonical_meta.archived=archived;
        summary.native_ext["codexOwner"]=snapshot.native_ext["codexOwner"].clone();
        let (_,updated)=crate::session_runtime::native_history::snapshot_times(&snapshot);
        if updated>summary.updated_at_ms{
            summary.updated_at_ms=updated;
            summary.native_ext["updatedAtMs"]=serde_json::json!(updated);
        }
    }
}

fn into_summary(profile:&str,row:ColdThread)->io::Result<super::SessionSummary>{
    use super::{ProviderId,RunPhase,SessionKey,SessionSummary,json};
    let key=SessionKey::validated(profile,ProviderId::Codex,row.id).map_err(io::Error::other)?;
    let title=crate::session_runtime::sync::clean_history_title(&row.title);
    let title=if title.is_empty(){"Codex".to_owned()}else{title};
    Ok(SessionSummary{
        key,title,cwd:(!row.cwd.trim().is_empty()).then_some(row.cwd),
        updated_at_ms:row.updated_at_ms.or(row.created_at_ms).unwrap_or(0),
        phase:RunPhase::Idle,pending_approval_count:0,
        canonical_meta:crate::session_runtime::types::SessionCanonicalMeta{archived:row.archived,..Default::default()},
        native_ext:json!({
            "historySource":"codexStateSqlite","createdAtMs":row.created_at_ms,"updatedAtMs":row.updated_at_ms,
            "archived":row.archived,"pinned":row.pinned,"preview":row.preview,
            "source":row.source,"threadSource":row.thread_source,"model":row.model,
            "hideFromConversationList":row.hidden,
        }),
    })
}

#[cfg(test)]
mod tests{
    use super::*;
    use std::sync::atomic::{AtomicU64,Ordering};
    static NEXT:AtomicU64=AtomicU64::new(0);
    struct Temp(PathBuf);
    impl Temp{
        fn new()->Self{
            let base=std::env::temp_dir().join(format!("agclio-sqlite-probe-{}-{}",std::process::id(),NEXT.fetch_add(1,Ordering::Relaxed)));
            fs::create_dir_all(&base).unwrap();Self(base)
        }
        fn db(&self,profile:&str)->PathBuf{
            let dir=self.0.join("agent-data/profiles").join(profile).join("codex");fs::create_dir_all(&dir).unwrap();dir.join("state_5.sqlite")
        }
    }
    impl Drop for Temp{fn drop(&mut self){let _=fs::remove_dir_all(&self.0);}}
    const V1:&str="CREATE TABLE threads(id TEXT PRIMARY KEY,rollout_path TEXT NOT NULL DEFAULT '',created_at INTEGER NOT NULL,updated_at INTEGER NOT NULL,source TEXT NOT NULL,model_provider TEXT NOT NULL DEFAULT 'openai',cwd TEXT NOT NULL,title TEXT NOT NULL,archived INTEGER NOT NULL DEFAULT 0)";
    #[test]
    fn old_and_new_schema_keep_native_activity_time_and_visibility(){
        let temp=Temp::new();let db=temp.db("default");let conn=Connection::open(&db).unwrap();
        conn.execute_batch(V1).unwrap();
        conn.execute("INSERT INTO threads(id,created_at,updated_at,source,cwd,title,archived) VALUES('old',1700000000,1700000001,'cli','/old','Old',0)",[]).unwrap();
        let old=read_threads(&database_path(&temp.0,"default").unwrap()).unwrap();
        assert_eq!(old.len(),1);assert_eq!(old[0].created_at_ms,Some(1700000000000));assert_eq!(old[0].updated_at_ms,Some(1700000001000));assert!(!old[0].hidden);
        conn.execute_batch("ALTER TABLE threads ADD COLUMN created_at_ms INTEGER;ALTER TABLE threads ADD COLUMN updated_at_ms INTEGER;ALTER TABLE threads ADD COLUMN name TEXT;ALTER TABLE threads ADD COLUMN preview TEXT;ALTER TABLE threads ADD COLUMN first_user_message TEXT;ALTER TABLE threads ADD COLUMN is_pinned INTEGER DEFAULT 0;ALTER TABLE threads ADD COLUMN thread_source TEXT;ALTER TABLE threads ADD COLUMN model TEXT;").unwrap();
        conn.execute("INSERT INTO threads(id,created_at,updated_at,source,cwd,title,archived,created_at_ms,updated_at_ms,name,preview,is_pinned,thread_source,model) VALUES('new',1700000002,1700000003,'custom','/new','Title',1,1700000002010,1700000003020,'User name','Preview',1,'user','model')",[]).unwrap();
        conn.execute("INSERT INTO threads(id,created_at,updated_at,source,cwd,title,thread_source) VALUES('hidden',1700000002,1700000004,'subagent_review','/new','Review','guardian_review')",[]).unwrap();
        let rows=read_threads(&db).unwrap();assert_eq!(rows.len(),3);
        let new=rows.iter().find(|r|r.id=="new").unwrap();assert_eq!(new.title,"User name");assert_eq!(new.updated_at_ms,Some(1700000003020));assert!(new.archived&&new.pinned&&!new.hidden);
        assert!(rows.iter().find(|r|r.id=="hidden").unwrap().hidden);
        assert_eq!(rows.iter().find(|r|r.id=="old").unwrap().updated_at_ms,Some(1700000001000));
    }
    #[test]
    fn read_only_wal_profile_isolation_and_schema_error_never_empty_success(){
        let temp=Temp::new();let db=temp.db("default");let writer=Connection::open(&db).unwrap();
        writer.execute_batch("PRAGMA journal_mode=WAL;PRAGMA wal_autocheckpoint=0;").unwrap();
        writer.execute_batch(V1).unwrap();
        writer.execute("INSERT INTO threads(id,created_at,updated_at,source,cwd,title) VALUES('wal-visible',1700000000,1700000001,'cli','/project','WAL')",[]).unwrap();
        let before=fs::read(&db).unwrap();
        let wal_before=fs::read(db.with_file_name("state_5.sqlite-wal")).unwrap();
        assert_eq!(read_threads(&database_path(&temp.0,"default").unwrap()).unwrap()[0].id,"wal-visible");
        assert_eq!(fs::read(&db).unwrap(),before);
        assert_eq!(fs::read(db.with_file_name("state_5.sqlite-wal")).unwrap(),wal_before);
        let other=temp.db("other");Connection::open(&other).unwrap();
        assert!(read_threads(&database_path(&temp.0,"other").unwrap()).is_err());
        assert!(database_path(&temp.0,"missing").is_err());
        assert!(database_path(&temp.0,"../default").is_err());
        #[cfg(unix)]{
            let bad=temp.db("symlink");std::os::unix::fs::symlink(&db,&bad).unwrap();assert!(database_path(&temp.0,"symlink").is_err());
        }
    }
    #[test]
    fn cold_receipt_uses_real_metadata_but_never_claims_a_native_running_owner(){
        let row=ColdThread{id:"id".into(),cwd:"/native".into(),title:"Title".into(),preview:"Preview".into(),created_at_ms:Some(100),updated_at_ms:Some(200),archived:true,pinned:false,source:"cli".into(),thread_source:None,model:None,hidden:false};
        let summary=into_summary("default",row).unwrap();
        assert_eq!(summary.updated_at_ms,200);
        assert_eq!(summary.phase,super::super::RunPhase::Idle);
        assert_eq!(summary.canonical_meta.runtime_id,None);
        assert!(summary.canonical_meta.archived);
        assert_eq!(summary.native_ext["preview"],"Preview");
    }
    #[test]
    fn cold_catalog_only_restores_the_body_for_a_possible_current_owner() {
        use super::super::{ProviderId, SessionKey, SessionSnapshot, SessionStore};
        let home = tempfile::tempdir().unwrap();
        let store = SessionStore::with_home_dir(home.path().to_owned());
        for i in 0..32 {
            let key = SessionKey::validated("default", ProviderId::Codex, &format!("cold-{i}")).unwrap();
            let mut snapshot = SessionSnapshot::empty(key);
            snapshot.native_ext = serde_json::json!({"codexOwner":{"runtimeId":"native","generation":if i == 0 { 42 } else { 7 }}});
            snapshot.messages.push(serde_json::from_value(serde_json::json!({
                "id":"reply","role":"assistant","text":"body".repeat(64 * 1024)
            })).unwrap());
            store.replace_snapshot(snapshot);
        }
        drop(store);
        let store = SessionStore::with_home_dir(home.path().to_owned());
        let reads = std::cell::Cell::new(0);
        for i in 0..32 {
            let row = ColdThread{id:format!("cold-{i}"),cwd:"/native".into(),title:"Title".into(),preview:"Preview".into(),created_at_ms:Some(100),updated_at_ms:Some(200),archived:false,pinned:false,source:"cli".into(),thread_source:None,model:None,hidden:false};
            let mut summary = into_summary("default",row).unwrap();
            preserve_native_owner_with(&store, &mut summary,
                |generation| (generation == 42).then(||"native".into()),
                |key| { reads.set(reads.get()+1); store.snapshot(key) });
            assert_eq!(summary.native_ext["catalogColdAtRest"], i != 0);
            assert_eq!(summary.title,"Title");
        }
        assert_eq!(reads.get(), 1, "31 stale-owner transcripts do not get decoded");
        // Missing indexed keys are not negative evidence. Preserve original
        // disk fallback and require the actual complete owner receipt.
        let row = ColdThread{id:"unindexed".into(),cwd:"/native".into(),title:"Title".into(),preview:"Preview".into(),created_at_ms:Some(100),updated_at_ms:Some(200),archived:false,pinned:false,source:"cli".into(),thread_source:None,model:None,hidden:false};
        let mut summary = into_summary("default",row).unwrap();
        preserve_native_owner_with(&store,&mut summary, |_|None, |_| {reads.set(reads.get()+1);None});
        assert_eq!(reads.get(),2);
        assert_eq!(summary.native_ext["catalogColdAtRest"], true);
    }

}
