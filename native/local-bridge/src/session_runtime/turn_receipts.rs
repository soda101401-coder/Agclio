//! Durable admission receipts beneath the existing session store. These are
//! transport evidence, never a transcript/database or a second session truth.
use super::{driver::{DriverContext,DriverError},types::{DeliveryMode,SessionAttachment,SessionKey}};
use crate::services::app_db;
use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use serde::{Deserialize,Serialize};
use serde_json::{json,Value};
use sha2::{Digest,Sha256};
use std::{collections::HashMap,fs,io::{self,Write},path::{Path,PathBuf},sync::Mutex};

const VERSION:u8=1;
const MAX_MEMORY_RECEIPTS:usize=2048;
const MAX_RECEIPT_BYTES:u64=16*1024;

struct DigestWriter(Sha256);
impl Write for DigestWriter {
    fn write(&mut self,bytes:&[u8])->io::Result<usize>{self.0.update(bytes);Ok(bytes.len())}
    fn flush(&mut self)->io::Result<()>{Ok(())}
}
fn digest(value:&impl Serialize)->io::Result<String>{
    let mut writer=DigestWriter(Sha256::new());
    serde_json::to_writer(&mut writer,value).map_err(io::Error::other)?;
    Ok(hex::encode(writer.0.finalize()))
}

pub(super) fn fingerprint(key:&SessionKey,logical_runtime:Option<&str>,ctx:&DriverContext,input:&Value,
    attachments:&[SessionAttachment],params:&Value,delivery:Option<&DeliveryMode>)->io::Result<String>{
    // Stream into the digest: no second allocation of potentially large base64
    // attachments. Timeout is transport waiting, not a change of user intent.
    // A process generation or socket ID may legitimately change on reconnect.
    // It is not a new user intent. Keep logical runtime, and only use a direct
    // instance as a routing fence when no logical runtime has been resolved.
    let direct_scope=if logical_runtime.is_none(){ctx.instance_id.as_deref()}else{None};
    digest(&(VERSION,key,logical_runtime,direct_scope,input,attachments,params,delivery))
}

#[derive(Clone,Serialize,Deserialize)]
#[serde(rename_all="snake_case")]
enum State{Reserved,Accepted{ack:Value}}
#[derive(Clone,Serialize,Deserialize)]
struct Receipt{version:u8,fingerprint:String,state:State}
impl Receipt {
    fn validate(&self)->io::Result<()>{
        if self.version!=VERSION||self.fingerprint.len()!=64||!self.fingerprint.bytes().all(|x|x.is_ascii_hexdigit()){
            return Err(io::Error::new(io::ErrorKind::InvalidData,"invalid send receipt"));
        }
        Ok(())
    }
}

pub(super) enum Lookup{Missing,Unconfirmed,Mismatch,Accepted(Value)}
pub(super) struct TurnReceiptStore{
    root:Option<PathBuf>,
    // Used only by explicitly ephemeral SessionRuntime instances (unit tests).
    memory:Mutex<HashMap<(SessionKey,String),Receipt>>,
}
impl TurnReceiptStore {
    pub fn new(home:Option<&Path>)->Self{
        Self{root:home.map(|p|p.join(".agclio").join("session_runtime").join("send_receipts_v1")),
             memory:Mutex::new(HashMap::new())}
    }
    fn db_dir(&self)->io::Result<Option<PathBuf>>{
        self.root.as_ref().map(|root|root.ancestors().nth(3).map(|home|home.join("agent-data"))
            .ok_or_else(||io::Error::other("missing session store home"))).transpose()
    }
    fn db(&self,write:bool)->io::Result<Option<Connection>>{
        let Some(dir)=self.db_dir()? else{return Ok(None)};
        if !write {
            if let Some(db)=app_db::open_read(&dir)?{
                if migration_ready(&db)?{return Ok(Some(db))}
            }
        }
        let mut db=app_db::open_write_durable(&dir)?;
        if !migration_ready(&db)?{
            let tx=db.transaction_with_behavior(TransactionBehavior::Immediate).map_err(io::Error::other)?;
            if !migration_ready(&tx)?{
            tx.execute_batch("CREATE TABLE IF NOT EXISTS turn_receipts(scope TEXT NOT NULL, txn TEXT NOT NULL, fingerprint TEXT NOT NULL, state INTEGER NOT NULL, body BLOB, PRIMARY KEY(scope,txn)) WITHOUT ROWID;
                CREATE TABLE IF NOT EXISTS turn_receipts_migration(version INTEGER PRIMARY KEY);").map_err(io::Error::other)?;
                import_legacy(&tx,self.root.as_ref().unwrap())?;
                tx.execute("INSERT INTO turn_receipts_migration VALUES(1)",[]).map_err(io::Error::other)?;
            }
            tx.commit().map_err(io::Error::other)?;
            // Legacy recovery copies are not consulted after commit.
        }
        Ok(Some(db))
    }
    fn read(&self,key:&SessionKey,id:&str)->io::Result<Option<Receipt>>{
        let receipt:Option<Receipt>=if let Some(db)=self.db(false)?{
            let row:Option<Option<Vec<u8>>>=db.query_row("SELECT body FROM turn_receipts WHERE scope=?1 AND txn=?2",
                params![digest(key)?,digest(&id)?],|r|r.get(0)).optional().map_err(io::Error::other)?;
            match row {Some(Some(bytes))=>Some(decode(&bytes)?),
                Some(None)=>return Err(io::Error::new(io::ErrorKind::InvalidData,"invalid migrated send receipt")),
                None=>None}
        }else{self.memory.lock().unwrap_or_else(|e|e.into_inner()).get(&(key.clone(),id.into())).cloned()};
        if let Some(ref r)=receipt{r.validate()?;}
        Ok(receipt)
    }

    pub fn lookup(&self,key:&SessionKey,id:&str,fingerprint:&str)->io::Result<Lookup>{
        Ok(match self.read(key,id)?{
            None=>Lookup::Missing,
            Some(r) if r.fingerprint!=fingerprint=>Lookup::Mismatch,
            Some(Receipt{state:State::Reserved,..})=>Lookup::Unconfirmed,
            Some(Receipt{state:State::Accepted{ack},..})=>Lookup::Accepted(ack),
        })
    }
    pub fn reserve(&self,key:&SessionKey,id:&str,fingerprint:&str)->io::Result<()>{
        let receipt=Receipt{version:VERSION,fingerprint:fingerprint.to_owned(),state:State::Reserved};
        receipt.validate()?;
        if let Some(db)=self.db(true)?{
            db.execute("INSERT INTO turn_receipts(scope,txn,fingerprint,state,body) VALUES(?1,?2,?3,0,?4)",
                params![digest(key)?,digest(&id)?,fingerprint,serde_json::to_vec(&receipt).map_err(io::Error::other)?])
                .map_err(io::Error::other)?;
        }else{
            let mut mem=self.memory.lock().unwrap_or_else(|e|e.into_inner());
            if mem.len()>=MAX_MEMORY_RECEIPTS{return Err(io::Error::other("ephemeral send receipt capacity exhausted"));}
            if mem.contains_key(&(key.clone(),id.into())){return Err(io::Error::new(io::ErrorKind::AlreadyExists,"already admitted"));}
            mem.insert((key.clone(),id.into()),receipt);
        }
        Ok(())
    }
    pub fn accept(&self,key:&SessionKey,id:&str,fingerprint:&str,result:&Value)->io::Result<()>{
        let receipt=Receipt{version:VERSION,fingerprint:fingerprint.to_owned(),state:State::Accepted{ack:acceptance(result)}};
        if let Some(db)=self.db(true)?{
            let changed=db.execute("UPDATE turn_receipts SET state=1,body=?4 WHERE scope=?1 AND txn=?2 AND fingerprint=?3 AND state=0",
                params![digest(key)?,digest(&id)?,fingerprint,serde_json::to_vec(&receipt).map_err(io::Error::other)?]).map_err(io::Error::other)?;
            if changed!=1{return Err(io::Error::other("send receipt reservation changed"))}
        }else{
            let mut mem=self.memory.lock().unwrap_or_else(|e|e.into_inner());
            if !matches!(mem.get(&(key.clone(),id.into())),Some(Receipt{state:State::Reserved,fingerprint:f,..}) if f==fingerprint){return Err(io::Error::other("send receipt reservation changed"))}
            mem.insert((key.clone(),id.into()),receipt);
        }
        Ok(())
    }
    pub fn release_rejected(&self,key:&SessionKey,id:&str,fingerprint:&str)->io::Result<()>{
        if let Some(db)=self.db(true)?{
            let changed=db.execute("DELETE FROM turn_receipts WHERE scope=?1 AND txn=?2 AND fingerprint=?3 AND state=0",
                params![digest(key)?,digest(&id)?,fingerprint]).map_err(io::Error::other)?;
            if changed!=1{return Err(io::Error::other("send receipt reservation changed"))}
        }else{
            let mut mem=self.memory.lock().unwrap_or_else(|e|e.into_inner());
            if !matches!(mem.get(&(key.clone(),id.into())),Some(Receipt{state:State::Reserved,fingerprint:f,..}) if f==fingerprint){return Err(io::Error::other("send receipt reservation changed"))}
            mem.remove(&(key.clone(),id.into()));
        }
        Ok(())
    }
    pub fn clear_session(&self,key:&SessionKey)->io::Result<()>{
        if let Some(db)=self.db(true)?{
            db.execute("DELETE FROM turn_receipts WHERE scope=?1",[digest(key)?]).map_err(io::Error::other)?;
        }else{self.memory.lock().unwrap_or_else(|e|e.into_inner()).retain(|(k,_),_|k!=key);}
        Ok(())
    }
}

fn migration_ready(db:&Connection)->io::Result<bool>{
    let table:bool=db.query_row("SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='turn_receipts_migration')",[],|r|r.get(0)).map_err(io::Error::other)?;
    if !table{return Ok(false)}
    match db.query_row("SELECT version FROM turn_receipts_migration",[],|r|r.get::<_,i64>(0)).optional().map_err(io::Error::other)? { Some(1)=>Ok(true), _=>Err(io::Error::new(io::ErrorKind::InvalidData,"invalid send receipt migration version")) }
}

fn decode(bytes:&[u8])->io::Result<Receipt>{
    if bytes.len() as u64>MAX_RECEIPT_BYTES{return Err(io::Error::new(io::ErrorKind::InvalidData,"send receipt too large"));}
    let receipt:Receipt=serde_json::from_slice(bytes).map_err(io::Error::other)?;
    receipt.validate()?;
    Ok(receipt)
}

fn legacy_entries(root:&Path)->io::Result<Option<fs::ReadDir>>{
    match fs::read_dir(root){Ok(entries)=>Ok(Some(entries)),Err(e) if e.kind()==io::ErrorKind::NotFound=>Ok(None),Err(e)=>Err(e)}
}

fn import_legacy(db:&Connection,root:&Path)->io::Result<()>{
    use std::io::Read;
    let Some(scopes)=legacy_entries(root)? else{return Ok(())};
    for scope in scopes {
        let scope=scope?;
        let name=scope.file_name().to_string_lossy().into_owned();
        if !scope.file_type()?.is_dir(){return Err(io::Error::new(io::ErrorKind::InvalidData,"invalid legacy receipt scope"))}
        let Some(files)=legacy_entries(&scope.path())? else{continue};
        for file in files{
            let file=file?;
            // Interrupted atomic temp files do not represent a committed receipt.
            let path=file.path();
            if path.extension().and_then(|e|e.to_str())!=Some("json"){continue}
            let txn=path.file_stem().and_then(|s|s.to_str()).ok_or_else(||io::Error::other("invalid receipt name"))?;
            let mut bytes=Vec::new();
            let decoded=fs::File::open(&path)?.take(MAX_RECEIPT_BYTES+1).read_to_end(&mut bytes).and_then(|_|decode(&bytes));
            let (fingerprint,state,body)=match decoded{
                Ok(r)=>(r.fingerprint,if matches!(r.state,State::Reserved){0}else{1},Some(bytes)),
                Err(_)=>(String::new(),2,None),
            };
            db.execute("INSERT INTO turn_receipts(scope,txn,fingerprint,state,body) VALUES(?1,?2,?3,?4,?5)",
                params![name,txn,fingerprint,state,body]).map_err(io::Error::other)?;
        }
    }
    Ok(())
}

fn acceptance(result:&Value)->Value{
    // Native send success attests dispatch, not a finished answer. Only known
    // small receipt fields are persisted; no native output/prompt/path/token.
    let mut ack=json!({"accepted":true,"nativeReceiptConfirmed":true});
    for key in ["turnId","requestId","clientMessageId","uuid","queuedSubmissionId"] {
        if let Some(id)=result[key].as_str().filter(|s|!s.is_empty()&&s.len()<=256&&!s.chars().any(char::is_control)){
            ack[key]=json!(id);
        }
    }
    if ack.get("turnId").is_none(){
        if let Some(id)=result["result"]["turnId"].as_str().or_else(||result["result"]["turn"]["id"].as_str()).filter(|s|!s.is_empty()&&s.len()<=256&&!s.chars().any(char::is_control)){ack["turnId"]=json!(id);}
    }
    if let Some(queued)=result["queued"].as_bool(){ack["queued"]=json!(queued)}
    if let Some(disposition)=result["disposition"].as_str().filter(|s|matches!(*s,"queued"|"turn_queued"|"sent"|"accepted"|"started"|"steered")){ack["disposition"]=json!(disposition)}
    ack
}
pub(super) fn mismatched()->DriverError{
    // A stale route or replaced payload might be the original ambiguous action.
    // Never let a mismatch falsely tell the UI that the earlier send was absent.
    DriverError{status:axum::http::StatusCode::CONFLICT,
        message:"Client transaction ID is already bound to another send intent; check its original delivery".into(),outcome:None}
}
pub(super) fn unconfirmed()->DriverError{
    // Explicitly not NOT_DISPATCHED: clients must keep their uncertain draft
    // and re-read the native/session state rather than automatically resend.
    DriverError{status:axum::http::StatusCode::CONFLICT,
        message:"Native send delivery is unconfirmed; check this conversation before retrying".into(),outcome:None}
}

#[cfg(test)] mod tests{
    use super::*;
    use crate::session_runtime::types::ProviderId;
    fn key(profile:&str)->SessionKey{SessionKey::validated(profile,ProviderId::Codex,"same").unwrap()}
    fn fp(k:&SessionKey,text:&str)->String{fingerprint(k,Some("rt"),&DriverContext::default(),&json!(text),&[],&Value::Null,None).unwrap()}
    #[test] fn restart_recovers_admission_without_replay_or_sensitive_body(){
        let home=tempfile::tempdir().unwrap();let k=key("work");let f=fp(&k,"private prompt");
        let store=TurnReceiptStore::new(Some(home.path()));
        assert!(matches!(store.lookup(&k,"id",&f).unwrap(),Lookup::Missing));
        store.reserve(&k,"id",&f).unwrap();
        drop(store);
        let store=TurnReceiptStore::new(Some(home.path()));
        assert!(matches!(store.lookup(&k,"id",&f).unwrap(),Lookup::Unconfirmed));
        assert!(store.reserve(&k,"id",&f).is_err());
        assert!(matches!(store.lookup(&k,"id",&fp(&k,"different")).unwrap(),Lookup::Mismatch));
        assert!(matches!(store.lookup(&key("other"),"id",&f).unwrap(),Lookup::Missing));
        store.accept(&k,"id",&f,&json!({"result":{"turn":{"id":"turn-1","text":"private native text"}},"queued":false,"token":"secret"})).unwrap();
        let db=store.db(false).unwrap().unwrap();
        let raw=String::from_utf8(db.query_row("SELECT body FROM turn_receipts",[],|r|r.get::<_,Vec<u8>>(0)).unwrap()).unwrap();
        assert!(!raw.contains("private")&&!raw.contains("secret"));
        let reopened=TurnReceiptStore::new(Some(home.path()));
        match reopened.lookup(&k,"id",&f).unwrap(){Lookup::Accepted(v)=>{assert_eq!(v["turnId"],"turn-1");assert_eq!(v["nativeReceiptConfirmed"],true);},_=>panic!("missed accepted receipt")}
        reopened.clear_session(&k).unwrap();
        assert!(matches!(reopened.lookup(&k,"id",&f).unwrap(),Lookup::Missing));
    }
    #[test] fn native_steer_and_queue_keep_exact_recovery_identity(){
        assert_eq!(acceptance(&json!({"success":true,"result":{"turnId":"turn-1"}}))["turnId"],"turn-1");
        assert_eq!(acceptance(&json!({"accepted":true,"queued":true,"queuedSubmissionId":"q-1"}))["queuedSubmissionId"],"q-1");
    }
    #[test] fn exact_rejected_admission_can_retry_but_corrupt_receipt_cannot(){
        let home=tempfile::tempdir().unwrap();let k=key("work");let f=fp(&k,"hi");
        let store=TurnReceiptStore::new(Some(home.path()));store.reserve(&k,"id",&f).unwrap();
        assert!(store.release_rejected(&k,"id",&fp(&k,"wrong")).is_err());
        store.release_rejected(&k,"id",&f).unwrap();
        store.reserve(&k,"id",&f).unwrap();
        store.db(true).unwrap().unwrap().execute("UPDATE turn_receipts SET state=2,body=NULL",[]).unwrap();
        assert!(store.lookup(&k,"id",&f).is_err());
        assert!(store.reserve(&k,"id",&f).is_err());
    }
    #[test] fn fingerprint_covers_attachment_delivery_and_logical_owner(){
        let k=key("work");let ctx=DriverContext::default();let prompt=json!("hi");let params=json!({"model":"m"});
        let a:SessionAttachment=serde_json::from_value(json!({"id":"one","base64":"YQ=="})).unwrap();
        let b:SessionAttachment=serde_json::from_value(json!({"id":"one","base64":"Yg=="})).unwrap();
        let hash=|runtime,attachment:&SessionAttachment,delivery|fingerprint(&k,runtime,&ctx,&prompt,std::slice::from_ref(attachment),&params,delivery).unwrap();
        let baseline=hash(Some("rt"),&a,None);
        assert_ne!(baseline,hash(Some("rt"),&b,None));
        assert_ne!(baseline,hash(Some("other"),&a,None));
        assert_ne!(baseline,hash(Some("rt"),&a,Some(&DeliveryMode::Steer)));
        let renewed=DriverContext{codex_generation:Some(99),instance_id:Some("replacement".into()),..Default::default()};
        assert_eq!(baseline,fingerprint(&k,Some("rt"),&renewed,&prompt,std::slice::from_ref(&a),&params,None).unwrap());
    }
    #[test] fn legacy_receipts_migrate_once_without_losing_unknown_or_released_state(){
        let home=tempfile::tempdir().unwrap();let k=key("work");let f=fp(&k,"hi");
        let root=home.path().join(".agclio/session_runtime/send_receipts_v1");
        let scope=root.join(digest(&k).unwrap());fs::create_dir_all(&scope).unwrap();
        let path=|id:&str|scope.join(format!("{}.json",digest(&id).unwrap()));
        let accepted=Receipt{version:VERSION,fingerprint:f.clone(),state:State::Accepted{ack:json!({"turnId":"native"})}};
        fs::write(path("accepted"),serde_json::to_vec(&accepted).unwrap()).unwrap();
        fs::write(path("damaged"),b"{partial").unwrap();
        let pending=Receipt{version:VERSION,fingerprint:f.clone(),state:State::Reserved};
        fs::write(path("pending"),serde_json::to_vec(&pending).unwrap()).unwrap();
        let store=TurnReceiptStore::new(Some(home.path()));
        assert!(matches!(store.lookup(&k,"accepted",&f).unwrap(),Lookup::Accepted(v) if v["turnId"]=="native"));
        assert!(store.lookup(&k,"damaged",&f).is_err());
        assert!(store.reserve(&k,"damaged",&f).is_err());
        assert!(matches!(store.lookup(&k,"pending",&f).unwrap(),Lookup::Unconfirmed));
        assert!(root.exists());
        store.release_rejected(&k,"pending",&f).unwrap();
        // A retained legacy recovery copy cannot
        // resurrect a released receipt in a subsequent process.
        fs::create_dir_all(&scope).unwrap();
        fs::write(path("pending"),serde_json::to_vec(&pending).unwrap()).unwrap();
        let reopened=TurnReceiptStore::new(Some(home.path()));
        assert!(matches!(reopened.lookup(&k,"pending",&f).unwrap(),Lookup::Missing));
        assert!(matches!(reopened.lookup(&key("other"),"accepted",&f).unwrap(),Lookup::Missing));
        reopened.clear_session(&k).unwrap();
        assert!(matches!(reopened.lookup(&k,"accepted",&f).unwrap(),Lookup::Missing));
    }
    #[test] fn two_receipt_store_instances_cannot_admit_the_same_native_send(){
        let home=tempfile::tempdir().unwrap();let k=key("work");let f=fp(&k,"hi");
        let root=home.path().to_path_buf();let gate=std::sync::Arc::new(std::sync::Barrier::new(2));
        let worker=|gate:std::sync::Arc<std::sync::Barrier>|{let root=root.clone();let k=k.clone();let f=f.clone();std::thread::spawn(move||{let s=TurnReceiptStore::new(Some(&root));gate.wait();s.reserve(&k,"same",&f).is_ok()})};
        let a=worker(gate.clone());let b=worker(gate);
        assert_ne!(a.join().unwrap(),b.join().unwrap());
    }
}
