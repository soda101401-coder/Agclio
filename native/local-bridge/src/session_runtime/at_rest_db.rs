//! Single per-profile storage for cold native control and auth projections.
//! No credentials, polling, or second Kotlin-owned cache.
use super::super::types::{ProviderId, valid_profile};
use crate::services::app_db;
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use serde::{Serialize, de::DeserializeOwned};
use std::{fs, io, path::{Path, PathBuf}};

pub(in crate::session_runtime) trait Row: Serialize + DeserializeOwned {
    const KIND: &'static str;
    fn profile(&self) -> &str;
    fn provider(&self) -> ProviderId;
    fn runtime(&self) -> Option<&str>;
    fn scope(&self) -> Option<&str>;
    fn legacy_filename(&self) -> String;
    fn valid(&self) -> bool { true }
    fn scrub(&mut self) {}
}
fn error(e: impl std::error::Error + Send + Sync + 'static) -> io::Error { io::Error::other(e) }
fn invalid(s: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData,s) }
fn profile_root(home: &Path, profile: &str) -> io::Result<PathBuf> {
    if !valid_profile(profile) { return Err(invalid("at-rest profile invalid")); }
    Ok(home.join("agent-data").join("profiles").join(profile))
}
fn key(v: Option<&str>) -> String { serde_json::to_string(&v).expect("string serialization") }
fn migrated<T:Row>(conn:&Connection)->io::Result<bool> {
    let exists=conn.query_row("SELECT 1 FROM sqlite_master WHERE type='table' AND name='at_rest_migration'",[],|r|r.get::<_,i64>(0)).optional().map_err(error)?;
    if exists.is_none(){return Ok(false)}
    Ok(conn.query_row("SELECT 1 FROM at_rest_migration WHERE kind=?1",[T::KIND],|r|r.get::<_,i64>(0)).optional().map_err(error)?.is_some())
}
fn write<T:Row>(conn:&Connection,row:&T)->io::Result<()> {
    // Payload is already typed and owner-checked. Persist the exact scope as
    // separate keys rather than truncating/hash-colliding runtime names.
    let payload=serde_json::to_string(row).map_err(error)?;
    conn.execute("INSERT INTO at_rest_projection(kind,provider,runtime,scope,payload) VALUES(?1,?2,?3,?4,?5)
        ON CONFLICT(kind,provider,runtime,scope) DO UPDATE SET payload=excluded.payload WHERE payload!=excluded.payload",
        params![T::KIND,row.provider().as_str(),key(row.runtime()),key(row.scope()),payload]).map_err(error)?;
    Ok(())
}
fn ensure<T:Row>(conn:&Connection,root:&Path,profile:&str)->io::Result<()> {
    conn.execute_batch("CREATE TABLE IF NOT EXISTS at_rest_migration(kind TEXT PRIMARY KEY);
        CREATE TABLE IF NOT EXISTS at_rest_projection(kind TEXT NOT NULL,provider TEXT NOT NULL,runtime TEXT NOT NULL,scope TEXT NOT NULL,payload TEXT NOT NULL,
          PRIMARY KEY(kind,provider,runtime,scope)) WITHOUT ROWID;").map_err(error)?;
    if migrated::<T>(conn)?{return Ok(())}
    let legacy=root.join(T::KIND);
    // These caches can be reconstructed from real native probes. If the DB
    // was lost after an earlier migration, never reimport a stale backup.
    if !app_db::migration_recorded(root,T::KIND)? {
    match fs::read_dir(&legacy) {
        Ok(files)=>for file in files {
            let file=file?;
            if file.path().extension().and_then(|e|e.to_str())!=Some("json"){continue}
            if !file.file_type()?.is_file(){return Err(invalid("at-rest legacy cache is not a regular file"))}
            let mut row:T=serde_json::from_slice(&fs::read(file.path())?).map_err(error)?;
            if row.profile()!=profile || file.file_name().to_str()!=Some(row.legacy_filename().as_str()) {
                return Err(invalid("at-rest legacy owner mismatch"));
            }
            if !row.valid(){continue} // obsolete control schema is not a current observation
            row.scrub();
            write(conn,&row)?;
        },
        Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
        Err(e)=>return Err(e),
    }
    }
    conn.execute("INSERT INTO at_rest_migration(kind) VALUES(?1)",[T::KIND]).map_err(error)?;
    Ok(())
}
fn open_initialized<T:Row>(root:&Path,profile:&str)->io::Result<Option<Connection>> {
    if let Some(conn)=app_db::open_read(root)? {
        if migrated::<T>(&conn)?{
            app_db::record_migration(root,T::KIND)?;
            return Ok(Some(conn))
        }
    }
    // A never-used profile does not create a database merely for a cache miss.
    match fs::metadata(root.join(T::KIND)) {
        Ok(meta) if meta.is_dir()=>{},
        Ok(_)=>return Err(invalid("at-rest legacy cache directory invalid")),
        Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(None),
        Err(e)=>return Err(e),
    }
    let mut conn=app_db::open_write(root)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(error)?;
    ensure::<T>(&tx,root,profile)?;
    tx.commit().map_err(error)?;
    app_db::record_migration(root,T::KIND)?;
    Ok(Some(conn))
}
fn decode<T:Row>(payload:&str,profile:&str,provider:&str,runtime:&str,scope:&str)->io::Result<T> {
    let mut row:T=serde_json::from_str(payload).map_err(error)?;
    if row.profile()!=profile || row.provider().as_str()!=provider ||
        key(row.runtime())!=runtime || key(row.scope())!=scope || !row.valid() {return Err(invalid("at-rest SQLite owner mismatch"))}
    row.scrub();
    Ok(row)
}
pub(in crate::session_runtime) fn load_profiles<T:Row>(home:&Path)->Vec<T> {
    let mut rows=Vec::new();
    let Ok(profiles)=fs::read_dir(home.join("agent-data").join("profiles")) else{return rows};
    for item in profiles.flatten() {
        if !item.file_type().is_ok_and(|ty|ty.is_dir()) { continue; }
        let profile=item.file_name();
        let Some(profile)=profile.to_str().filter(|p|valid_profile(p)) else{continue};
        let result=(||->io::Result<Vec<T>>{
            let root=profile_root(home,profile)?;
            let Some(conn)=open_initialized::<T>(&root,profile)? else{return Ok(Vec::new())};
            let mut stmt=conn.prepare("SELECT provider,runtime,scope,payload FROM at_rest_projection WHERE kind=?1").map_err(error)?;
            let mut query=stmt.query([T::KIND]).map_err(error)?;
            let mut output=Vec::new();
            while let Some(row)=query.next().map_err(error)? {
                output.push(decode(&row.get::<_,String>(3).map_err(error)?,profile,
                    &row.get::<_,String>(0).map_err(error)?,&row.get::<_,String>(1).map_err(error)?,&row.get::<_,String>(2).map_err(error)?)?);
            }
            Ok(output)
        })();
        match result {Ok(v)=>rows.extend(v),Err(e)=>eprintln!("at-rest cache load failed: {e}")}
    }
    rows
}
pub(in crate::session_runtime) fn read_row<T:Row>(home:&Path,profile:&str,provider:ProviderId,runtime:Option<&str>,scope:Option<&str>)->io::Result<Option<T>> {
    let root=profile_root(home,profile)?;
    let Some(conn)=open_initialized::<T>(&root,profile)? else{return Ok(None)};
    let (runtime,scope)=(key(runtime),key(scope));
    let payload=conn.query_row("SELECT payload FROM at_rest_projection WHERE kind=?1 AND provider=?2 AND runtime=?3 AND scope=?4",
        params![T::KIND,provider.as_str(),runtime,scope],|r|r.get::<_,String>(0)).optional().map_err(error)?;
    payload.map(|v|decode(&v,profile,provider.as_str(),&runtime,&scope)).transpose()
}
pub(in crate::session_runtime) fn upsert<T:Row>(home:&Path,row:&T)->io::Result<()> {
    let root=profile_root(home,row.profile())?;
    if !row.valid(){return Err(invalid("at-rest row invalid"))}
    let mut sanitized:T=serde_json::from_value(serde_json::to_value(row).map_err(error)?).map_err(error)?;
    sanitized.scrub();
    let mut conn=app_db::open_write(&root)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(error)?;
    ensure::<T>(&tx,&root,row.profile())?;
    write(&tx,&sanitized)?;
    tx.commit().map_err(error)?;
    app_db::record_migration(&root,T::KIND)
}
pub(in crate::session_runtime) fn invalidate<T:Row>(home:&Path,profile:&str,provider:ProviderId,runtime:Option<&str>)->io::Result<()> {
    let root=profile_root(home,profile)?;
    if open_initialized::<T>(&root,profile)?.is_none(){return Ok(())}
    let mut conn=app_db::open_write(&root)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(error)?;
    ensure::<T>(&tx,&root,profile)?;
    tx.execute("DELETE FROM at_rest_projection WHERE kind=?1 AND provider=?2 AND runtime=?3",
        params![T::KIND,provider.as_str(),key(runtime)]).map_err(error)?;
    tx.commit().map_err(error)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde::Deserialize;

    #[derive(Debug, Serialize, Deserialize, PartialEq)]
    struct Fixture { profile:String, runtime:Option<String>, scope:Option<String>, value:i64 }
    impl Row for Fixture {
        const KIND:&'static str="test_at_rest";
        fn profile(&self)->&str{&self.profile}
        fn provider(&self)->ProviderId{ProviderId::Acp}
        fn runtime(&self)->Option<&str>{self.runtime.as_deref()}
        fn scope(&self)->Option<&str>{self.scope.as_deref()}
        fn legacy_filename(&self)->String{"legacy.json".into()}
    }
    #[test]
    fn profile_components_cannot_alias_the_parent_database() {
        let dir=tempfile::tempdir().unwrap();
        let headers=axum::http::HeaderMap::new();
        for profile in [".",".."] {
            assert!(crate::session_runtime::extract_context(&headers,Some(profile.into())).is_err());
            assert!(crate::session_runtime::types::SessionKey::validated(profile,ProviderId::Acp,"fixture").is_err());
            let row=Fixture{profile:profile.into(),runtime:None,scope:None,value:7};
            assert!(upsert(dir.path(),&row).is_err());
        }
        assert!(!dir.path().join("agent-data").exists());
        for profile in ["default", "Legacy.Profile_1", ".legacy"] {
            assert!(crate::session_runtime::extract_context(&headers,Some(profile.into())).is_ok());
            assert!(crate::session_runtime::types::SessionKey::validated(profile,ProviderId::Acp,"fixture").is_ok());
        }
    }
    #[test]
    fn imports_legacy_once_exact_scope_and_retains_backup_without_resurrection() {
        let dir=tempfile::tempdir().unwrap();
        let root=profile_root(dir.path(),"default").unwrap();
        let legacy=root.join(Fixture::KIND);
        fs::create_dir_all(&legacy).unwrap();
        let mut row=Fixture{profile:"default".into(),runtime:Some("rt/a".into()),scope:Some("project".into()),value:8};
        let path=legacy.join("legacy.json");
        fs::write(&path,serde_json::to_vec(&row).unwrap()).unwrap();
        assert_eq!(read_row::<Fixture>(dir.path(),"default",ProviderId::Acp,Some("rt/a"),Some("project")).unwrap(),Some(row));
        row=Fixture{profile:"default".into(),runtime:Some("rt/a".into()),scope:Some("project".into()),value:9};
        upsert(dir.path(),&row).unwrap();
        assert_eq!(load_profiles::<Fixture>(dir.path()),vec![row]);
        assert!(read_row::<Fixture>(dir.path(),"default",ProviderId::Acp,Some("rt_a"),Some("project")).unwrap().is_none());
        assert!(read_row::<Fixture>(dir.path(),"other",ProviderId::Acp,Some("rt/a"),Some("project")).unwrap().is_none());
        invalidate::<Fixture>(dir.path(),"default",ProviderId::Acp,Some("rt/a")).unwrap();
        assert!(path.exists());
        assert!(load_profiles::<Fixture>(dir.path()).is_empty());
        assert!(read_row::<Fixture>(dir.path(),"default",ProviderId::Acp,Some("rt/a"),Some("project")).unwrap().is_none());
    }
    #[test]
    fn mismatched_legacy_owner_prevents_migration_and_never_overwrites_backup() {
        let dir=tempfile::tempdir().unwrap();
        let root=profile_root(dir.path(),"default").unwrap();
        let legacy=root.join(Fixture::KIND);
        fs::create_dir_all(&legacy).unwrap();
        let row=Fixture{profile:"other".into(),runtime:None,scope:None,value:3};
        let path=legacy.join("legacy.json");
        let bytes=serde_json::to_vec(&row).unwrap();
        fs::write(&path,&bytes).unwrap();
        assert!(read_row::<Fixture>(dir.path(),"default",ProviderId::Acp,None,None).is_err());
        assert!(!migrated::<Fixture>(&app_db::open_read(&root).unwrap().unwrap()).unwrap());
        assert_eq!(fs::read(path).unwrap(),bytes);
    }
    #[test]
    fn missing_or_replaced_db_never_resurrects_old_auth_or_controls() {
        let dir=tempfile::tempdir().unwrap();
        let root=profile_root(dir.path(),"default").unwrap();
        let legacy=root.join(Fixture::KIND);
        fs::create_dir_all(&legacy).unwrap();
        let stale=Fixture{profile:"default".into(),runtime:Some("rt".into()),scope:None,value:1};
        let legacy_file=legacy.join("legacy.json");
        fs::write(&legacy_file,serde_json::to_vec(&stale).unwrap()).unwrap();
        assert_eq!(read_row::<Fixture>(dir.path(),"default",ProviderId::Acp,Some("rt"),None).unwrap(),Some(stale));
        invalidate::<Fixture>(dir.path(),"default",ProviderId::Acp,Some("rt")).unwrap();
        fs::remove_file(app_db::path(&root)).unwrap();
        assert!(read_row::<Fixture>(dir.path(),"default",ProviderId::Acp,Some("rt"),None).unwrap().is_none());
        assert!(legacy_file.exists(), "retain the original recovery backup");
        // A real fresh native observation may repopulate the cache.
        let live=Fixture{profile:"default".into(),runtime:Some("rt".into()),scope:None,value:2};
        upsert(dir.path(),&live).unwrap();
        assert_eq!(load_profiles::<Fixture>(dir.path()),vec![live]);
        fs::remove_file(app_db::path(&root)).unwrap();
        let _empty=app_db::open_write(&root).unwrap();
        drop(_empty);
        assert!(load_profiles::<Fixture>(dir.path()).is_empty());
    }

}
