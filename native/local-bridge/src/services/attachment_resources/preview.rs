//! Immutable bytes copied from a real native attachment payload. No native pathname
//! or URL can become a preview capability. Reuses the existing durable owner index.
use super::*;
use axum::{http::{header,HeaderMap,StatusCode},response::{IntoResponse,Response}};
use base64::{engine::general_purpose::STANDARD,Engine};
use crate::session_runtime::store::SessionStore;

const PREFIX:&str="native-preview:";
const MAX_BYTES:usize=12*1024*1024;
const STORE_BYTES:u64=256*1024*1024;
fn valid_id(x:&str)->bool{x.len()==64&&x.bytes().all(|b|b.is_ascii_digit()||matches!(b,b'a'..=b'f'))}
fn dir(home:&Path)->PathBuf{home.join("chat_resource_index").join("previews")}
fn open(home:&Path,id:&str)->io::Result<fs::File>{
    if !valid_id(id){return Err(invalid("invalid attachment id"));}
    super::super::fs_stream::open_regular(home,&dir(home).join(id))
}

fn save(home:&Path,owner:Owner,data:&[u8])->io::Result<String>{
    let id=hex::encode(Sha256::digest(data));
    let (index_path,_lock,mut index)=load_index(home)?;
    match open(home,&id){
        Ok(f) if f.metadata()?.len()==data.len() as u64=>{},
        Ok(_)=>return Err(invalid("invalid stored attachment")),
        Err(e) if e.kind()==io::ErrorKind::NotFound=>{
            fs::create_dir_all(dir(home))?;
            let mut used=0u64;
            for entry in fs::read_dir(dir(home))?{
                let entry=entry?;
                if entry.file_name().to_str().is_some_and(valid_id) && entry.file_type()?.is_file(){used=used.saturating_add(entry.metadata()?.len());}
            }
            if used.saturating_add(data.len() as u64)>STORE_BYTES{return Err(invalid("attachment preview store limit reached"));}
            super::super::fs::atomic_save(&dir(home).join(&id),data)?;
        },
        Err(e)=>return Err(e),
    }
    let key=format!("{PREFIX}{id}");
    if !index.owners.iter().any(|row|row.owner==owner && row.keys.contains(&key)){
        index.retain(owner,BTreeSet::from([key]))?;
        super::super::storage::write_json_atomic(&index_path,&index)?;
    }
    Ok(id)
}

pub(crate) fn capture_preview(store:&SessionStore,key:&SessionKey,encoded:&str)->Option<(String,usize)>{
    if encoded.is_empty() || encoded.len()>MAX_BYTES.div_ceil(3)*4{return None;}
    let bytes=STANDARD.decode(encoded).ok()?;
    if bytes.is_empty()||bytes.len()>MAX_BYTES{return None;}
    let home=store.sync()?.home_dir();
    let owner=store.inspect_snapshot(key,|snapshot|native_owner(key,Some(snapshot))).unwrap_or_else(||native_owner(key,None));
    save(home,owner,&bytes).ok().map(|id|(id,bytes.len()))
}

fn authorized_file(home:&Path,snapshot:&SessionSnapshot,message:&str,id:&str)->io::Result<fs::File>{
    let missing=||io::Error::new(io::ErrorKind::NotFound,"attachment not found");
    if !valid_id(id)||message.is_empty()||message.len()>4096{return Err(missing());}
    let mut rows=snapshot.messages.iter().filter(|m|m.id==message&&matches!(m.role.as_str(),"user"|"assistant"));
    let row=rows.next().ok_or_else(missing)?;
    if rows.next().is_some()||!row.meta["attachments"].as_array().is_some_and(|items|items.iter().any(|item|item["resourceId"].as_str()==Some(id))){return Err(missing());}
    let (_index_path,_lock,index)=load_index(home)?;
    let owner=native_owner(&snapshot.key,Some(snapshot));
    let wanted=format!("{PREFIX}{id}");
    if !index.owners.iter().any(|row|row.owner==owner&&row.keys.contains(&wanted)){return Err(missing());}
    open(home,id)
}

pub(crate) async fn serve_preview(home:PathBuf,snapshot:SessionSnapshot,message:String,id:String,headers:&HeaderMap)->Response{
    let file=match tokio::task::spawn_blocking(move||authorized_file(&home,&snapshot,&message,&id)).await{
        Ok(Ok(f))=>f,_=>return StatusCode::NOT_FOUND.into_response(),
    };
    let mut response=super::super::fs_stream::stream_file(file,Path::new("attachment.bin"),headers).await;
    response.headers_mut().insert(header::CONTENT_DISPOSITION,header::HeaderValue::from_static("attachment"));
    response
}

#[cfg(test)]
mod tests{
    use super::*;
    use crate::session_runtime::types::{SessionMessage,ProviderId};
    #[test]
    fn preview_requires_exact_durable_owner_and_message_after_restart(){
        let home=tempfile::tempdir().unwrap();
        let key=SessionKey::validated("work",ProviderId::Claude,"same").unwrap();
        let mut snap=SessionSnapshot::empty(key.clone());
        let id=save(home.path(),native_owner(&key,Some(&snap)),b"sample").unwrap();
        let row=SessionMessage{id:"message".into(),role:"assistant".into(),text:String::new(),thought:None,tool_calls:vec![],blocks:vec![],content_rev:0,turn_id:None,streaming:false,meta:json!({"attachments":[{"resourceId":id}]}),updated_at_ms:0};
        snap.messages.push(row);
        let mut bytes=Vec::new();authorized_file(home.path(),&snap,"message",&id).unwrap().read_to_end(&mut bytes).unwrap();assert_eq!(bytes,b"sample");
        assert!(authorized_file(home.path(),&snap,"other",&id).is_err());
        assert!(authorized_file(home.path(),&snap,"message","../../passwd").is_err());
        let mut foreign=snap.clone();foreign.key.profile="personal".into();assert!(authorized_file(home.path(),&foreign,"message",&id).is_err());
        foreign=snap.clone();foreign.key.provider=ProviderId::Codex;assert!(authorized_file(home.path(),&foreign,"message",&id).is_err());
        native_call(home.path(),Operation::Release{owner:native_owner(&key,Some(&snap))}).unwrap();
        assert!(authorized_file(home.path(),&snap,"message",&id).is_err());
    }
}
