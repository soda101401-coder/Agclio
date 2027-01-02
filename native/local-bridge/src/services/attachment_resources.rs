//! Durable resource ownership; physical access remains platform host responsibility.
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{collections::{BTreeMap,BTreeSet},fs::{self,OpenOptions},io::{self,Read},path::{Path,PathBuf}};
#[derive(Clone,Debug,Deserialize,Eq,PartialEq,Serialize)]
#[serde(rename_all="camelCase")]
struct Owner {host:String,profile:String,provider:String,conversation_id:String}
#[derive(Deserialize,Serialize)]
struct Row {owner:Owner,keys:BTreeSet<String>}
#[derive(Default,Deserialize,Serialize)]
struct Index {version:u32,#[serde(default)] owners:Vec<Row>,#[serde(default)] pending:BTreeMap<String,Row>,#[serde(default)] legacy:BTreeMap<String,BTreeSet<String>>}
#[derive(Deserialize)]
#[serde(tag="op",rename_all="camelCase")]
enum Operation {
    Stage {txn:String,owner:Owner,keys:BTreeSet<String>}, StageBound {txn:String,owner:Owner,keys:BTreeSet<String>}, Commit {txn:String,owner:Owner}, Abort {txn:String},
    Retain {owner:Owner,keys:BTreeSet<String>}, Share {from:Owner,to:Owner}, Release {owner:Owner},
    Replace {txn:String,owner:Owner}, CommitCreated {txn:String,owner:Owner}, StageFrom {txn:String,owner:Owner,from:Owner}, List {owner:Owner}, References,
}
#[derive(Deserialize)]
struct Request {
    #[serde(flatten)] operation:Operation,
    #[serde(default)] legacy:BTreeMap<String,BTreeSet<String>>,
    // Older callers still receive the complete reference list. This opt-in
    // only suppresses mutation replies, never list or GC reads.
    #[serde(default,rename="ackOnly")] ack_only:bool,
}
fn invalid(msg:&'static str)->io::Error {io::Error::new(io::ErrorKind::InvalidInput,msg)}
fn validate_owner(owner:&Owner)->io::Result<()> {
    use crate::session_runtime::types::{valid_profile,valid_conversation_id,ProviderId};
    if owner.host.is_empty() || owner.host.len()>4096 || owner.host.contains('\0') || !valid_profile(&owner.profile) || !valid_conversation_id(&owner.conversation_id) {return Err(invalid("invalid resource owner"));}
    if ProviderId::parse(&owner.provider).is_none() && !(owner.profile=="product" && owner.host=="local" && matches!(owner.provider.as_str(),"team-group"|"team-solo")){return Err(invalid("invalid resource provider"));}
    Ok(())
}
fn same_scope(a:&Owner,b:&Owner)->bool{a.host==b.host&&a.profile==b.profile&&a.provider==b.provider}
mod db;
mod preview;
pub(crate) mod media;
pub(crate) use preview::{capture_preview, capture_preview_file, serve_preview};

fn transact(home:&Path,request:Request)->io::Result<Value>{
    let gc=matches!(&request.operation,Operation::References);
    let read=gc||matches!(&request.operation,Operation::List{..});
    let include_refs=read||!request.ack_only;
    let write=!request.legacy.is_empty()||!read;
    let (_lock,mut connection)=db::open(home)?;
    let transaction=connection.transaction_with_behavior(if write{rusqlite::TransactionBehavior::Immediate}else{rusqlite::TransactionBehavior::Deferred}).map_err(io::Error::other)?;
    let (listed,removed_previews)=db::apply(&transaction,request)?;
    let mut refs=if include_refs {
        match listed{Some(keys)=>keys,None=>db::references(&transaction)?}
    } else { BTreeSet::new() };
    if gc {refs.extend(persisted_team_blob_refs(home)?);}
    // Check only the released preview IDs in acknowledgement mode. Pending
    // and legacy refs count too; keep the existing physical-file lock through
    // commit and unlink so another operation cannot attach a reclaimed file.
    let mut reclaim=Vec::new();
    for id in removed_previews{
        if id.len()!=64||!id.bytes().all(|b|b.is_ascii_digit()||matches!(b,b'a'..=b'f')){continue}
        let key=format!("native-preview:{id}");
        let retained=if include_refs {refs.contains(&key)} else {db::is_referenced(&transaction,&key)?};
        if !retained {reclaim.push(id);}
    }
    transaction.commit().map_err(io::Error::other)?;
    for id in reclaim{let _=fs::remove_file(home.join("chat_resource_index/previews").join(id));}
    // Keep the old reply shape, including an empty references array on opt-in
    // mutations, so callers can verify success identically across versions.
    Ok(json!({"success":true,"references":refs.into_iter().filter(|key|!media::is_media_ref(key)).collect::<BTreeSet<_>>()}))
}
pub(crate) fn index_exists(home:&Path)->io::Result<bool>{db::exists(home)}
// Protect local copies from actual persisted product histories after an interrupted index receipt.
// This read-only fallback never authorizes deletion or treats a guessed owner as native truth.
fn persisted_team_blob_refs(home:&Path)->io::Result<BTreeSet<String>> {
    let mut refs=BTreeSet::new();
    fn protect_file(path:&Path,refs:&mut BTreeSet<String>)->io::Result<()> {
        let value:Value=serde_json::from_slice(&fs::read(path)?).map_err(io::Error::other)?;
        let history=if value["dotJournal"].as_bool()==Some(true)||value.get("accepted").is_some(){&value["value"]}else{&value};
        protect_rows(history,refs)
    }
    fn protect_rows(history:&Value,refs:&mut BTreeSet<String>)->io::Result<()> {
        let rows=history.as_array().ok_or_else(||invalid("invalid saved product history"))?;
        for row in rows {
            if let Some(attachments)=row.get("attachments").and_then(Value::as_array){for att in attachments {
                if let Some(uri)=att.get("localUri").and_then(Value::as_str).filter(|s|s.starts_with("content://")) {
                    let name=uri.rsplit('/').next().unwrap_or("");let (hash,ext)=name.split_once('.').unwrap_or((name,""));
                    if hash.len()==64 && hash.bytes().all(|b|b.is_ascii_digit()||matches!(b,b'a'..=b'f')) && (ext.is_empty()||ext.len()<=16&&ext.bytes().all(|b|b.is_ascii_digit()||matches!(b,b'a'..=b'z'))) {refs.insert(format!("app-blob:{name}"));}
                    if let Some(id)=att.get("id").and_then(Value::as_str).filter(|s|s.starts_with("att_")&&s.len()==40){refs.insert(format!("app-attachment:{id}"));}
                }
            }}
        }
        Ok(())
    }
    // The local projection can contain unacknowledged additions; the Rust document
    // can still contain previous confirmed references during offline edits.
    let mut migrated=BTreeSet::new();
    let offline=home.join("team_dot/offline.sqlite3");
    match fs::symlink_metadata(&offline) {
        Ok(_) => {
            use rusqlite::{Connection,OpenFlags};
            // Android is the only writer. A corrupt/unreadable DB must prevent
            // cleanup rather than be mistaken for an empty reference set.
            let db=Connection::open_with_flags(&offline,OpenFlags::SQLITE_OPEN_READ_ONLY|OpenFlags::SQLITE_OPEN_NO_MUTEX|OpenFlags::SQLITE_OPEN_NOFOLLOW).map_err(io::Error::other)?;
            db.busy_timeout(std::time::Duration::from_secs(2)).map_err(io::Error::other)?;
            let tx=db.unchecked_transaction().map_err(io::Error::other)?;
            let present:bool=tx.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='dot_offline_documents')",[],|r|r.get(0)).map_err(io::Error::other)?;
            if present {
                let mut scopes=tx.prepare("SELECT scope,deleted,scalar_json FROM dot_offline_documents WHERE scope LIKE 'room:%'").map_err(io::Error::other)?;
                let mut messages=tx.prepare("SELECT payload FROM dot_offline_messages WHERE scope=?1 ORDER BY position").map_err(io::Error::other)?;
                for scope in scopes.query_map([],|r|Ok((r.get::<_,String>(0)?,r.get::<_,bool>(1)?,r.get::<_,Option<String>>(2)?))).map_err(io::Error::other)? {
                    let (scope,deleted,scalar)=scope.map_err(io::Error::other)?;
                    if !deleted {
                        if let Some(scalar)=scalar {
                            protect_rows(&serde_json::from_str(&scalar).map_err(io::Error::other)?,&mut refs)?;
                        } else {
                            for row in messages.query_map([&scope],|r|r.get::<_,String>(0)).map_err(io::Error::other)? {
                                let row:Value=serde_json::from_str(&row.map_err(io::Error::other)?).map_err(io::Error::other)?;
                                protect_rows(&json!([row]),&mut refs)?;
                            }
                        }
                    }
                    migrated.insert(scope);
                }
            }
        },
        Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
        Err(e)=>return Err(e),
    }
    // An untouched legacy document still carries references. Once SQLite has
    // a document marker (including deleted rooms), its old file is not live.
    match fs::read_dir(home.join("team_dot/threads")) {
        Ok(files)=>for entry in files {
            let entry=entry?;let path=entry.path();
            if entry.file_type()?.is_file()&&path.extension().and_then(|v|v.to_str())==Some("json") {
                let name=path.file_stem().and_then(|v|v.to_str()).ok_or_else(||invalid("invalid offline room name"))?;
                if !migrated.contains(&format!("room:{name}")){protect_file(&path,&mut refs)?;}
            }
        },
        Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
        Err(e)=>return Err(e),
    }
    for value in super::team_control::persisted_room_values(home)? { protect_rows(&value,&mut refs)?; }
    let legacy=home.join("team_dot_history.json");if legacy.is_file(){protect_file(&legacy,&mut refs)?;}
    Ok(refs)
}
pub(crate) fn run(home:&Path)->io::Result<()>{let mut input=String::new();io::stdin().take(16*1024*1024+1).read_to_string(&mut input)?;if input.len()>16*1024*1024{return Err(invalid("resource command too large"));}println!("{}",transact(home,serde_json::from_str(&input).map_err(io::Error::other)?)?);Ok(())}
use crate::session_runtime::types::{ProviderId,SessionAttachment,SessionKey,SessionSnapshot};
use sha2::{Digest,Sha256};
fn fingerprint(parts:&[&str])->String {let mut hash=Sha256::new();for part in parts{hash.update((part.len() as u64).to_be_bytes());hash.update(part.as_bytes());}hex::encode(hash.finalize())}
fn native_owner(key:&SessionKey,snapshot:Option<&SessionSnapshot>)->Owner{
    let ext=snapshot.map(|s|&s.native_ext).unwrap_or(&Value::Null);
    let host=match key.provider {
        ProviderId::Dsh if ext["dshOwner"]["kind"].as_str()==Some("direct")=>format!("dsh:{}",fingerprint(&[ext["dshOwner"]["baseUrl"].as_str().unwrap_or(""),ext["dshOwner"]["authority"].as_str().unwrap_or("")])),
        _=>"local".into(),
    };
    Owner{host,profile:key.profile.clone(),provider:key.provider.as_str().into(),conversation_id:key.conversation_id.clone()}
}
fn local_blob_exists(home:&Path,key:&str)->bool {
    let root=home.join("chat_attachments");
    let candidate=if let Some(name)=key.strip_prefix("app-blob:"){
        let (hash,ext)=name.split_once('.').unwrap_or((name,""));
        if hash.len()!=64||!hash.bytes().all(|b|b.is_ascii_digit()||matches!(b,b'a'..=b'f'))||ext.len()>16||!ext.bytes().all(|b|b.is_ascii_digit()||matches!(b,b'a'..=b'z')){return false;}root.join("blobs").join(name)
    }else if let Some(id)=key.strip_prefix("app-attachment:"){
        if id.len()!=40||!id.starts_with("att_")||!id[4..].bytes().all(|b|b.is_ascii_hexdigit()||b==b'-'){return false;}root.join(id)
    }else{return false;};
    match (home.canonicalize(),candidate.canonicalize(),fs::symlink_metadata(&candidate)){
        (Ok(home),Ok(canonical),Ok(meta))=>canonical==home.join(candidate.strip_prefix(root.parent().unwrap()).unwrap()) && !meta.file_type().is_symlink()&&(meta.is_file()||meta.is_dir()),_=>false,
    }
}
fn keys(home:&Path,attachments:&[SessionAttachment],params:&mut Value)->io::Result<BTreeSet<String>> {
    let mut keys=BTreeSet::new();
    for att in attachments{
        if !att.id.is_empty(){keys.insert(format!("native-id:{}",att.id));}
        if !att.path.is_empty()&&!att.path.starts_with("content://"){keys.insert(format!("external:{}",att.path));}
        if let Some(payload)=att.base64.as_ref(){keys.insert(format!("inline-sha256:{}",fingerprint(&[payload])));}
    }
    if let Some(value)=params.as_object_mut().and_then(|o|o.remove("hostResourceKeys")){
        let supplied:Vec<String>=serde_json::from_value(value).map_err(io::Error::other)?;
        for key in supplied {if !local_blob_exists(home,&key){return Err(invalid("unverified host attachment key"));}keys.insert(key);}
    }
    Ok(keys)
}
#[derive(Clone)]pub(crate) struct NativeTxn{txn:String,owner:Owner,creating:bool}
fn native_call(home:&Path,op:Operation)->io::Result<Value>{transact(home,Request{operation:op,legacy:BTreeMap::new(),ack_only:true})}
async fn native_async(home:PathBuf,op:Operation)->io::Result<Value>{tokio::task::spawn_blocking(move||native_call(&home,op)).await.map_err(io::Error::other)?}
pub(crate) async fn stage_native(home:Option<&PathBuf>,key:&SessionKey,snapshot:Option<&SessionSnapshot>,attachments:&[SessionAttachment],params:&mut Value,creating:bool)->io::Result<Option<NativeTxn>>{
    stage_native_media(home,key,snapshot,attachments,params,creating,BTreeSet::new()).await
}
pub(crate) async fn stage_native_media(home:Option<&PathBuf>,key:&SessionKey,snapshot:Option<&SessionSnapshot>,attachments:&[SessionAttachment],params:&mut Value,creating:bool,media_refs:BTreeSet<String>)->io::Result<Option<NativeTxn>>{
    let Some(home)=home else { if let Some(obj)=params.as_object_mut(){obj.remove("hostResourceKeys");}return Ok(None);};
    let mut keys=keys(home,attachments,params)?;keys.extend(media_refs);if keys.is_empty(){return Ok(None);}
    static SEQ:std::sync::atomic::AtomicU64=std::sync::atomic::AtomicU64::new(0);
    let txn=format!("native-{}-{}-{}",std::process::id(),std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos(),SEQ.fetch_add(1,std::sync::atomic::Ordering::Relaxed));
    let mut owner=native_owner(key,snapshot);if creating{owner.host="pending-create".into();}
    native_async(home.clone(),Operation::StageBound{txn:txn.clone(),owner:owner.clone(),keys}).await?;
    Ok(Some(NativeTxn{txn,owner,creating}))
}
/// Both normal and Team native sends use the same attachment admission and optional media reference.
pub(crate) async fn stage_native_input(home:Option<&PathBuf>, workspace:Option<&Path>,key:&SessionKey,snapshot:Option<&SessionSnapshot>,attachments:&[SessionAttachment],params:&mut Value,input:&Value)->io::Result<(Option<Value>,Option<NativeTxn>)>{
    if let Some(ws) = workspace {
        super::upload_janitor::claim_from_text_and_attachments(ws, attachments, input);
    }
    let mut media_input=None;
    let media_refs=if attachments.iter().any(|att|att.mime_type.as_deref().is_some_and(|m|m.starts_with("audio/")||m.starts_with("video/"))) && media::is_local_owner(key,snapshot){
        match (home,workspace){
            (Some(home),Some(workspace))=>{
                let mut prepared=input.clone();
                let refs=media::prepare_prompt(home,workspace,attachments,params,&mut prepared);
                if !refs.is_empty(){media_input=Some(prepared);}
                refs
            }
            _=>Default::default(),
        }
    }else{Default::default()};
    let staged=stage_native_media(home,key,snapshot,attachments,params,false,media_refs).await?;
    Ok((media_input,staged))
}
pub(crate) async fn finish_native(home:Option<&PathBuf>,txn:Option<NativeTxn>,key:&SessionKey,snapshot:Option<&SessionSnapshot>)->bool{
    let (Some(home),Some(txn))=(home,txn) else{return true};
    let owner=native_owner(key,snapshot);
    if txn.owner.profile!=owner.profile||txn.owner.provider!=owner.provider||!txn.creating&&txn.owner!=owner{return false;}
    let op=if txn.creating{Operation::CommitCreated{txn:txn.txn,owner}}else{Operation::Commit{txn:txn.txn,owner}};
    match native_async(home.clone(),op).await{Ok(_)=>true,Err(e)=>{eprintln!("[agclio:attachments] native resource receipt pending: {e}");false}}
}
pub(crate) async fn abort_native(home:Option<&PathBuf>,txn:Option<NativeTxn>,not_dispatched:bool){if not_dispatched {if let (Some(home),Some(txn))=(home,txn){if let Err(e)=native_async(home.clone(),Operation::Abort{txn:txn.txn}).await{eprintln!("[agclio:attachments] native resource abort pending: {e}");}}}}
pub(crate) async fn release_native(home:Option<&PathBuf>,key:&SessionKey,snapshot:Option<&SessionSnapshot>)->bool{let Some(home)=home else{return true};match index_exists(home){Ok(false)=>return true,Err(_)=>return false,Ok(true)=>{}}native_async(home.clone(),Operation::Release{owner:native_owner(key,snapshot)}).await.is_ok()}
pub(crate) async fn fork_native(home:Option<&PathBuf>,source:&SessionKey,snapshot:Option<&SessionSnapshot>,fork:&SessionSnapshot)->bool{let Some(home)=home else{return true};match index_exists(home){Ok(false)=>return true,Err(_)=>return false,Ok(true)=>{}}native_async(home.clone(),Operation::Share{from:native_owner(source,snapshot),to:native_owner(&fork.key,Some(fork))}).await.is_ok()}
pub(crate) async fn list_native(home:Option<&PathBuf>,key:&SessionKey,snapshot:Option<&SessionSnapshot>)->io::Result<Value>{match home{Some(home)=>native_async(home.clone(),Operation::List{owner:native_owner(key,snapshot)}).await,None=>Ok(json!({"success":true,"references":[]}))}}
#[cfg(test)]mod tests{use super::*;
fn req(v:Value)->Request{serde_json::from_value(v).unwrap()}
fn owner(h:&str,p:&str,v:&str,id:&str)->Value{json!({"host":h,"profile":p,"provider":v,"conversationId":id})}
#[test]fn durable_scope_fork_pending_and_legacy(){
let home=std::env::temp_dir().join(format!("agclio-resource-{}-{}",std::process::id(),std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));let a=owner("local","p","codex","same");let b=owner("local","p","dsh","same");let c=owner("local","q","codex","same");let d=owner("remote","p","codex","same");let call=|v|transact(&home,req(v)).unwrap();
call(json!({"op":"stage","txn":"draft","owner":owner("local","p","codex","draft"),"keys":["app-blob:one"],"legacy":{"same":["app-blob:old"]}}));assert!(transact(&home,req(json!({"op":"commit","txn":"draft","owner":d}))).is_err());call(json!({"op":"commit","txn":"draft","owner":a}));for (o,k) in [(&b,"b"),(&c,"c"),(&d,"d")]{call(json!({"op":"retain","owner":o,"keys":[k]}));}call(json!({"op":"share","from":a,"to":b}));assert_eq!(call(json!({"op":"release","owner":a}))["references"],json!(["app-blob:old","app-blob:one","b","c","d"]));assert_eq!(call(json!({"op":"release","owner":b}))["references"],json!(["app-blob:old","c","d"]));call(json!({"op":"stage","txn":"unknown","owner":owner("local","p","codex","unknown"),"keys":["pending"]}));assert_eq!(call(json!({"op":"references"}))["references"],json!(["app-blob:old","c","d","pending"]));assert_eq!(call(json!({"op":"abort","txn":"unknown"}))["references"],json!(["app-blob:old","c","d"]));fs::remove_dir_all(home).unwrap();}}

#[cfg(test)]
mod offline_attachment_tests {
    use super::*;
    #[test]
    fn offline_rows_are_protected_and_legacy_migrated_rooms_are_not_live() {
        let home=tempfile::tempdir().unwrap();
        let dir=home.path().join("team_dot");
        fs::create_dir_all(dir.join("threads")).unwrap();
        let old="a".repeat(64);
        let fresh="b".repeat(64);
        let untouched="c".repeat(64);
        let attachment=|hash:&str|json!({"attachments":[{"localUri":format!("content://provider/{hash}.jpg")}]});
        fs::write(dir.join("threads/migrated.json"),json!([attachment(&old)]).to_string()).unwrap();
        fs::write(dir.join("threads/untouched.json"),json!([attachment(&untouched)]).to_string()).unwrap();
        let db=rusqlite::Connection::open(dir.join("offline.sqlite3")).unwrap();
        db.execute_batch("CREATE TABLE dot_offline_documents(scope TEXT PRIMARY KEY,writer TEXT,next_seq INTEGER,scalar_json TEXT,deleted INTEGER);
            CREATE TABLE dot_offline_messages(scope TEXT,position INTEGER,payload TEXT,PRIMARY KEY(scope,position));
            INSERT INTO dot_offline_documents VALUES('room:migrated','app',2,NULL,0);").unwrap();
        db.execute("INSERT INTO dot_offline_messages VALUES('room:migrated',0,?1)",[attachment(&fresh).to_string()]).unwrap();
        drop(db);
        let refs=persisted_team_blob_refs(home.path()).unwrap();
        assert!(!refs.contains(&format!("app-blob:{old}.jpg")));
        assert!(refs.contains(&format!("app-blob:{fresh}.jpg")));
        assert!(refs.contains(&format!("app-blob:{untouched}.jpg")));
    }

    #[test]
    fn corrupt_offline_database_never_reports_empty_refs() {
        let home=tempfile::tempdir().unwrap();
        let dir=home.path().join("team_dot");
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("offline.sqlite3"), vec![0x55; 4096]).unwrap();
        assert!(persisted_team_blob_refs(home.path()).is_err());
    }
}

#[cfg(test)]
mod sqlite_index_tests {
    use super::*;
    #[test]
    fn legacy_owner_pending_and_legacy_refs_migrate_atomically() {
        let home=tempfile::tempdir().unwrap();
        let root=home.path().join("chat_resource_index");
        fs::create_dir_all(&root).unwrap();
        let a=json!({"host":"local","profile":"p","provider":"codex","conversationId":"one"});
        let b=json!({"host":"local","profile":"p","provider":"codex","conversationId":"draft"});
        let old=json!({"version":1,"owners":[{"owner":a,"keys":["committed"]}],
            "pending":{"draft":{"owner":b,"keys":["pending"]}},"legacy":{"old":["legacy"]}});
        let path=root.join("index-v1.json");
        fs::write(&path,old.to_string()).unwrap();
        let call=|v|transact(home.path(),serde_json::from_value(v).unwrap()).unwrap();
        assert_eq!(call(json!({"op":"references"}))["references"],json!(["committed","legacy","pending"]));
        assert!(path.exists());
        call(json!({"op":"commit","txn":"draft","owner":a}));
        assert_eq!(call(json!({"op":"list","owner":a}))["references"],json!(["committed","pending"]));
        call(json!({"op":"release","owner":a}));
        // A stale file surviving cleanup cannot resurrect retired owners.
        fs::write(&path,old.to_string()).unwrap();
        assert_eq!(call(json!({"op":"references"}))["references"],json!(["legacy"]));
    }
    #[test]
    fn corrupt_legacy_cannot_be_mistaken_for_empty_refs() {
        let home=tempfile::tempdir().unwrap();
        let root=home.path().join("chat_resource_index");
        fs::create_dir_all(&root).unwrap();
        fs::write(root.join("index-v1.json"),b"{partial").unwrap();
        let req=||serde_json::from_value(json!({"op":"references"})).unwrap();
        assert!(transact(home.path(),req()).is_err());
        assert!(transact(home.path(),req()).is_err());
        assert!(root.join("index-v1.json").exists());
    }
}


#[cfg(test)]
mod ack_only_tests {
    use super::*;
    fn owner(id:&str)->Owner{Owner{host:"local".into(),profile:"work".into(),provider:"codex".into(),conversation_id:id.into()}}
    fn call(home:&Path,value:Value)->io::Result<Value>{transact(home,serde_json::from_value(value).unwrap())}
    #[test]
    fn native_and_opt_in_mutations_return_only_ack_while_old_cli_and_reads_keep_refs(){
        let home=tempfile::tempdir().unwrap();let home=home.path();
        let a=owner("one");let b=owner("two");
        let ack=native_call(home,Operation::Retain{owner:a.clone(),keys:BTreeSet::from(["first".into()])}).unwrap();
        assert_eq!(ack,json!({"success":true,"references":[]}));
        let old=call(home,json!({"op":"retain","owner":b,"keys":["second"]})).unwrap();
        assert_eq!(old["references"],json!(["first","second"]));
        let staged=call(home,json!({"op":"stage","ackOnly":true,"txn":"draft","owner":owner("draft"),"keys":["third"]})).unwrap();
        assert_eq!(staged["references"],json!([]));
        let wrong=Owner{profile:"foreign".into(),..a.clone()};
        assert!(call(home,json!({"op":"commit","ackOnly":true,"txn":"draft","owner":wrong})).is_err());
        assert_eq!(call(home,json!({"op":"commit","ackOnly":true,"txn":"draft","owner":a})).unwrap()["references"],json!([]));
        assert_eq!(native_call(home,Operation::List{owner:a.clone()}).unwrap()["references"],json!(["first","third"]));
        assert_eq!(call(home,json!({"op":"references","ackOnly":true})).unwrap()["references"],json!(["first","second","third"]));
        assert_eq!(call(home,json!({"op":"release","owner":b})).unwrap()["references"],json!(["first","third"]));
    }

    #[test]
    fn release_ack_reclaims_only_preview_with_no_owner_pending_or_legacy_reference(){
        let home=tempfile::tempdir().unwrap();let home=home.path();
        let dir=home.join("chat_resource_index/previews");fs::create_dir_all(&dir).unwrap();
        let ids=["a".repeat(64),"b".repeat(64),"c".repeat(64),"d".repeat(64)];
        let key=|i:usize|format!("native-preview:{}",ids[i]);
        for id in &ids{fs::write(dir.join(id),b"fixture").unwrap();}
        let a=owner("one");
        native_call(home,Operation::Retain{owner:a.clone(),keys:(0..4).map(key).collect()}).unwrap();
        native_call(home,Operation::Retain{owner:owner("two"),keys:BTreeSet::from([key(1)])}).unwrap();
        native_call(home,Operation::StageBound{txn:"pending".into(),owner:owner("three"),keys:BTreeSet::from([key(2)])}).unwrap();
        call(home,json!({"op":"retain","ackOnly":true,"owner":owner("four"),"keys":[],"legacy":{"old":[key(3)]}})).unwrap();
        assert_eq!(native_call(home,Operation::Release{owner:a}).unwrap()["references"],json!([]));
        assert!(!dir.join(&ids[0]).exists());
        assert!(ids[1..].iter().all(|id|dir.join(id).exists()));
        assert_eq!(native_call(home,Operation::List{owner:owner("two")}).unwrap()["references"],json!([key(1)]));
        assert_eq!(call(home,json!({"op":"references"})).unwrap()["references"],json!([key(1),key(2),key(3)]));
    }
}
