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
struct Request {#[serde(flatten)] operation:Operation,#[serde(default)] legacy:BTreeMap<String,BTreeSet<String>>}
fn invalid(msg:&'static str)->io::Error {io::Error::new(io::ErrorKind::InvalidInput,msg)}
fn validate_owner(owner:&Owner)->io::Result<()> {
    use crate::session_runtime::types::{valid_profile,valid_conversation_id,ProviderId};
    if owner.host.is_empty() || owner.host.len()>4096 || owner.host.contains('\0') || !valid_profile(&owner.profile) || !valid_conversation_id(&owner.conversation_id) {return Err(invalid("invalid resource owner"));}
    if ProviderId::parse(&owner.provider).is_none() && !(owner.profile=="product" && owner.host=="local" && matches!(owner.provider.as_str(),"team-group"|"team-solo")){return Err(invalid("invalid resource provider"));}
    Ok(())
}
fn same_scope(a:&Owner,b:&Owner)->bool{a.host==b.host&&a.profile==b.profile&&a.provider==b.provider}
impl Index {
    fn retain(&mut self,owner:Owner,keys:BTreeSet<String>)->io::Result<()> {
        validate_owner(&owner)?; if keys.is_empty(){return Ok(());}
        if let Some(row)=self.owners.iter_mut().find(|r|r.owner==owner){row.keys.extend(keys);}else{self.owners.push(Row{owner,keys});}Ok(())
    }
    fn refs(&self)->BTreeSet<String>{self.owners.iter().flat_map(|r|r.keys.iter()).chain(self.pending.values().flat_map(|r|r.keys.iter())).chain(self.legacy.values().flatten()).cloned().collect()}
    fn stage(&mut self,txn:String,owner:Owner,keys:BTreeSet<String>)->io::Result<()> {
        validate_owner(&owner)?;if txn.is_empty()||owner.conversation_id!=txn{return Err(invalid("invalid resource transaction"));}
        if let Some(row)=self.pending.get_mut(&txn){if row.owner!=owner{return Err(invalid("resource transaction scope mismatch"));}row.keys.extend(keys);}else{self.pending.insert(txn,Row{owner,keys});}Ok(())
    }
    fn take_pending(&mut self,txn:&str,owner:&Owner)->io::Result<Option<BTreeSet<String>>>{validate_owner(owner)?;if let Some(row)=self.pending.get(txn){if !same_scope(&row.owner,owner)||(row.owner.conversation_id!=txn&&row.owner.conversation_id!=owner.conversation_id){return Err(invalid("resource receipt scope mismatch"));}}Ok(self.pending.remove(txn).map(|r|r.keys))}
    fn apply(&mut self,req:Request)->io::Result<Value>{
        for (id,keys) in req.legacy {self.legacy.entry(id).or_default().extend(keys);}
        let mut listed=None;
        match req.operation {
            Operation::Stage{txn,owner,keys}=>self.stage(txn,owner,keys)?,
            Operation::StageBound{txn,owner,keys}=>{validate_owner(&owner)?;if txn.is_empty()||self.pending.contains_key(&txn){return Err(invalid("duplicate native resource transaction"));}self.pending.insert(txn,Row{owner,keys});},
            Operation::StageFrom{txn,owner,from}=>{validate_owner(&from)?;let keys=self.owners.iter().find(|r|r.owner==from).map(|r|r.keys.clone()).unwrap_or_default();self.stage(txn,owner,keys)?;}
            Operation::Commit{txn,owner}=>{if let Some(keys)=self.take_pending(&txn,&owner)?{self.retain(owner,keys)?;}},
            Operation::CommitCreated{txn,owner}=>{validate_owner(&owner)?;if let Some(row)=self.pending.get(&txn){if row.owner.host!="pending-create"||row.owner.profile!=owner.profile||row.owner.provider!=owner.provider{return Err(invalid("create resource receipt scope mismatch"));}}if let Some(row)=self.pending.remove(&txn){self.retain(owner,row.keys)?;}},
            Operation::Replace{txn,owner}=>{let keys=self.take_pending(&txn,&owner)?.ok_or_else(||invalid("missing staged snapshot"))?;self.owners.retain(|r|r.owner!=owner);self.retain(owner,keys)?;},
            Operation::Abort{txn}=>{self.pending.remove(&txn);},
            Operation::Retain{owner,keys}=>self.retain(owner,keys)?,
            Operation::Share{from,to}=>{validate_owner(&from)?;validate_owner(&to)?;if let Some(keys)=self.owners.iter().find(|r|r.owner==from).map(|r|r.keys.clone()){self.retain(to,keys)?;}},
            Operation::Release{owner}=>{validate_owner(&owner)?;self.owners.retain(|r|r.owner!=owner);},
            Operation::List{owner}=>{validate_owner(&owner)?;listed=Some(self.owners.iter().find(|r|r.owner==owner).map(|r|r.keys.clone()).unwrap_or_default());},
            Operation::References=>{},
        }
        Ok(json!({"success":true,"references":listed.unwrap_or_else(||self.refs()).into_iter().filter(|k|!media::is_media_ref(k)).collect::<BTreeSet<_>>()}))
    }
}
fn load_index(home:&Path)->io::Result<(PathBuf,fs::File,Index)> {
    let root=home.join("chat_resource_index");fs::create_dir_all(&root)?;
    let lock=OpenOptions::new().create(true).truncate(false).read(true).write(true).open(root.join("index.lock"))?;lock.lock()?;
    let path=root.join("index-v1.json");let index:Index=match fs::read(&path){Ok(b)=>serde_json::from_slice(&b).map_err(io::Error::other)?,Err(e) if e.kind()==io::ErrorKind::NotFound=>Index{version:1,..Default::default()},Err(e)=>return Err(e)};
    if index.version!=1{return Err(invalid("unknown resource schema"));}
    Ok((path,lock,index))
}
mod preview;
pub(crate) mod media;
pub(crate) use preview::{capture_preview, serve_preview};

fn transact(home:&Path,request:Request)->io::Result<Value>{
    let (path,lock,mut index)=load_index(home)?;
    let write=!request.legacy.is_empty()||!matches!(&request.operation,Operation::List{..}|Operation::References);
    let gc=matches!(&request.operation,Operation::References);
    let removed_previews=match &request.operation{Operation::Release{owner}=>index.owners.iter().filter(|r|r.owner==*owner).flat_map(|r|r.keys.iter()).filter_map(|k|k.strip_prefix("native-preview:")).map(str::to_owned).collect::<Vec<_>>(),_=>vec![]};
    let mut result=index.apply(request)?;
    if gc {
        let mut refs=index.refs(); refs.extend(persisted_team_blob_refs(home)?); result["references"]=json!(refs.into_iter().filter(|k|!media::is_media_ref(k)).collect::<BTreeSet<_>>());
    }
    if write{super::storage::write_json_atomic(&path,&index)?;}
    if !removed_previews.is_empty(){let refs=index.refs();for id in removed_previews { if id.len()==64&&id.bytes().all(|b|b.is_ascii_digit()||matches!(b,b'a'..=b'f'))&&!refs.contains(&format!("native-preview:{id}")){let _=fs::remove_file(home.join("chat_resource_index/previews").join(id));}}}
    drop(lock);Ok(result)
}
// Protect local copies from actual persisted product histories after an interrupted index receipt.
// This read-only fallback never authorizes deletion or treats a guessed owner as native truth.
fn persisted_team_blob_refs(home:&Path)->io::Result<BTreeSet<String>> {
    let mut refs=BTreeSet::new();
    fn protect_file(path:&Path,refs:&mut BTreeSet<String>)->io::Result<()> {
        let value:Value=serde_json::from_slice(&fs::read(path)?).map_err(io::Error::other)?;
        let history=if value["dotJournal"].as_bool()==Some(true)||value.get("accepted").is_some(){&value["value"]}else{&value};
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
    for dir in [home.join("team_dot/threads"),home.join(".antigem_bridge/team-control/dot/threads")] {
        match fs::read_dir(dir){Ok(files)=>{for entry in files{let entry=entry?;if entry.file_type()?.is_file()&&entry.path().extension().and_then(|v|v.to_str())==Some("json"){protect_file(&entry.path(),&mut refs)?;}}},Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Err(e)=>return Err(e)}
    }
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
fn native_call(home:&Path,op:Operation)->io::Result<Value>{transact(home,Request{operation:op,legacy:BTreeMap::new()})}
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
pub(crate) async fn release_native(home:Option<&PathBuf>,key:&SessionKey,snapshot:Option<&SessionSnapshot>)->bool{let Some(home)=home else{return true};if !home.join("chat_resource_index/index-v1.json").is_file(){return true;}native_async(home.clone(),Operation::Release{owner:native_owner(key,snapshot)}).await.is_ok()}
pub(crate) async fn fork_native(home:Option<&PathBuf>,source:&SessionKey,snapshot:Option<&SessionSnapshot>,fork:&SessionSnapshot)->bool{let Some(home)=home else{return true};if !home.join("chat_resource_index/index-v1.json").is_file(){return true;}native_async(home.clone(),Operation::Share{from:native_owner(source,snapshot),to:native_owner(&fork.key,Some(fork))}).await.is_ok()}
pub(crate) async fn list_native(home:Option<&PathBuf>,key:&SessionKey,snapshot:Option<&SessionSnapshot>)->io::Result<Value>{match home{Some(home)=>native_async(home.clone(),Operation::List{owner:native_owner(key,snapshot)}).await,None=>Ok(json!({"success":true,"references":[]}))}}
#[cfg(test)]mod tests{use super::*;
fn req(v:Value)->Request{serde_json::from_value(v).unwrap()}
fn owner(h:&str,p:&str,v:&str,id:&str)->Value{json!({"host":h,"profile":p,"provider":v,"conversationId":id})}
#[test]fn durable_scope_fork_pending_and_legacy(){
let home=std::env::temp_dir().join(format!("agclio-resource-{}-{}",std::process::id(),std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos()));let a=owner("local","p","codex","same");let b=owner("local","p","dsh","same");let c=owner("local","q","codex","same");let d=owner("remote","p","codex","same");let call=|v|transact(&home,req(v)).unwrap();
call(json!({"op":"stage","txn":"draft","owner":owner("local","p","codex","draft"),"keys":["app-blob:one"],"legacy":{"same":["app-blob:old"]}}));assert!(transact(&home,req(json!({"op":"commit","txn":"draft","owner":d}))).is_err());call(json!({"op":"commit","txn":"draft","owner":a}));for (o,k) in [(&b,"b"),(&c,"c"),(&d,"d")]{call(json!({"op":"retain","owner":o,"keys":[k]}));}call(json!({"op":"share","from":a,"to":b}));assert_eq!(call(json!({"op":"release","owner":a}))["references"],json!(["app-blob:old","app-blob:one","b","c","d"]));assert_eq!(call(json!({"op":"release","owner":b}))["references"],json!(["app-blob:old","c","d"]));call(json!({"op":"stage","txn":"unknown","owner":owner("local","p","codex","unknown"),"keys":["pending"]}));assert_eq!(call(json!({"op":"references"}))["references"],json!(["app-blob:old","c","d","pending"]));assert_eq!(call(json!({"op":"abort","txn":"unknown"}))["references"],json!(["app-blob:old","c","d"]));fs::remove_dir_all(home).unwrap();}}
