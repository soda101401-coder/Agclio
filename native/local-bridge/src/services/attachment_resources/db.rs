//! Single host-global metadata index; attachment bytes remain regular files.
use super::*;
use crate::services::app_db;
use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};

fn sql(error:rusqlite::Error)->io::Error{io::Error::other(error)}
fn encoded(owner:&Owner)->io::Result<String>{serde_json::to_string(owner).map_err(io::Error::other)}
fn decode(value:&str)->io::Result<Owner>{serde_json::from_str(value).map_err(io::Error::other)}
fn ready(db:&Connection)->io::Result<bool>{
    let exists:bool=db.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='attachment_index_migration')",[],|r|r.get(0)).map_err(sql)?;
    if !exists{return Ok(false)}
    match db.query_row("SELECT version FROM attachment_index_migration",[],|r|r.get::<_,i64>(0)).optional().map_err(sql)? { Some(1)=>Ok(true), _=>Err(invalid("invalid attachment index migration version")) }
}
pub(super) fn exists(home:&Path)->io::Result<bool>{
    if let Some(db)=app_db::open_read(&home.join("agent-data"))?{if ready(&db)?{return Ok(true)}}
    match fs::symlink_metadata(home.join("chat_resource_index/index-v1.json")){
        Ok(_)=>return Ok(true),Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Err(e)=>return Err(e),
    }
    Ok(false)
}
// Existing cross-process attachment lock coordinates physical preview files with
// retain/release. SQLite handles metadata transactionality. Never hold either
// through a native model call.
pub(super) fn open(home:&Path)->io::Result<(fs::File,Connection)>{
    let root=home.join("chat_resource_index");
    fs::create_dir_all(&root)?;
    let lock=OpenOptions::new().create(true).truncate(false).read(true).write(true).open(root.join("index.lock"))?;
    lock.lock()?;
    let mut db=app_db::open_write(&home.join("agent-data"))?;
    if !ready(&db)?{
        let tx=db.transaction_with_behavior(TransactionBehavior::Immediate).map_err(sql)?;
        if !ready(&tx)?{
        tx.execute_batch("CREATE TABLE IF NOT EXISTS attachment_owner_ref(owner TEXT NOT NULL, key TEXT NOT NULL, PRIMARY KEY(owner,key)) WITHOUT ROWID;
            CREATE INDEX IF NOT EXISTS attachment_owner_ref_key ON attachment_owner_ref(key,owner);
            CREATE TABLE IF NOT EXISTS attachment_pending(txn TEXT PRIMARY KEY, owner TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS attachment_pending_ref(txn TEXT NOT NULL,key TEXT NOT NULL,PRIMARY KEY(txn,key)) WITHOUT ROWID;
            CREATE INDEX IF NOT EXISTS attachment_pending_ref_key ON attachment_pending_ref(key,txn);
            CREATE TABLE IF NOT EXISTS attachment_legacy_ref(id TEXT NOT NULL,key TEXT NOT NULL,PRIMARY KEY(id,key)) WITHOUT ROWID;
            CREATE INDEX IF NOT EXISTS attachment_legacy_ref_key ON attachment_legacy_ref(key);
            CREATE TABLE IF NOT EXISTS attachment_index_migration(version INTEGER PRIMARY KEY);").map_err(sql)?;
            let old=root.join("index-v1.json");
            match fs::read(&old){
                Ok(bytes)=>{
                    let index:Index=serde_json::from_slice(&bytes).map_err(io::Error::other)?;
                    if index.version!=1{return Err(invalid("unknown resource schema"))}
                    for row in index.owners{retain(&tx,&row.owner,&row.keys)?;}
                    for (txn,row) in index.pending{put_pending(&tx,&txn,&row.owner,&row.keys)?;}
                    for (id,keys) in index.legacy{legacy(&tx,&id,&keys)?;}
                },
                Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Err(e)=>return Err(e),
            }
            tx.execute("INSERT INTO attachment_index_migration VALUES(1)",[]).map_err(sql)?;
        }
        tx.commit().map_err(sql)?;
        // Keep the legacy index as a recovery copy; the committed marker makes it inert.
    }
    Ok((lock,db))
}

fn add_refs(db:&Connection,statement:&str,id:&str,keys:&BTreeSet<String>)->io::Result<()>{
    let mut put=db.prepare(statement).map_err(sql)?;
    for key in keys{put.execute(params![id,key]).map_err(sql)?;}
    Ok(())
}
fn keys(db:&Connection,statement:&str,id:&str)->io::Result<BTreeSet<String>>{
    let mut stmt=db.prepare(statement).map_err(sql)?;
    let rows=stmt.query_map([id],|r|r.get(0)).map_err(sql)?;
    rows.collect::<Result<_,_>>().map_err(sql)
}
pub(super) fn owner_keys(db:&Connection,owner:&Owner)->io::Result<BTreeSet<String>>{
    keys(db,"SELECT key FROM attachment_owner_ref WHERE owner=?1",&encoded(owner)?)
}
pub(super) fn owns(db:&Connection,owner:&Owner,key:&str)->io::Result<bool>{
    db.query_row("SELECT EXISTS(SELECT 1 FROM attachment_owner_ref WHERE owner=?1 AND key=?2)",params![encoded(owner)?,key],|r|r.get(0)).map_err(sql)
}
pub(super) fn retain(db:&Connection,owner:&Owner,keys:&BTreeSet<String>)->io::Result<()>{
    validate_owner(owner)?;
    add_refs(db,"INSERT OR IGNORE INTO attachment_owner_ref(owner,key) VALUES(?1,?2)",&encoded(owner)?,keys)
}
fn legacy(db:&Connection,id:&str,keys:&BTreeSet<String>)->io::Result<()>{
    add_refs(db,"INSERT OR IGNORE INTO attachment_legacy_ref(id,key) VALUES(?1,?2)",id,keys)
}
fn pending_owner(db:&Connection,txn:&str)->io::Result<Option<Owner>>{
    let row:Option<String>=db.query_row("SELECT owner FROM attachment_pending WHERE txn=?1",[txn],|r|r.get(0)).optional().map_err(sql)?;
    row.as_deref().map(decode).transpose()
}
fn put_pending(db:&Connection,txn:&str,owner:&Owner,keys:&BTreeSet<String>)->io::Result<()>{
    validate_owner(owner)?;
    db.execute("INSERT OR IGNORE INTO attachment_pending(txn,owner) VALUES(?1,?2)",params![txn,encoded(owner)?]).map_err(sql)?;
    add_refs(db,"INSERT OR IGNORE INTO attachment_pending_ref(txn,key) VALUES(?1,?2)",txn,keys)
}
fn pending_keys(db:&Connection,txn:&str)->io::Result<BTreeSet<String>>{
    keys(db,"SELECT key FROM attachment_pending_ref WHERE txn=?1",txn)
}
fn abort(db:&Connection,txn:&str)->io::Result<()>{
    db.execute("DELETE FROM attachment_pending_ref WHERE txn=?1",[txn]).map_err(sql)?;
    db.execute("DELETE FROM attachment_pending WHERE txn=?1",[txn]).map_err(sql)?;
    Ok(())
}
fn remove_owner(db:&Connection,owner:&Owner)->io::Result<()>{
    db.execute("DELETE FROM attachment_owner_ref WHERE owner=?1",[encoded(owner)?]).map_err(sql)?;
    Ok(())
}
fn stage(db:&Connection,txn:&str,owner:&Owner,keys:&BTreeSet<String>)->io::Result<()>{
    validate_owner(owner)?;
    if txn.is_empty()||owner.conversation_id!=txn{return Err(invalid("invalid resource transaction"))}
    if pending_owner(db,txn)?.is_some_and(|existing|existing!=*owner){return Err(invalid("resource transaction scope mismatch"))}
    put_pending(db,txn,owner,keys)
}
fn take_pending(db:&Connection,txn:&str,owner:&Owner,created:bool)->io::Result<Option<BTreeSet<String>>>{
    validate_owner(owner)?;
    let Some(row)=pending_owner(db,txn)? else{return Ok(None)};
    if created {
        if row.host!="pending-create"||row.profile!=owner.profile||row.provider!=owner.provider{return Err(invalid("create resource receipt scope mismatch"))}
    } else if !same_scope(&row,owner)||(row.conversation_id!=txn&&row.conversation_id!=owner.conversation_id){
        return Err(invalid("resource receipt scope mismatch"))
    }
    let keys=pending_keys(db,txn)?;abort(db,txn)?;Ok(Some(keys))
}
pub(super) fn references(db:&Connection)->io::Result<BTreeSet<String>>{
    let mut stmt=db.prepare("SELECT key FROM attachment_owner_ref UNION SELECT key FROM attachment_pending_ref UNION SELECT key FROM attachment_legacy_ref").map_err(sql)?;
    let rows=stmt.query_map([],|row|row.get(0)).map_err(sql)?;
    rows.collect::<Result<_,_>>().map_err(sql)
}
// Each EXISTS uses an existing key index; no global reference union.
pub(super) fn is_referenced(db:&Connection,key:&str)->io::Result<bool>{
    db.query_row("SELECT EXISTS(SELECT 1 FROM attachment_owner_ref WHERE key=?1)
        OR EXISTS(SELECT 1 FROM attachment_pending_ref WHERE key=?1)
        OR EXISTS(SELECT 1 FROM attachment_legacy_ref WHERE key=?1)",[key],|r|r.get(0)).map_err(sql)
}
pub(super) fn apply(db:&Connection,req:Request)->io::Result<(Option<BTreeSet<String>>,Vec<String>)>{
    for (id,keys) in req.legacy{legacy(db,&id,&keys)?;}
    let mut listed=None;
    let mut released=Vec::new();
    match req.operation {
        Operation::Stage{txn,owner,keys}=>stage(db,&txn,&owner,&keys)?,
        Operation::StageBound{txn,owner,keys}=>{
            validate_owner(&owner)?;
            if txn.is_empty()||pending_owner(db,&txn)?.is_some(){return Err(invalid("duplicate native resource transaction"))}
            put_pending(db,&txn,&owner,&keys)?;
        },
        Operation::StageFrom{txn,owner,from}=>{validate_owner(&from)?;stage(db,&txn,&owner,&owner_keys(db,&from)?)?;},
        Operation::Commit{txn,owner}=>{if let Some(keys)=take_pending(db,&txn,&owner,false)?{retain(db,&owner,&keys)?;}},
        Operation::CommitCreated{txn,owner}=>{if let Some(keys)=take_pending(db,&txn,&owner,true)?{retain(db,&owner,&keys)?;}},
        Operation::Replace{txn,owner}=>{let keys=take_pending(db,&txn,&owner,false)?.ok_or_else(||invalid("missing staged snapshot"))?;remove_owner(db,&owner)?;retain(db,&owner,&keys)?;},
        Operation::Abort{txn}=>abort(db,&txn)?,
        Operation::Retain{owner,keys}=>retain(db,&owner,&keys)?,
        Operation::Share{from,to}=>{validate_owner(&from)?;validate_owner(&to)?;retain(db,&to,&owner_keys(db,&from)?)?;},
        Operation::Release{owner}=>{validate_owner(&owner)?;released=keys(db,"SELECT key FROM attachment_owner_ref WHERE owner=?1 AND key GLOB 'native-preview:*'",&encoded(&owner)?)?.iter().filter_map(|key|key.strip_prefix("native-preview:").map(str::to_owned)).collect();remove_owner(db,&owner)?;},
        Operation::List{owner}=>{validate_owner(&owner)?;listed=Some(owner_keys(db,&owner)?);},
        Operation::References=>{},
    }
    Ok((listed,released))
}

// Indexed prefix search for the receipt; evidence must be in the *same*
// committed owner or pending native transaction. Legacy rows are never grants.
pub(super) fn media_candidates(db:&Connection,token:&str)->io::Result<Vec<(String,BTreeSet<String>)>>{
    let pattern=format!("media-ref:{token}:*");
    let mut result=Vec::new();
    {
        let mut stmt=db.prepare("SELECT owner,key FROM attachment_owner_ref WHERE key GLOB ?1").map_err(sql)?;
        let rows=stmt.query_map([&pattern],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?))).map_err(sql)?;
        for row in rows{let (owner,key)=row.map_err(sql)?;let owner=decode(&owner)?;if owner.host=="local"{result.push((key,owner_keys(db,&owner)?));}}
    }
    {
        let mut stmt=db.prepare("SELECT p.txn,p.owner,r.key FROM attachment_pending_ref r JOIN attachment_pending p ON p.txn=r.txn WHERE r.key GLOB ?1").map_err(sql)?;
        let rows=stmt.query_map([&pattern],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?))).map_err(sql)?;
        for row in rows{let (txn,owner,key)=row.map_err(sql)?;if decode(&owner)?.host=="local"{result.push((key,pending_keys(db,&txn)?));}}
    }
    Ok(result)
}
