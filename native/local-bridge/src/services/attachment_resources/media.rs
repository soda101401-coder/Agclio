//! A model-visible, single-file capability for an actual sent media attachment.
//! The existing native attachment transaction owns/retains it. No raw path or
//! self-declared session/profile at the shared MCP endpoint confers access.
use super::*;
use std::os::unix::fs::MetadataExt;
use base64::{Engine as _,engine::general_purpose::STANDARD};

const PREFIX: &str = "media-ref:";
#[derive(Clone,Debug,Serialize,Deserialize)]
#[serde(rename_all="camelCase")]
pub(crate) struct ScopedMediaFile {
    pub path: String,
    evidence: String,
    dev: u64,
    ino: u64,
    size: u64,
    mtime: i64,
    mtime_nsec: i64,
}
impl ScopedMediaFile {
    fn new(root:&Path,path:PathBuf,evidence:String)->Option<Self>{
        let file=super::super::fs_stream::open_regular(root,&path).ok()?;
        let meta=file.metadata().ok()?;
        (meta.len()>0).then_some(Self{path:path.to_str()?.to_owned(),evidence,dev:meta.dev(),ino:meta.ino(),size:meta.len(),mtime:meta.mtime(),mtime_nsec:meta.mtime_nsec()})
    }
    fn matches(&self,home:&Path,workspace:&Path)->bool{
        let path=Path::new(&self.path);
        let root=if self.evidence.starts_with("app-blob:"){
            let Some(name)=self.evidence.strip_prefix("app-blob:") else{return false};
            if !local_blob_exists(home,&self.evidence)||path!=home.join("chat_attachments/blobs").join(name){return false;}
            home
        }else if self.evidence.starts_with("external:"){
            workspace
        }else{return false;};
        let Ok(file)=super::super::fs_stream::open_regular(root,path) else{return false};
        let Ok(meta)=file.metadata() else{return false};
        meta.dev()==self.dev&&meta.ino()==self.ino&&meta.len()==self.size&&meta.mtime()==self.mtime&&meta.mtime_nsec()==self.mtime_nsec
    }
}
fn workspace_file(root:&Path,raw:&str)->Option<PathBuf>{
    let path=Path::new(raw);
    if !path.is_absolute()||path.components().any(|c|matches!(c,std::path::Component::ParentDir)){return None;}
    let rel=path.strip_prefix(root).ok().map(Path::to_path_buf)
        .or_else(||path.strip_prefix("/opt/agclio/projects").ok().map(Path::to_path_buf))
        .or_else(||root.canonicalize().ok().and_then(|canonical|path.strip_prefix(canonical).ok().map(Path::to_path_buf)))?;
    (!rel.as_os_str().is_empty()).then(||root.join(rel))
}
fn valid_token(s:&str)->bool{s.len()==64&&s.bytes().all(|b|b.is_ascii_digit()||matches!(b,b'a'..=b'f'))}
fn decode_key(key:&str,token:&str)->Option<ScopedMediaFile>{
    if !valid_token(token){return None;}
    let (id,source)=key.strip_prefix(PREFIX)?.split_once(':')?;
    (id==token).then(||serde_json::from_str(source).ok()).flatten()
}
fn prepare(home:&Path,workspace:&Path,attachments:&[SessionAttachment],params:&Value)->Vec<(String,ScopedMediaFile,String,String)>{
    attachments.iter().filter_map(|att|{
        let mime=att.mime_type.as_deref().unwrap_or("");
        if !mime.starts_with("audio/")&&!mime.starts_with("video/"){return None;}
        let source=workspace_file(workspace,&att.path).and_then(|path|ScopedMediaFile::new(workspace,path,format!("external:{}",att.path))).or_else(||{
            // The exact bytes already retained by Android, not an arbitrary host path.
            let bytes=STANDARD.decode(att.base64.as_deref()?).ok()?;
            let hash=hex::encode(Sha256::digest(&bytes));
            let key=params["hostResourceKeys"].as_array()?.iter().filter_map(Value::as_str).find(|k|{
                k.strip_prefix("app-blob:").is_some_and(|name|name.split('.').next()==Some(hash.as_str()))&&local_blob_exists(home,k)
            })?;
            let name=key.strip_prefix("app-blob:")?;
            ScopedMediaFile::new(home,home.join("chat_attachments/blobs").join(name),key.to_owned())
        })?;
        let mut bytes=[0;32];fs::File::open("/dev/urandom").ok()?.read_exact(&mut bytes).ok()?;
        let token=hex::encode(bytes);
        let key=format!("{PREFIX}{token}:{}",serde_json::to_string(&source).ok()?);
        Some((token,source,key,att.name.clone()))
    }).collect()
}
pub(crate) fn is_media_ref(key:&str)->bool{key.starts_with(PREFIX)}
pub(crate) fn is_local_owner(key:&SessionKey,snapshot:Option<&SessionSnapshot>)->bool{native_owner(key,snapshot).host=="local"}
pub(crate) fn prepare_prompt(home:&Path,workspace:&Path,attachments:&[SessionAttachment],params:&Value,input:&mut Value)->BTreeSet<String>{
    // Keep existing native content blocks; the reference is optional text metadata.
    if !input.is_string()&&!input.is_array()&&!input.get("text").is_some_and(Value::is_string){return BTreeSet::new();}
    let refs=prepare(home,workspace,attachments,params);
    if refs.is_empty(){return BTreeSet::new();}
    let mut body=String::from("For optional audio inspection of these supplied local media files, call media_listen with the corresponding fileRef and source startMs/endMs (up to 15000 ms). If you can consume the native attachment directly, no tool call is required.");
    for (token,source,_,name) in &refs{
        let name=if name.is_empty(){Path::new(&source.path).file_name().and_then(|n|n.to_str()).unwrap_or("media")}else{name.as_str()};
        body.push_str(&format!("\n{}: fileRef={token}",json!(name)));
    }
    let block=format!("<antigem-expansion command=\"\">\n{}\n</antigem-expansion>",body.replace("</antigem-expansion>","</antigem-expansion\u{2060}>"));
    if let Some(items)=input.as_array_mut(){items.push(json!({"type":"text","text":block}));}
    else if let Some(text)=input.as_str(){*input=json!(format!("{text}\n\n{block}"));}
    else if let Some(text)=input.get("text").and_then(Value::as_str){let next=format!("{text}\n\n{block}");input["text"]=json!(next);}
    refs.into_iter().map(|(_,_,key,_)|key).collect()
}
pub(crate) fn resolve(home:&Path,workspace:&Path,token:&str)->Option<ScopedMediaFile>{
    if !valid_token(token){return None;}
    let (_, _lock,index)=load_index(home).ok()?;
    // A pending native send may already be executing on the model side.
    // Legacy/imported resources and arbitrary claims cannot create a media grant.
    let mut found=None;
    for row in index.owners.iter().chain(index.pending.values()).filter(|row|row.owner.host=="local"){
        for key in &row.keys{
            if let Some(source)=decode_key(key,token){
                if !row.keys.contains(&source.evidence){continue;}
                if found.as_ref().is_some_and(|prior:&ScopedMediaFile|prior.path!=source.path||prior.ino!=source.ino){return None;}
                found=Some(source);
            }
        }
    }
    found.filter(|source|source.matches(home,workspace))
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn opaque_reference_is_exact_and_not_a_bare_path() {
        let root=std::env::temp_dir().join(format!("agclio-media-cap-test-{}",std::process::id()));
        let _=std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let file=root.join("voice.wav");std::fs::write(&file,b"RIFFtestWAVE").unwrap();
        let prepared=prepare(&root,&root,&[SessionAttachment{id:"a".into(),name:"voice.wav".into(),path:file.to_str().unwrap().into(),mime_type:Some("audio/wav".into()),..Default::default()}],&serde_json::Value::Null);
        assert_eq!(prepared.len(),1);
        let (token,source,key,_)=&prepared[0];
        assert_eq!(token.len(),64);assert_eq!(&source.path,file.to_str().unwrap());
        assert!(decode_key(key,token).is_some());
        assert!(decode_key(key,&"0".repeat(64)).is_none());
        assert!(decode_key(key,file.to_str().unwrap()).is_none());
        let second=root.join("second.wav");std::fs::write(&second,b"RIFFotherWAVE").unwrap();std::fs::rename(&second,&file).unwrap();
        assert!(!source.matches(&root,&root));
        std::fs::remove_dir_all(&root).unwrap();
    }
    #[test]
    fn only_the_minted_receipt_retains_the_exact_resource() {
        let root=std::env::temp_dir().join(format!("agclio-media-cap-owner-{}",std::process::id()));
        let _=std::fs::remove_dir_all(&root);fs::create_dir_all(&root).unwrap();
        let file=root.join("sound.wav");fs::write(&file,b"RIFFtestWAVE").unwrap();
        let att=SessionAttachment{id:"picked".into(),name:"sound.wav".into(),path:file.to_str().unwrap().into(),mime_type:Some("audio/wav".into()),..Default::default()};
        let refs=prepare(&root,&root,&[att],&Value::Null);
        let (token,source,receipt,_)=&refs[0];
        let (index_path,lock,mut index)=load_index(&root).unwrap();
        let local=Owner{host:"local".into(),profile:"default".into(),provider:"codex".into(),conversation_id:"one".into()};
        let other=Owner{conversation_id:"two".into(),..local.clone()};
        index.owners.push(Row{owner:other,keys:BTreeSet::from([source.evidence.clone()])});
        fs::write(&index_path,serde_json::to_vec(&index).unwrap()).unwrap();drop(lock);
        assert!(resolve(&root,&root,token).is_none());
        let (index_path,lock,mut index)=load_index(&root).unwrap();
        index.owners.push(Row{owner:local.clone(),keys:BTreeSet::from([source.evidence.clone(),receipt.clone()])});
        fs::write(&index_path,serde_json::to_vec(&index).unwrap()).unwrap();drop(lock);
        assert_eq!(resolve(&root,&root,token).unwrap().path,file.to_str().unwrap());
        let (index_path,lock,mut index)=load_index(&root).unwrap();
        index.owners.retain(|row|row.owner!=local);
        fs::write(&index_path,serde_json::to_vec(&index).unwrap()).unwrap();drop(lock);
        assert!(resolve(&root,&root,token).is_none());
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn nonmedia_or_unowned_reference_does_not_receive_capability() {
        let root=std::env::temp_dir().join(format!("agclio-media-cap-other-{}",std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let file=root.join("x.wav");std::fs::write(&file,b"x").unwrap();
        let mut att=SessionAttachment{id:"a".into(),path:file.to_str().unwrap().into(),mime_type:Some("text/plain".into()),..Default::default()};
        assert!(prepare(&root,&root,&[att.clone()],&serde_json::Value::Null).is_empty());
        att.mime_type=Some("audio/wav".into());att.path="/etc/passwd".into();
        assert!(prepare(&root,&root,&[att],&serde_json::Value::Null).is_empty());
        std::fs::remove_dir_all(&root).unwrap();
    }
}