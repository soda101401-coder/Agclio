//! Global component job receipts. The actual component files, deployment owners,
//! native locks, process and watch state remain authoritative.
use super::{ComponentJob,DeploymentReceipt,Store,known_tool,valid_scope,deployment_path};
use crate::services::app_db;
use rusqlite::{Connection,OptionalExtension,TransactionBehavior,params};
use std::{fs,io,path::Path};

fn sql(error:rusqlite::Error)->io::Error{io::Error::other(error)}
fn invalid(message:&str)->io::Error{io::Error::new(io::ErrorKind::InvalidData,message)}
fn initialized(conn:&Connection)->io::Result<bool>{
    let table=conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='component_receipt_migrations')",
        [],|r|r.get::<_,bool>(0)).map_err(sql)?;
    if !table{return Ok(false);}
    let version=conn.query_row("SELECT version FROM component_receipt_migrations WHERE id=1",[],|r|r.get::<_,i64>(0)).optional().map_err(sql)?;
    match version{Some(1)=>Ok(true),_=>Err(invalid("unknown component receipt schema"))}
}
fn legacy_dir(store:&Store)->std::path::PathBuf{store.root.join("install-jobs-v1")}
#[derive(Debug,serde::Serialize)]
#[serde(rename_all="camelCase")]
pub(super) struct MigrationIssue { file:String, reason:String }
fn legacy_rows(store:&Store)->io::Result<(Vec<ComponentJob>,Vec<DeploymentReceipt>,Vec<MigrationIssue>)>{
    let mut pubs=Vec::new();
    let mut deps=Vec::new();
    let mut issues=Vec::new();
    let entries=match fs::read_dir(legacy_dir(store)){
        Ok(entries)=>entries,
        Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok((pubs,deps,issues)),
        Err(e)=>return Err(e),
    };
    for entry in entries{
        let entry=entry?;
        let name=entry.file_name();
        let Some(tool)=name.to_str().and_then(|x|x.strip_suffix(".json"))else{continue;};
        let path=entry.path();
        // Native files and deployment locks remain authoritative. A corrupt
        // receipt belonging to one tool must not make every other tool fail to
        // install. Keep the original untouched, record the diagnostic, and
        // never turn the invalid content into a successful installation.
        if !known_tool(tool) && !tool.starts_with("env-") { continue; }
        let parsed=(||->io::Result<()> {
            if !entry.file_type()?.is_file()||entry.metadata()?.len()>512*1024{return Err(invalid("invalid legacy component receipt"));}
            if known_tool(tool){
                let job:ComponentJob=decode_file(&path)?;
                if job.tool!=tool{return Err(invalid("legacy publisher owner mismatch"));}
                pubs.push(job);
            }else{
                let r:DeploymentReceipt=decode_file(&path)?;
                if !valid_receipt(&r)||path!=deployment_path(store,&r.runtime_id,&r.job.tool){return Err(invalid("legacy deployment owner mismatch"));}
                deps.push(r);
            }
            Ok(())
        })();
        if let Err(err)=parsed {
            let issue=MigrationIssue{file:name.to_string_lossy().into_owned(),reason:err.to_string()};
            eprintln!("agclio: ignored invalid legacy component receipt {}: {}",issue.file,issue.reason);
            issues.push(issue);
        }
    }
    Ok((pubs,deps,issues))
}
fn decode_file<T:serde::de::DeserializeOwned>(path:&Path)->io::Result<T>{
    serde_json::from_slice(&fs::read(path)?).map_err(io::Error::other)
}
fn valid_receipt(r:&DeploymentReceipt)->bool{valid_scope(&r.runtime_id,&r.job.tool,&r.job.id)}
fn initialize(conn:&Connection,store:&Store)->io::Result<()>{
    if initialized(conn)?{return Ok(());}
    let (pubs,deps,issues)=legacy_rows(store)?;
    conn.execute_batch("
        CREATE TABLE component_receipt_migrations(id INTEGER PRIMARY KEY CHECK(id=1),version INTEGER NOT NULL);
        CREATE TABLE component_receipt_migration_issues(file TEXT PRIMARY KEY,reason TEXT NOT NULL);
        CREATE TABLE component_publishers(tool TEXT PRIMARY KEY,operation_id TEXT NOT NULL,payload TEXT NOT NULL);
        CREATE TABLE component_deployments(runtime_id TEXT NOT NULL,tool TEXT NOT NULL,operation_id TEXT NOT NULL,payload TEXT NOT NULL,
            PRIMARY KEY(runtime_id,tool)) WITHOUT ROWID;
    ").map_err(sql)?;
    for job in &pubs{write_publisher(conn,job)?;}
    for receipt in &deps{write_deployment(conn,receipt)?;}
    for issue in &issues {
        conn.execute("INSERT INTO component_receipt_migration_issues(file,reason) VALUES(?1,?2)",
            params![issue.file,issue.reason]).map_err(sql)?;
    }
    let pub_count=conn.query_row("SELECT count(*) FROM component_publishers",[],|r|r.get::<_,i64>(0)).map_err(sql)?;
    let dep_count=conn.query_row("SELECT count(*) FROM component_deployments",[],|r|r.get::<_,i64>(0)).map_err(sql)?;
    if pub_count!=pubs.len() as i64||dep_count!=deps.len() as i64{return Err(invalid("component receipt migration count mismatch"));}
    let issue_count=conn.query_row("SELECT count(*) FROM component_receipt_migration_issues",[],|r|r.get::<_,i64>(0)).map_err(sql)?;
    if issue_count!=issues.len() as i64{return Err(invalid("component receipt migration issue count mismatch"));}
    conn.execute("INSERT INTO component_receipt_migrations VALUES(1,1)",[]).map_err(sql)?;
    Ok(())
}
fn write_publisher(conn:&Connection,job:&ComponentJob)->io::Result<()>{
    let payload=serde_json::to_string(job).map_err(io::Error::other)?;
    conn.execute("INSERT INTO component_publishers(tool,operation_id,payload) VALUES(?1,?2,?3)
        ON CONFLICT(tool) DO UPDATE SET operation_id=excluded.operation_id,payload=excluded.payload
        WHERE operation_id<>excluded.operation_id OR payload<>excluded.payload",params![job.tool,job.id,payload]).map_err(sql)?;
    Ok(())
}
fn write_deployment(conn:&Connection,r:&DeploymentReceipt)->io::Result<()>{
    let payload=serde_json::to_string(r).map_err(io::Error::other)?;
    conn.execute("INSERT INTO component_deployments(runtime_id,tool,operation_id,payload) VALUES(?1,?2,?3,?4)
        ON CONFLICT(runtime_id,tool) DO UPDATE SET operation_id=excluded.operation_id,payload=excluded.payload
        WHERE operation_id<>excluded.operation_id OR payload<>excluded.payload",params![r.runtime_id,r.job.tool,r.job.id,payload]).map_err(sql)?;
    Ok(())
}
fn with_write<T>(store:&Store,write:impl FnOnce(&Connection)->io::Result<T>)->io::Result<T>{
    let mut conn=app_db::open_write_durable(&store.root)?;
    let tx=conn.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
    initialize(&tx,store)?;
    let result=write(&tx)?;
    tx.commit().map_err(sql)?;
    Ok(result)
}
fn open_read(store:&Store)->io::Result<Option<Connection>>{
    if let Some(conn)=app_db::open_read(&store.root)?{
        if initialized(&conn)?{return Ok(Some(conn));}
    }
    // Fresh installs without prior receipts do not touch the database on read.
    match fs::symlink_metadata(legacy_dir(store)){
        Ok(meta) if meta.is_dir()=>{},
        Ok(_)=>return Err(invalid("component receipt directory invalid")),
        Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(None),
        Err(e)=>return Err(e),
    }
    with_write(store,|_|Ok(()))?;
    app_db::open_read(&store.root)
}
pub(super) fn save_publisher(store:&Store,job:&ComponentJob)->io::Result<()>{
    with_write(store,|conn|write_publisher(conn,job))
}
pub(super) fn save_deployment(store:&Store,r:&DeploymentReceipt)->io::Result<()>{
    with_write(store,|conn|write_deployment(conn,r))
}
pub(super) fn publishers(store:&Store)->io::Result<Vec<ComponentJob>>{
    let Some(conn)=open_read(store)? else{return Ok(Vec::new());};
    let mut stmt=conn.prepare("SELECT tool,operation_id,payload FROM component_publishers ORDER BY tool").map_err(sql)?;
    let rows=stmt.query_map([],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?))).map_err(sql)?;
    rows.map(|row|{
        let (tool,id,payload)=row.map_err(sql)?;
        let job:ComponentJob=serde_json::from_str(&payload).map_err(io::Error::other)?;
        if !known_tool(&tool)||job.tool!=tool||job.id!=id{return Err(invalid("publisher receipt identity mismatch"));}
        Ok(job)
    }).collect()
}
fn decode_deployment(runtime:&str,tool:&str,id:&str,payload:&str)->io::Result<DeploymentReceipt>{
    let row:DeploymentReceipt=serde_json::from_str(payload).map_err(io::Error::other)?;
    if !valid_receipt(&row)||row.runtime_id!=runtime||row.job.tool!=tool||row.job.id!=id{
        return Err(invalid("deployment receipt identity mismatch"));
    }
    Ok(row)
}
pub(super) fn deployments(store:&Store)->io::Result<Vec<DeploymentReceipt>>{
    let Some(conn)=open_read(store)? else{return Ok(Vec::new());};
    let mut stmt=conn.prepare("SELECT runtime_id,tool,operation_id,payload FROM component_deployments ORDER BY runtime_id,tool").map_err(sql)?;
    let rows=stmt.query_map([],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?,r.get::<_,String>(3)?))).map_err(sql)?;
    rows.map(|row|{let (runtime,tool,id,payload)=row.map_err(sql)?;decode_deployment(&runtime,&tool,&id,&payload)}).collect()
}
pub(super) fn deployment(store:&Store,runtime:&str,tool:&str)->io::Result<Option<DeploymentReceipt>>{
    let Some(conn)=open_read(store)? else{return Ok(None);};
    let row=conn.query_row("SELECT operation_id,payload FROM component_deployments WHERE runtime_id=?1 AND tool=?2",
        params![runtime,tool],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?))).optional().map_err(sql)?;
    row.map(|(id,payload)|decode_deployment(runtime,tool,&id,&payload)).transpose()
}

/// Invalid legacy rows remain user-owned backups, not executable receipts.
pub(super) fn migration_issues(store:&Store)->io::Result<Vec<MigrationIssue>>{
    let Some(conn)=open_read(store)? else{return Ok(Vec::new());};
    let exists=conn.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='component_receipt_migration_issues')",
        [],|r|r.get::<_,bool>(0)).map_err(sql)?;
    if !exists{return Ok(Vec::new());}
    let mut stmt=conn.prepare("SELECT file,reason FROM component_receipt_migration_issues ORDER BY file").map_err(sql)?;
    let rows=stmt.query_map([],|r|Ok(MigrationIssue{file:r.get(0)?,reason:r.get(1)?})).map_err(sql)?;
    rows.map(|r|r.map_err(sql)).collect()
}
