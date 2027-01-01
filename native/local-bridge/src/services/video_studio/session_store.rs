//! App-owned video drafts: mutable project head, separately stored immutable plan/request versions.
//! Portable bundles remain the existing SessionRecord wire format.
use super::*;
use crate::services::app_db;
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use serde::de::DeserializeOwned;
pub(super) mod read_projection;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct Stamp {
    active: u32,
    versions: usize,
    requests: usize,
    updated: i64,
}

impl Stamp {
    pub(super) fn of(record: &SessionRecord) -> Self {
        Self { active: record.active_version, versions: record.versions.len(),
            requests: record.requests.len(), updated: record.updated_at_ms }
    }
}

fn sql(e: rusqlite::Error) -> io::Error { io::Error::other(e) }
fn invalid(s: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidData, s) }
fn read_count(row:&rusqlite::Row<'_>, index:usize)->rusqlite::Result<usize> {
    let value:i64=row.get(index)?;
    usize::try_from(value).map_err(|_|rusqlite::Error::IntegralValueOutOfRange(index,value))
}
fn write_count(value:usize)->io::Result<i64> {
    i64::try_from(value).map_err(|_|invalid("video draft count exceeds SQLite range"))
}

fn encode<T: Serialize>(value: &T) -> io::Result<String> {
    serde_json::to_string(value).map_err(io::Error::other)
}
fn decode<T: DeserializeOwned>(value: String) -> io::Result<T> {
    serde_json::from_str(&value).map_err(io::Error::other)
}

fn initialized(conn: &Connection) -> io::Result<bool> {
    let exists = conn.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_schema
        WHERE type='table' AND name='video_session_migrations')", [], |r| r.get::<_, bool>(0)).map_err(sql)?;
    if !exists { return Ok(false); }
    match conn.query_row("SELECT version FROM video_session_migrations WHERE id=1", [], |r| r.get::<_, i64>(0))
        .optional().map_err(sql)? {
        Some(1) => Ok(true),
        Some(_) => Err(invalid("unsupported video draft schema")),
        None => Ok(false),
    }
}

fn legacy_paths(dir: &Path) -> io::Result<Vec<(String, PathBuf)>> {
    let files = match fs::read_dir(dir) {
        Ok(files) => files,
        Err(e) if e.kind()==io::ErrorKind::NotFound => return Ok(vec![]),
        Err(e) => return Err(e),
    };
    let mut paths = Vec::new();
    for entry in files {
        let entry = entry?;
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue; };
        if matches!(name, "trends.json" | "bgm_library.json" | "video_asset_memory.json" |
            "video_workflow_recipes.json" | "broll_config.json") { continue; }
        let Some(id) = name.strip_suffix(".json").filter(|id| valid_plan_id(id)) else { continue; };
        paths.push((id.to_owned(), entry.path()));
    }
    paths.sort_by(|a,b|a.0.cmp(&b.0));
    Ok(paths)
}

const MIGRATION_DOMAIN:&str="video-sessions";

fn marker_exists(dir:&Path)->io::Result<bool> {
    app_db::migration_recorded(dir,MIGRATION_DOMAIN)
}
fn ensure_marker(dir:&Path)->io::Result<()> {
    app_db::record_migration(dir,MIGRATION_DOMAIN)
}

fn open_write(dir: &Path) -> io::Result<Connection> {
    let marked=marker_exists(dir)?;
    if marked && app_db::open_read(dir)?.is_none() {
        return Err(invalid("migrated video database is missing; legacy backups are not live drafts"));
    }
    let mut conn = app_db::open_write(dir)?;
    if initialized(&conn)? {
        if !marked { ensure_marker(dir)?; }
        return Ok(conn);
    }
    if marked { return Err(invalid("migrated video database schema is missing")); }
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    if !initialized(&tx)? {
        tx.execute_batch(
            "CREATE TABLE IF NOT EXISTS video_session_migrations(id INTEGER PRIMARY KEY CHECK(id=1), version INTEGER NOT NULL);
             CREATE TABLE IF NOT EXISTS video_sessions(
                plan_id TEXT PRIMARY KEY NOT NULL, title TEXT, active_version INTEGER NOT NULL,
                version_count INTEGER NOT NULL, request_count INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL,
                probe TEXT NOT NULL, assets TEXT NOT NULL, transcript TEXT NOT NULL, asset_transcripts TEXT NOT NULL,
                parents TEXT NOT NULL, redo TEXT NOT NULL, shot_cards TEXT NOT NULL,
                shot_sheet TEXT NOT NULL, contact_sheets TEXT NOT NULL);
             CREATE INDEX IF NOT EXISTS video_sessions_by_updated ON video_sessions(updated_at_ms DESC,plan_id DESC);
             CREATE TABLE IF NOT EXISTS video_session_versions(
                plan_id TEXT NOT NULL, ordinal INTEGER NOT NULL, version INTEGER NOT NULL,
                payload TEXT NOT NULL, projection TEXT NOT NULL, PRIMARY KEY(plan_id,ordinal));
             CREATE TABLE IF NOT EXISTS video_session_requests(
                plan_id TEXT NOT NULL, ordinal INTEGER NOT NULL,
                payload TEXT NOT NULL, PRIMARY KEY(plan_id,ordinal));
             CREATE TABLE IF NOT EXISTS video_session_import_errors(
                plan_id TEXT PRIMARY KEY NOT NULL, error TEXT NOT NULL);"
        ).map_err(sql)?;
        for (id,path) in legacy_paths(dir)? {
            // Legacy summary headers were optional and are ignored by SessionRecord.
            let imported=(||->io::Result<SessionRecord>{
                if !fs::symlink_metadata(&path)?.is_file() { return Err(invalid("invalid legacy video draft file")); }
                let record:SessionRecord=serde_json::from_slice(&fs::read(&path)?).map_err(io::Error::other)?;
                if record.plan_id!=id || record.versions.iter().any(|p|p.plan_id!=id) {
                    return Err(invalid("video draft filename and owner mismatch"));
                }
                Ok(record)
            })();
            match imported {
                Ok(record)=>write_rows(&tx,&record,None,false)?,
                Err(error)=>{
                    // A bad legacy draft must not disable unrelated working drafts.
                    tx.execute("INSERT INTO video_session_import_errors(plan_id,error) VALUES(?1,?2)",
                        params![id,error.to_string()]).map_err(sql)?;
                }
            }
        }
        tx.execute("INSERT INTO video_session_migrations(id,version) VALUES(1,1)",[]).map_err(sql)?;
    }
    tx.commit().map_err(sql)?;
    ensure_marker(dir)?;
    Ok(conn)
}

fn open_read(dir: &Path) -> io::Result<Option<Connection>> {
    let marked=marker_exists(dir)?;
    if let Some(conn)=app_db::open_read(dir)? {
        if initialized(&conn)? {
            if !marked { ensure_marker(dir)?; }
            return Ok(Some(conn));
        }
    }
    if marked { return Err(invalid("migrated video database or schema is missing")); }
    if legacy_paths(dir)?.is_empty() { return Ok(None); }
    open_write(dir).map(Some)
}

fn import_error(conn:&Connection,id:&str)->io::Result<Option<String>> {
    conn.query_row("SELECT error FROM video_session_import_errors WHERE plan_id=?1",[id],
        |r|r.get(0)).optional().map_err(sql)
}

fn stamp(conn: &Connection,id: &str) -> io::Result<Option<Stamp>> {
    conn.query_row("SELECT active_version,version_count,request_count,updated_at_ms
        FROM video_sessions WHERE plan_id=?1",[id],|r|Ok(Stamp {
        active:r.get(0)?,versions:read_count(r,1)?,requests:read_count(r,2)?,updated:r.get(3)?,
    })).optional().map_err(sql)
}

// A compact immutable list projection, not an independently editable copy of the draft.
#[derive(Serialize, Deserialize)]
struct VersionProjection {
    stats: agclio_video_plan::PlanStats,
    style: agclio_video_plan::EditStyle,
    aspect_ratio: agclio_video_plan::AspectRatio,
    caption_preset: agclio_video_plan::CaptionPreset,
}
impl From<&EditPlan> for VersionProjection {
    fn from(plan: &EditPlan) -> Self {
        Self {stats:plan.stats.clone(), style:plan.style, aspect_ratio:plan.aspect_ratio, caption_preset:plan.caption_preset}
    }
}

// Export receipts have no legacy durable source. Keep one scope per live
// project incarnation so a late worker cannot attach an old receipt to a
// restored/recreated draft with the same id and version.
fn export_tables_exist(conn:&Connection)->io::Result<bool>{
    conn.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_schema WHERE name='video_export_scopes' AND type='table')",[],|r|r.get(0)).map_err(sql)
}
fn clear_export_receipts(conn:&Connection,id:&str)->io::Result<()>{
    if export_tables_exist(conn)?{
        conn.execute("DELETE FROM video_export_receipts WHERE plan_id=?1",[id]).map_err(sql)?;
        conn.execute("DELETE FROM video_export_scopes WHERE plan_id=?1",[id]).map_err(sql)?;
    }
    Ok(())
}
pub(super) fn export_scope(dir:&Path,plan:&EditPlan)->io::Result<Option<String>>{
    let mut conn=open_write(dir)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    // Compare against the same ordinal selected by SessionRecord::plan.
    let payload:Option<String>=tx.query_row("SELECT payload FROM video_session_versions WHERE plan_id=?1 AND version=?2 ORDER BY ordinal LIMIT 1",
        params![plan.plan_id,plan.version],|r|r.get(0)).optional().map_err(sql)?;
    if payload.as_deref()!=Some(encode(plan)?.as_str()){return Ok(None);}
    tx.execute_batch("CREATE TABLE IF NOT EXISTS video_export_scopes(plan_id TEXT PRIMARY KEY,scope TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS video_export_receipts(job_id TEXT PRIMARY KEY,plan_id TEXT NOT NULL,version INTEGER NOT NULL,
          scope TEXT NOT NULL,worker TEXT NOT NULL,payload TEXT NOT NULL);
        CREATE INDEX IF NOT EXISTS video_export_receipts_owner ON video_export_receipts(plan_id);").map_err(sql)?;
    let scope:Option<String>=tx.query_row("SELECT scope FROM video_export_scopes WHERE plan_id=?1",[&plan.plan_id],|r|r.get(0)).optional().map_err(sql)?;
    let scope=match scope{
        Some(scope)=>scope,
        None=>{let scope=generate_plan_id();tx.execute("INSERT INTO video_export_scopes(plan_id,scope) VALUES(?1,?2)",params![plan.plan_id,scope]).map_err(sql)?;scope}
    };
    tx.commit().map_err(sql)?;
    Ok(Some(scope))
}
pub(super) struct ExportReceiptRow{
    pub(super) plan_id:String,
    pub(super) version:u32,
    pub(super) worker:String,
    pub(super) payload:String,
}
// False means the exact admitted project incarnation was deleted/replaced.
// A genuine completion may still be returned to the current Android worker,
// but it must not become a durable receipt for the new project.
pub(super) fn store_export_receipt(dir:&Path,job_id:&str,plan_id:&str,version:u32,scope:&str,worker:&str,payload:&str)->io::Result<bool>{
    let mut conn=open_write(dir)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    if !export_tables_exist(&tx)?{return Ok(false);}
    let live:bool=tx.query_row("SELECT EXISTS(SELECT 1 FROM video_export_scopes s WHERE s.plan_id=?1 AND s.scope=?2
          AND EXISTS(SELECT 1 FROM video_session_versions v WHERE v.plan_id=s.plan_id AND v.version=?3))",
          params![plan_id,scope,version],|r|r.get(0)).map_err(sql)?;
    if !live{return Ok(false);}
    let n=tx.execute("INSERT OR IGNORE INTO video_export_receipts(job_id,plan_id,version,scope,worker,payload)
            VALUES(?1,?2,?3,?4,?5,?6)",params![job_id,plan_id,version,scope,worker,payload]).map_err(sql)?;
    if n==0{
        let exact:bool=tx.query_row("SELECT EXISTS(SELECT 1 FROM video_export_receipts WHERE job_id=?1 AND plan_id=?2
            AND version=?3 AND scope=?4 AND worker=?5 AND payload=?6)",params![job_id,plan_id,version,scope,worker,payload],
            |r|r.get(0)).map_err(sql)?;
        if !exact{return Err(invalid("Conflicting immutable export receipt"));}
    }
    tx.commit().map_err(sql)?;
    Ok(true)
}
pub(super) fn read_export_receipt(dir:&Path,job_id:&str)->io::Result<Option<ExportReceiptRow>>{
    let Some(conn)=open_read(dir)? else{return Ok(None);};
    if !export_tables_exist(&conn)? {return Ok(None);}
    conn.query_row("SELECT r.plan_id,r.version,r.worker,r.payload FROM video_export_receipts r
        JOIN video_export_scopes s ON s.plan_id=r.plan_id AND s.scope=r.scope
        WHERE r.job_id=?1 AND EXISTS(SELECT 1 FROM video_session_versions v WHERE v.plan_id=r.plan_id AND v.version=r.version)",
        [job_id],|r|Ok(ExportReceiptRow{plan_id:r.get(0)?,version:r.get(1)?,worker:r.get(2)?,payload:r.get(3)?})).optional().map_err(sql)
}

fn write_rows(conn:&Connection,record:&SessionRecord,expected:Option<Stamp>,replace:bool)->io::Result<()> {
    let id=&record.plan_id;
    if !valid_plan_id(id) || record.versions.iter().any(|plan| plan.plan_id.as_str() != id.as_str()) {
        return Err(invalid("video draft owner mismatch"));
    }
    if !replace {
        if let Some(error)=import_error(conn,id)? {
            return Err(invalid(&format!("Legacy video draft {id} needs explicit recovery: {error}")));
        }
    }
    let current=stamp(conn,id)?;
    if current!=expected { return Err(io::Error::new(io::ErrorKind::WouldBlock,"video draft changed before commit")); }
    let (versions,requests)=if replace {
        clear_export_receipts(conn,id)?;
        conn.execute("DELETE FROM video_session_versions WHERE plan_id=?1",[id]).map_err(sql)?;
        conn.execute("DELETE FROM video_session_requests WHERE plan_id=?1",[id]).map_err(sql)?;
        (0,0)
    } else {
        let old=current.unwrap_or(Stamp{active:0,versions:0,requests:0,updated:0});
        if old.versions>record.versions.len() || old.requests>record.requests.len() {
            return Err(invalid("ordinary video edit cannot remove immutable versions"));
        }
        (old.versions,old.requests)
    };
    for (ordinal,plan) in record.versions.iter().enumerate().skip(versions) {
        conn.execute("INSERT INTO video_session_versions(plan_id,ordinal,version,payload,projection)
            VALUES(?1,?2,?3,?4,?5)",params![id,write_count(ordinal)?,plan.version,encode(plan)?,encode(&VersionProjection::from(plan))?]).map_err(sql)?;
    }
    for (ordinal,request) in record.requests.iter().enumerate().skip(requests) {
        conn.execute("INSERT INTO video_session_requests(plan_id,ordinal,payload) VALUES(?1,?2,?3)",
            params![id,write_count(ordinal)?,encode(request)?]).map_err(sql)?;
    }
    conn.execute("INSERT INTO video_sessions(plan_id,title,active_version,version_count,request_count,
        updated_at_ms,probe,assets,transcript,asset_transcripts,parents,redo,shot_cards,shot_sheet,contact_sheets)
        VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15)
        ON CONFLICT(plan_id) DO UPDATE SET title=excluded.title, active_version=excluded.active_version,
        version_count=excluded.version_count,request_count=excluded.request_count,updated_at_ms=excluded.updated_at_ms,
        probe=excluded.probe,assets=excluded.assets,transcript=excluded.transcript,asset_transcripts=excluded.asset_transcripts,
        parents=excluded.parents,redo=excluded.redo,shot_cards=excluded.shot_cards,shot_sheet=excluded.shot_sheet,
        contact_sheets=excluded.contact_sheets",
        params![id,record.title,record.active_version,write_count(record.versions.len())?,write_count(record.requests.len())?,record.updated_at_ms,
        encode(&record.probe)?,encode(&record.assets)?,encode(&record.transcript)?,encode(&record.asset_transcripts)?,
        encode(&record.parent_versions)?,encode(&record.redo_versions)?,encode(&record.shot_cards)?,
        encode(&record.shot_sheet)?,encode(&record.contact_sheets)?]).map_err(sql)?;
    if replace {
        conn.execute("DELETE FROM video_session_import_errors WHERE plan_id=?1",[id]).map_err(sql)?;
    }
    Ok(())
}

pub(super) fn persist(dir:&Path,record:&SessionRecord,expected:Option<Stamp>,replace:bool)->io::Result<()> {
    let mut conn=open_write(dir)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    write_rows(&tx,record,expected,replace)?;
    tx.commit().map_err(sql)
}

fn rows<T:DeserializeOwned>(conn:&Connection,query:&str,id:&str)->io::Result<Vec<T>> {
    let mut statement=conn.prepare(query).map_err(sql)?;
    let mut result=statement.query([id]).map_err(sql)?;
    let mut values=Vec::new();
    while let Some(row)=result.next().map_err(sql)? {
        values.push(decode(row.get(0).map_err(sql)?)?);
    }
    Ok(values)
}

pub(super) fn load(dir:&Path,id:&str)->io::Result<Option<SessionRecord>> {
    load_with_policy(dir,id,false)
}
pub(super) fn load_for_restore(dir:&Path,id:&str)->io::Result<Option<SessionRecord>> {
    load_with_policy(dir,id,true)
}

fn load_with_policy(dir:&Path,id:&str,replace:bool)->io::Result<Option<SessionRecord>> {
    if !valid_plan_id(id) { return Err(invalid("invalid video draft owner")); }
    let Some(mut conn)=open_read(dir)? else { return Ok(None); };
    // Read head and history at the same WAL snapshot.
    let tx=conn.transaction().map_err(sql)?;
    if let Some(error)=import_error(&tx,id)? {
        if replace { return Ok(None); }
        return Err(invalid(&format!("Legacy video draft {id} needs explicit recovery: {error}")));
    }
    let row=tx.query_row("SELECT title,active_version,version_count,request_count,updated_at_ms,
        probe,assets,transcript,asset_transcripts,parents,redo,shot_cards,shot_sheet,contact_sheets
        FROM video_sessions WHERE plan_id=?1",[id],|r|Ok((
        r.get::<_,Option<String>>(0)?,r.get::<_,u32>(1)?,read_count(r,2)?,read_count(r,3)?,r.get::<_,i64>(4)?,
        (5..14).map(|i|r.get::<_,String>(i)).collect::<rusqlite::Result<Vec<_>>>()?
    ))).optional().map_err(sql)?;
    let Some((title,active_version,vc,rc,updated_at_ms,fields))=row else { return Ok(None); };
    let versions:Vec<EditPlan>=rows(&tx,"SELECT payload FROM video_session_versions WHERE plan_id=?1 ORDER BY ordinal",id)?;
    let requests=rows(&tx,"SELECT payload FROM video_session_requests WHERE plan_id=?1 ORDER BY ordinal",id)?;
    if versions.len()!=vc || requests.len()!=rc || versions.iter().any(|p|p.plan_id!=id) {
        return Err(invalid("inconsistent video draft history"));
    }
    let mut fields=fields.into_iter();
    let mut next=||fields.next().ok_or_else(||invalid("incomplete video draft header"));
    Ok(Some(SessionRecord{plan_id:id.to_owned(),title,active_version,updated_at_ms,versions,requests,
        probe:decode(next()?)?,assets:decode(next()?)?,transcript:decode(next()?)?,
        asset_transcripts:decode(next()?)?,parent_versions:decode(next()?)?,redo_versions:decode(next()?)?,
        shot_cards:decode(next()?)?,shot_sheet:decode(next()?)?,contact_sheets:decode(next()?)?}))
}

#[derive(Debug,Serialize)]
#[serde(rename_all="camelCase")]
pub(super) struct ImportFailure {
    pub(super) plan_id:String,
    pub(super) error:String,
}
#[derive(Debug,Default)]
pub(super) struct DraftList {
    pub(super) sessions:Vec<SessionSummary>,
    pub(super) import_errors:Vec<ImportFailure>,
}
pub(super) fn list(dir:&Path)->io::Result<DraftList> {
    let Some(mut conn)=open_read(dir)? else { return Ok(DraftList::default()); };
    let tx=conn.transaction().map_err(sql)?;
    let mut stmt=tx.prepare("SELECT h.plan_id,h.title,h.active_version,h.version_count,h.updated_at_ms,h.probe,
        (SELECT v.projection FROM video_session_versions v WHERE v.plan_id=h.plan_id AND v.ordinal=COALESCE(
            (SELECT MIN(a.ordinal) FROM video_session_versions a WHERE a.plan_id=h.plan_id AND a.version=h.active_version),
            (SELECT MAX(b.ordinal) FROM video_session_versions b WHERE b.plan_id=h.plan_id)))
        FROM video_sessions h ORDER BY h.updated_at_ms DESC,h.plan_id DESC").map_err(sql)?;
    let mut rows=stmt.query([]).map_err(sql)?;
    let mut out=Vec::new();
    while let Some(row)=rows.next().map_err(sql)? {
        let probe:MediaProbe=decode(row.get(5).map_err(sql)?)?;
        let active:Option<VersionProjection>=row.get::<_,Option<String>>(6).map_err(sql)?.map(decode).transpose()?;
        out.push(SessionSummary {
            plan_id:row.get(0).map_err(sql)?,title:row.get(1).map_err(sql)?,
            active_version:row.get(2).map_err(sql)?,version_count:read_count(row,3).map_err(sql)?,
            updated_at_ms:row.get(4).map_err(sql)?,file_name:probe.file_name,content_uri:probe.content_uri,
            source_duration_ms:active.as_ref().map(|p|p.stats.source_duration_ms).unwrap_or(probe.duration_ms),
            output_duration_ms:active.as_ref().map(|p|p.stats.output_duration_ms).unwrap_or(probe.duration_ms),
            saved_ms:active.as_ref().map(|p|p.stats.saved_ms).unwrap_or(0),
            saved_ratio:active.as_ref().map(|p|p.stats.saved_ratio).unwrap_or(0.0),
            segment_count:active.as_ref().map(|p|p.stats.segment_count).unwrap_or(0),
            style:active.as_ref().map(|p|p.style).unwrap_or(agclio_video_plan::EditStyle::Natural),
            aspect_ratio:active.as_ref().map(|p|p.aspect_ratio).unwrap_or(agclio_video_plan::AspectRatio::Portrait9x16),
            caption_preset:active.as_ref().map(|p|p.caption_preset).unwrap_or(agclio_video_plan::CaptionPreset::Clean),
        });
    }
    drop(rows);
    drop(stmt);
    let mut failures=tx.prepare("SELECT plan_id,error FROM video_session_import_errors ORDER BY plan_id").map_err(sql)?;
    let import_errors=failures.query_map([],|r|Ok(ImportFailure{plan_id:r.get(0)?,error:r.get(1)?})).map_err(sql)?
        .collect::<rusqlite::Result<Vec<_>>>().map_err(sql)?;
    Ok(DraftList{sessions:out,import_errors})
}

pub(super) fn delete(dir:&Path,id:&str)->io::Result<bool> {
    if !valid_plan_id(id) { return Err(invalid("invalid video draft owner")); }
    let mut conn=open_write(dir)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    clear_export_receipts(&tx,id)?;
    tx.execute("DELETE FROM video_session_versions WHERE plan_id=?1",[id]).map_err(sql)?;
    tx.execute("DELETE FROM video_session_requests WHERE plan_id=?1",[id]).map_err(sql)?;
    let removed=tx.execute("DELETE FROM video_sessions WHERE plan_id=?1",[id]).map_err(sql)?>0;
    let invalid_removed=tx.execute("DELETE FROM video_session_import_errors WHERE plan_id=?1",[id]).map_err(sql)?>0;
    tx.commit().map_err(sql)?;
    Ok(removed||invalid_removed)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::video_studio::tests::{seed,test_state};

    #[tokio::test]
    async fn migration_keeps_ordinal_and_legacy_fallback_is_never_replayed() {
        let source=tempfile::tempdir().unwrap();
        let src=test_state(source.path());
        seed(&src,"legacy").await;
        apply_patch_core(&src,"legacy",EditPatch::default()).await.unwrap();
        activate_core(&src,"legacy",Some(1)).await.unwrap();
        let legacy=required_record(&src,"legacy").await.unwrap();
        let dest=tempfile::tempdir().unwrap();
        let dir=dest.path();
        fs::write(dir.join("legacy.json"),serde_json::to_vec(&legacy).unwrap()).unwrap();
        // Other video-domain JSON is not mistaken for a draft.
        fs::write(dir.join("trends.json"),b"{\"snapshots\":[]}").unwrap();
        let actual=load(dir,"legacy").unwrap().unwrap();
        assert_eq!(actual.active_version,1);
        assert_eq!(actual.versions,legacy.versions);
        assert_eq!(actual.requests,legacy.requests);
        assert_eq!(actual.parent_versions,legacy.parent_versions);
        assert_eq!(list(dir).unwrap().sessions[0].version_count,2);
        assert!(marker_exists(dir).unwrap());
        assert!(delete(dir,"legacy").unwrap());
        assert!(load(dir,"legacy").unwrap().is_none(),"retained backup must not replay");
        assert!(!delete(dir,"legacy").unwrap());
        // Even losing the database cannot silently turn old JSON back into a live draft.
        fs::remove_file(app_db::path(dir)).unwrap();
        assert!(load(dir,"legacy").is_err());
        assert!(persist(dir,&legacy,None,false).is_err());
        assert_eq!(fs::read(dir.join("trends.json")).unwrap(),b"{\"snapshots\":[]}");
    }

    #[tokio::test]
    async fn append_and_metadata_never_rewrite_versions_and_replace_is_explicit() {
        let dir=tempfile::tempdir().unwrap();
        let state=test_state(dir.path());
        seed(&state,"draft").await;
        let original=required_record(&state,"draft").await.unwrap();
        let conn=app_db::open_write(&state.store_dir).unwrap();
        conn.execute_batch("CREATE TRIGGER immutable_version_update BEFORE UPDATE ON video_session_versions BEGIN SELECT RAISE(ABORT,'version rewritten');END;
          CREATE TRIGGER immutable_request_update BEFORE UPDATE ON video_session_requests BEGIN SELECT RAISE(ABORT,'request rewritten');END;
          CREATE TRIGGER immutable_version_delete BEFORE DELETE ON video_session_versions BEGIN SELECT RAISE(ABORT,'version removed');END;
          CREATE TRIGGER immutable_request_delete BEFORE DELETE ON video_session_requests BEGIN SELECT RAISE(ABORT,'request removed');END;").unwrap();
        apply_patch_core(&state,"draft",EditPatch::default()).await.unwrap();
        rename_session_core(&state,"draft",Some("renamed".into())).await.unwrap();
        activate_core(&state,"draft",Some(1)).await.unwrap();
        let saved=load(&state.store_dir,"draft").unwrap().unwrap();
        assert_eq!(saved.versions.len(),2);
        assert_eq!(saved.versions[0],original.versions[0]);
        assert_eq!(saved.requests[0],original.requests[0]);
        assert_eq!(saved.active_version,1);
        assert_eq!(saved.title.as_deref(),Some("renamed"));
        assert!(persist(&state.store_dir,&original,Some(Stamp::of(&original)),false).is_err(),
            "stale writer must not overwrite newer draft");
        let failed=super::super::transact(&state,"draft",move |prior|{
            let mut rec=prior.unwrap();
            rec.versions[0].target_lufs+=1.0;
            Ok((rec.clone(),snapshot(&rec,rec.active_version)?,()))
        }).await;
        assert!(failed.is_err(),"ordinary mutation cannot change committed version");
        conn.execute_batch("DROP TRIGGER immutable_version_update; DROP TRIGGER immutable_request_update;
            DROP TRIGGER immutable_version_delete; DROP TRIGGER immutable_request_delete;").unwrap();
        // Explicit portable bundle restore may replace the same ID and truncate its history.
        super::super::draft_bundle::import_bundle_core(&state,original.clone()).await.unwrap();
        let restored=load(&state.store_dir,"draft").unwrap().unwrap();
        assert_eq!(restored.active_version,1);
        assert_eq!(restored.versions,original.versions);
        assert_eq!(restored.requests,original.requests);
        assert!(!state.store_dir.join("draft.json").exists(),"no active JSON dual write");
    }

    #[tokio::test]
    async fn corrupt_legacy_draft_is_isolated_and_requires_explicit_recovery() {
        let dir=tempfile::tempdir().unwrap();
        let state=test_state(dir.path());
        seed(&state,"draft").await;
        let good=required_record(&state,"draft").await.unwrap();
        let old=tempfile::tempdir().unwrap();
        fs::write(old.path().join("draft.json"),serde_json::to_vec(&good).unwrap()).unwrap();
        fs::write(old.path().join("zbroken.json"),b"{").unwrap();
        assert_eq!(load(old.path(),"draft").unwrap().unwrap().plan_id,"draft");
        assert!(load(old.path(),"zbroken").is_err());
        let listing=list(old.path()).unwrap();
        assert_eq!(listing.sessions.len(),1);
        assert_eq!(listing.import_errors[0].plan_id,"zbroken");
        assert!(marker_exists(old.path()).unwrap());
        let mut restored=good.clone();
        restored.plan_id="zbroken".to_owned();
        for version in &mut restored.versions { version.plan_id="zbroken".to_owned(); }
        assert!(persist(old.path(),&restored,None,false).is_err());
        assert_eq!(fs::read(old.path().join("zbroken.json")).unwrap(),b"{");
        assert!(load_for_restore(old.path(),"zbroken").unwrap().is_none());
        persist(old.path(),&restored,None,true).unwrap();
        assert_eq!(load(old.path(),"zbroken").unwrap().unwrap().plan_id,"zbroken");
        assert!(list(old.path()).unwrap().import_errors.is_empty());
    }
}
