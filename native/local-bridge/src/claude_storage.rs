//! Claude-specific native files. Preserve legacy provider metadata and native
//! CLAUDE.md/auto-memory; shared application memory is a different service.
use super::*;
#[path = "claude_models.rs"]
mod models;
use sha2::{Digest,Sha256};
use std::io::{Read,Write};
use std::os::unix::fs::OpenOptionsExt;

const LIMIT:u64=2*1024*1024;
fn root(path:&FsPath)->io::Result<PathBuf>{
    if !path.is_absolute(){return Err(invalid("Absolute native directory mapping required"));}
    let p=std::fs::canonicalize(path)?;
    if !p.is_dir(){return Err(invalid("Native directory missing"));}
    Ok(p)
}
pub(super) fn file_bytes(path:&FsPath)->io::Result<Option<Vec<u8>>>{
    let f=match std::fs::OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW|libc::O_NONBLOCK).open(path){
        Ok(f)=>f,Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(None),Err(e)=>return Err(e)
    };
    if !f.metadata()?.is_file(){return Err(invalid("Native data is not a regular file"));}
    let mut bytes=Vec::new();f.take(LIMIT+1).read_to_end(&mut bytes)?;
    if bytes.len() as u64>LIMIT{return Err(invalid("Native data exceeds limit"));}
    Ok(Some(bytes))
}
pub(super) fn revision(bytes:Option<&[u8]>)->String{
    bytes.map(|v|hex::encode(Sha256::digest(v))).unwrap_or_else(||"missing".into())
}
pub(super) fn write_revision(path:&FsPath,expected:&str,bytes:&[u8])->io::Result<String>{
    if bytes.len() as u64>LIMIT{return Err(invalid("Native data exceeds limit"));}
    if revision(file_bytes(path)?.as_deref())!=expected{return Err(invalid("Native file revision changed"));}
    let dir=path.parent().ok_or_else(||invalid("Native parent missing"))?;
    let temp=dir.join(format!(".agclio-native-{}-{}.tmp",std::process::id(),generation()));
    let mut f=std::fs::OpenOptions::new().create_new(true).write(true).mode(0o600).open(&temp)?;
    let result=(||{
        f.write_all(bytes)?;f.sync_all()?;drop(f);
        if revision(file_bytes(path)?.as_deref())!=expected{return Err(invalid("Native file changed during save"));}
        std::fs::rename(&temp,path)?;
        std::fs::File::open(dir)?.sync_all()?;
        Ok(revision(Some(bytes)))
    })();
    if result.is_err(){let _=std::fs::remove_file(&temp);}
    result
}
pub(super) fn catalog(dir:&FsPath)->io::Result<(Value,String)>{
    let bytes=file_bytes(&dir.join("agy_providers.json"))?;
    let mut value:Value=match &bytes{
        Some(b)=>serde_json::from_slice(b)?,
        None=>json!({"providers":[],"sessions":{}})
    };
    if !value.is_object(){return Err(invalid("Invalid legacy Claude provider catalog"));}
    if value["providers"].is_null(){value["providers"]=json!([]);}
    if value["sessions"].is_null(){value["sessions"]=json!({});}
    if !value["providers"].is_array()||!value["sessions"].is_object(){return Err(invalid("Invalid legacy Claude provider catalog"));}
    let mut ids=BTreeSet::new();
    for p in value["providers"].as_array().unwrap(){
        let id=p["id"].as_str().filter(|s|provider_id(s)).ok_or_else(||invalid("Invalid legacy provider identity"))?;
        if !ids.insert(id){return Err(invalid("Duplicate legacy provider identity"));}
    }
    Ok((value,revision(bytes.as_deref())))
}
fn provider_id(s:&str)->bool{
    !s.is_empty()&&s.len()<=40&&s.bytes().next().is_some_and(|b|b.is_ascii_lowercase()||b.is_ascii_digit())
        &&s.bytes().all(|b|b.is_ascii_lowercase()||b.is_ascii_digit()||b==b'-')
}
fn model_id(s:&str)->bool{
    !s.is_empty()&&s.len()<=512&&!s.starts_with('-')&&!s.chars().any(|c|c.is_whitespace()||c.is_control())
}
fn endpoint(s:&str)->io::Result<url::Url>{
    let u=url::Url::parse(s).map_err(|_|invalid("Invalid gateway URL"))?;
    // Plain HTTP only for local loopback: do not forward a stored key over a cleartext network.
    if u.host_str().is_none()||!u.username().is_empty()||u.password().is_some()||u.fragment().is_some()||u.query().is_some()
        || !(u.scheme()=="https"||(u.scheme()=="http"&&matches!(u.host_str(),Some("localhost"|"127.0.0.1"|"[::1]")))){
        return Err(invalid("Gateway requires HTTPS or loopback HTTP"));
    }
    Ok(u)
}
fn clean_string(v:&Value)->io::Result<&str>{
    v.as_str().filter(|s|!s.chars().any(char::is_control)).ok_or_else(||invalid("Invalid provider string"))
}
fn validate_provider(p:&Value)->io::Result<()>{
    if !p.is_object()||!p["id"].as_str().is_some_and(provider_id)||!p["name"].as_str().is_some_and(|s|!s.trim().is_empty()&&s.len()<=256){
        return Err(invalid("Invalid Claude provider"));
    }
    endpoint(clean_string(&p["base_url"])?)?;
    if let Some(u)=p["models_url"].as_str().filter(|s|!s.is_empty()){endpoint(u)?;}
    let key=clean_string(&p["api_key"])?;
    if key.trim().is_empty()||key.len()>16384{return Err(invalid("Provider credential required"));}
    if !matches!(p["auth_mode"].as_str().unwrap_or("bearer"),""|"bearer"|"x-api-key"){return Err(invalid("Invalid provider authentication mode"));}
    if let Some(models)=p.get("models").filter(|v|!v.is_null()){
        let models=models.as_array().ok_or_else(||invalid("Invalid provider model list"))?;
        let mut ids=BTreeSet::new();
        if models.len()>4096{return Err(invalid("Provider model list exceeds limit"));}
        for m in models {
            let id=m["id"].as_str().filter(|s|model_id(s)).ok_or_else(||invalid("Invalid provider model id"))?;
            if !ids.insert(id){return Err(invalid("Duplicate provider model"));}
        }
    }
    if let Some(headers)=p.get("headers").filter(|v|!v.is_null()){
        let headers=headers.as_object().ok_or_else(||invalid("Invalid provider headers"))?;
        for (k,v) in headers{
            if k.is_empty()||!k.bytes().all(|b|b.is_ascii_alphanumeric()||b==b'-')||matches!(k.to_ascii_lowercase().as_str(),"authorization"|"x-api-key"|"host"){
                return Err(invalid("Invalid or conflicting gateway header"));
            }
            clean_string(v)?;
        }
    }
    Ok(())
}
// Only a projection is returned to the app: header/extra_env values can be credentials too.
fn view(p:&Value)->Value{
    let mut v=Value::Object(["id","name","base_url","models_url","small_model","auth_mode","timeout_sec","thinking_budget","max_retries",
        "default_context","default_max_output","disable_betas","models_map","models"].iter()
        .filter_map(|k|p.get(*k).map(|v|((*k).to_owned(),v.clone()))).collect());
    v["api_key_hint"]=json!(if p["api_key"].as_str().is_some_and(|s|!s.is_empty()){"configured"}else{""});
    v["header_names"]=json!(p["headers"].as_object().map(|m|m.keys().collect::<Vec<_>>()).unwrap_or_default());
    v["extra_env_names"]=json!(p["extra_env"].as_object().map(|m|m.keys().collect::<Vec<_>>()).unwrap_or_default());
    v["openrouter"]=json!(p["base_url"].as_str().and_then(|s|url::Url::parse(s).ok()).is_some_and(|u|u.host_str()==Some("openrouter.ai")));
    if v["models"].is_null(){v["models"]=json!([]);}
    // Existing editor accepts maps; blank values mean retain a saved secret.
    for field in ["headers","extra_env"] {
        v[field]=Value::Object(p[field].as_object().map(|m|m.keys().map(|k|(k.clone(),json!(""))).collect()).unwrap_or_default());
    }
    v
}
#[derive(Deserialize)]
struct Location{config_dir:PathBuf}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Change{config_dir:PathBuf,expected_revision:String,id:String,provider:Option<Value>}
async fn provider_list(State(_):State<Host>,Json(req):Json<Location>)->Response{
    outcome(tokio::task::spawn_blocking(move||{
        let dir=root(&req.config_dir)?;
        let (v,rev)=catalog(&dir)?;
        let settings:Value=match file_bytes(&dir.join("settings.json"))? {
            Some(bytes)=>serde_json::from_slice(&bytes)?,
            None=>json!({})
        };
        let env=&settings["env"];
        let keys=env.as_object().map(|m|m.keys().filter(|k|k.starts_with("ANTHROPIC_")||k.starts_with("CLAUDE_CODE_")||k.as_str()=="API_TIMEOUT_MS").collect::<Vec<_>>()).unwrap_or_default();
        Ok(json!({"success":true,"providers":v["providers"].as_array().unwrap().iter().map(view).collect::<Vec<_>>(),"revision":rev,
            "settings_endpoint":env["ANTHROPIC_BASE_URL"].as_str().filter(|v|!v.trim().is_empty()),"settings_conflicts":keys}))
    }).await)
}
async fn provider_change(State(host):State<Host>,Json(req):Json<Change>)->Response{
    let result=tokio::spawn(async move{
        let _guard=host.sessions.lock().await;
        if *host.shutdown.borrow(){return Err(invalid("Bridge stopping"));}
        // Existing children keep their private launch overlay; edits apply on explicit restart/next bind.
        tokio::task::spawn_blocking(move||{
            if !provider_id(&req.id){return Err(invalid("Invalid provider id"));}
            let dir=root(&req.config_dir)?;
            let (mut v,rev)=catalog(&dir)?;
            if rev!=req.expected_revision{return Err(invalid("Provider revision changed"));}
            let referenced=v["sessions"].as_object().unwrap().values().any(|s|s.as_str().is_some_and(|s|s.starts_with(&format!("@{}/",req.id))));
            let providers=v["providers"].as_array_mut().unwrap();
            let index=providers.iter().position(|p|p["id"]==req.id);
            let result=if let Some(p)=req.provider {
                let patch=p.as_object().ok_or_else(||invalid("Provider object required"))?;
                let mut next=index.map(|i|providers[i].clone()).unwrap_or_else(||json!({}));
                for (k,val) in patch{
                    if k=="id"||k=="api_key_hint"||k=="header_names"||k=="extra_env_names"||k=="openrouter"{continue;}
                    if k=="api_key"&&(val.is_null()||val.as_str().is_some_and(|s|s.is_empty())){continue;}
                    if matches!(k.as_str(),"headers"|"extra_env") {
                        // Blank/omitted entries preserve the old secret; explicit
                        // nonempty replacement is supported. No implicit clearing.
                        let incoming=val.as_object().ok_or_else(||invalid("Invalid provider map"))?;
                        let mut retained=next[k.as_str()].as_object().cloned().unwrap_or_default();
                        for (name,value) in incoming {
                            if value.as_str().is_some_and(|s|!s.is_empty()){retained.insert(name.clone(),value.clone());}
                        }
                        next[k.as_str()]=Value::Object(retained);
                    } else {next[k.as_str()]=val.clone();}
                }
                next["id"]=json!(req.id);
                validate_provider(&next)?;
                let masked=view(&next);
                if let Some(i)=index{providers[i]=next;}else{providers.push(next);}
                masked
            }else{
                if referenced{return Err(invalid("Provider still referenced by saved sessions"));}
                let i=index.ok_or_else(||invalid("Unknown provider"))?;
                providers.remove(i);Value::Null
            };
            let mut bytes=serde_json::to_vec_pretty(&v)?;bytes.push(b'\n');
            let rev=write_revision(&dir.join("agy_providers.json"),&rev,&bytes)?;
            Ok(json!({"success":true,"provider":result,"revision":rev}))
        }).await.map_err(|_|invalid("Provider save stopped"))?
    }).await;
    outcome(result)
}
pub(super) fn session_model(dir:&FsPath,id:&str)->io::Result<String>{
    Ok(catalog(dir)?.0["sessions"][id].as_str().unwrap_or("").to_owned())
}
pub(super) fn set_session_model(dir:&FsPath,id:&str,model:&str)->io::Result<()>{
    let (mut v,rev)=catalog(dir)?;
    let sessions=v["sessions"].as_object_mut().ok_or_else(||invalid("Invalid provider associations"))?;
    if sessions.get(id).and_then(Value::as_str).unwrap_or("")==model{return Ok(());}
    if model.is_empty(){sessions.remove(id);}else{sessions.insert(id.into(),json!(model));}
    let mut bytes=serde_json::to_vec_pretty(&v)?;bytes.push(b'\n');
    write_revision(&dir.join("agy_providers.json"),&rev,&bytes)?;
    Ok(())
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct ProviderMapping{host_config:PathBuf,guest_config:PathBuf}
pub(super) struct ProviderOverlay{path:PathBuf,pub(super) guest:String}
impl Drop for ProviderOverlay{
    fn drop(&mut self){let _=std::fs::remove_file(&self.path);}
}
fn positive(p:&Value,key:&str)->Option<u64>{p[key].as_u64().filter(|v|*v>0)}
fn provider_env(p:&Value,model:&str)->io::Result<BTreeMap<String,String>>{
    validate_provider(p)?;
    if !model_id(model){return Err(invalid("Invalid custom Claude model"));}
    let mut env=BTreeMap::new();
    let small=p["small_model"].as_str().filter(|s|!s.is_empty()).unwrap_or(model);
    if !model_id(small){return Err(invalid("Invalid provider background model"));}
    for (k,v) in [
        ("ANTHROPIC_BASE_URL",p["base_url"].as_str().unwrap()),
        ("ANTHROPIC_MODEL",model),("ANTHROPIC_DEFAULT_SONNET_MODEL",model),("ANTHROPIC_DEFAULT_OPUS_MODEL",model),
        ("ANTHROPIC_DEFAULT_HAIKU_MODEL",small),("ANTHROPIC_SMALL_FAST_MODEL",small),("CLAUDE_CODE_SUBAGENT_MODEL",model),
        ("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC","1"),("CLAUDE_CODE_OAUTH_TOKEN",""),
        ("CLAUDE_CODE_USE_BEDROCK","0"),("CLAUDE_CODE_USE_VERTEX","0"),("CLAUDE_CODE_USE_FOUNDRY","0")
    ]{env.insert(k.into(),v.into());}
    let key=p["api_key"].as_str().unwrap();
    let x=p["auth_mode"]=="x-api-key";
    env.insert("ANTHROPIC_API_KEY".into(),if x{key}else{""}.into());
    env.insert("ANTHROPIC_AUTH_TOKEN".into(),if x{""}else{key}.into());
    let m=p["models"].as_array().and_then(|v|v.iter().find(|m|m["id"]==model)).unwrap_or(&Value::Null);
    for (field,default,key) in [("context_length","default_context","CLAUDE_CODE_AUTO_COMPACT_WINDOW"),("max_output_tokens","default_max_output","CLAUDE_CODE_MAX_OUTPUT_TOKENS")]{
        if let Some(n)=positive(m,field).or_else(||positive(p,default)){env.insert(key.into(),n.to_string());}
    }
    let retry=match p["max_retries"].as_i64().unwrap_or(0){n if n<0=>0,0=>3,n=>n.min(10)};
    env.insert("CLAUDE_CODE_MAX_RETRIES".into(),retry.to_string());
    if let Some(n)=positive(p,"timeout_sec"){env.insert("API_TIMEOUT_MS".into(),n.saturating_mul(1000).to_string());}
    if p["disable_betas"]==true{env.insert("CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS".into(),"1".into());}
    if let Some(headers)=p["headers"].as_object(){
        let lines=headers.iter().map(|(k,v)|format!("{k}: {}",v.as_str().unwrap_or(""))).collect::<Vec<_>>();
        env.insert("ANTHROPIC_CUSTOM_HEADERS".into(),lines.join("\n"));
    }else{env.insert("ANTHROPIC_CUSTOM_HEADERS".into(),String::new());}
    // Arbitrary legacy extra_env is preserved but not applied until reviewed:
    // it can redirect the credential, preload executable code, or disable policies.
    if p["extra_env"].as_object().is_some_and(|m|!m.is_empty()){
        return Err(invalid("Legacy provider extra_env requires compatibility review"));
    }
    Ok(env)
}
impl ProviderMapping{
    pub(super) fn host_config_path(&self)->&FsPath{&self.host_config}
    pub(super) fn prepare(&self,model_ref:&str,id:&str,disable_sandbox:bool)->io::Result<(String,ProviderOverlay,BTreeMap<String,String>)>{
        if !valid_session(id)||!self.guest_config.is_absolute()||self.guest_config.components().any(|c|matches!(c,std::path::Component::ParentDir)){
            return Err(invalid("Invalid Claude provider mapping"));
        }
        let (provider,model)=model_ref.strip_prefix('@').and_then(|s|s.split_once('/')).ok_or_else(||invalid("Invalid provider model reference"))?;
        let dir=root(&self.host_config)?;
        let (mut catalog,rev)=catalog(&dir)?;
        let p=catalog["providers"].as_array().unwrap().iter().find(|p|p["id"]==provider).ok_or_else(||invalid("Unknown custom provider"))?;
        let env=provider_env(p,model)?;
        // Persist the native model reference in the existing catalog before launch.
        if catalog["sessions"][id]!=model_ref {
            catalog["sessions"][id]=json!(model_ref);
            let mut bytes=serde_json::to_vec_pretty(&catalog)?;bytes.push(b'\n');
            write_revision(&dir.join("agy_providers.json"),&rev,&bytes)?;
        }
        let name=format!(".agclio-provider-{id}-{}.json",generation());
        let path=dir.join(&name);
        let guest=self.guest_config.join(&name).to_str().ok_or_else(||invalid("Invalid guest provider path"))?.to_owned();
        let mut f=std::fs::OpenOptions::new().create_new(true).write(true).mode(0o600).open(&path)?;
        let overlay=ProviderOverlay{path,guest};
        let mut settings=json!({"env":&env});
        if disable_sandbox { settings["sandbox"]=json!({"enabled":false}); }
        serde_json::to_writer(&mut f,&settings)?;
        f.sync_all()?;
        Ok((model.into(),overlay,env))
    }
}

// Native instruction files are not copied into the shared memory database.
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Memory{directory:PathBuf,scope:String,expected_revision:Option<String>,content:Option<String>}
fn memory(req:Memory)->io::Result<Value>{
    if !matches!(req.scope.as_str(),"user"|"project"|"project-local"){return Err(invalid("Unknown Claude memory scope"));}
    let dir=root(&req.directory)?;
    let name=if req.scope=="project-local"{"CLAUDE.local.md"}else{"CLAUDE.md"};
    let path=dir.join(name);
    let bytes=file_bytes(&path)?;
    let rev=revision(bytes.as_deref());
    if let Some(content)=req.content{
        let expected=req.expected_revision.as_deref().ok_or_else(||invalid("Native memory revision required"))?;
        let next=write_revision(&path,expected,content.as_bytes())?;
        return Ok(json!({"success":true,"path":path,"revision":next}));
    }
    let exists=bytes.is_some();
    let content=String::from_utf8(bytes.unwrap_or_default()).map_err(|_|invalid("Native memory is not UTF-8"))?;
    Ok(json!({"success":true,"path":path,"exists":exists,"content":content,"project_dir":dir,"revision":rev}))
}
async fn memory_route(State(host):State<Host>,Json(req):Json<Memory>)->Response{
    outcome(tokio::spawn(async move{
        let _guard=host.sessions.lock().await;
        if *host.shutdown.borrow(){return Err(invalid("Bridge stopping"));}
        tokio::task::spawn_blocking(move||memory(req)).await.map_err(|_|invalid("Native memory operation stopped"))?
    }).await)
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct AutoMemory{directory:Option<PathBuf>,mapping:Option<AutoScope>}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct AutoDelete{directory:PathBuf,name:String,expected_revision:String,mapping:Option<AutoScope>}
async fn auto_memory(State(_):State<Host>,Json(req):Json<AutoMemory>)->Response{
    outcome(tokio::task::spawn_blocking(move||{
        let directory=match (req.directory,req.mapping){
            (None,Some(mapping))=>mapping.resolve()?,
            (Some(directory),None)=>directory,
            _=>return Err(invalid("Native auto-memory requires one directory mapping")),
        };
        let dir=match root(&directory){Ok(dir)=>dir,Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(json!({"success":true,"dir":directory,"files":[]})),Err(e)=>return Err(e)};
        let mut files=Vec::new();let mut count=0usize;let mut total=0usize;
        for entry in std::fs::read_dir(&dir)?{
            let entry=entry?;count+=1;
            if count>1024{return Err(invalid("Native memory directory exceeds limit"));}
            if !entry.file_type()?.is_file(){continue;}
            let name=entry.file_name().into_string().map_err(|_|invalid("Invalid memory filename"))?;
            if name.starts_with('.')||!name.ends_with(".md"){continue;}
            let mut f=std::fs::OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW|libc::O_NONBLOCK).open(entry.path())?;
            let meta=f.metadata()?;
            if !meta.is_file(){continue;}
            let mut bytes=Vec::new();(&mut f).take(64*1024).read_to_end(&mut bytes)?;
            total+=bytes.len();if total>4*1024*1024{return Err(invalid("Native memory preview exceeds limit"));}
            let modified=meta.modified()?.duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() as u64;
            files.push(json!({"name":name,"size":meta.len(),"modified":modified,"content":String::from_utf8_lossy(&bytes),
                "truncated":meta.len()>bytes.len() as u64,"revision":if meta.len()<=bytes.len() as u64{Some(revision(Some(&bytes)))}else{None}}));
        }
        files.sort_by(|a,b|b["modified"].as_u64().cmp(&a["modified"].as_u64()));
        Ok(json!({"success":true,"dir":dir,"files":files}))
    }).await)
}
async fn auto_delete(State(host):State<Host>,Json(req):Json<AutoDelete>)->Response{
    outcome(tokio::spawn(async move{
        let guard=host.sessions.lock().await;
        if *host.shutdown.borrow()||guard.values().any(|i|!*i.reaped.borrow()){return Err(invalid("Stop active Rust Claude sessions before deleting memory"));}
        tokio::task::spawn_blocking(move||{
            if req.name.is_empty()||req.name.starts_with('.')||!req.name.ends_with(".md")||req.name.contains('/')||req.name.contains('\\')||req.name.contains('\0'){
                return Err(invalid("Invalid native memory filename"));
            }
            if let Some(mapping)=req.mapping {if mapping.resolve()?!=req.directory{return Err(invalid("Native memory directory changed; refresh"));}}
            let dir=root(&req.directory)?;
            let path=dir.join(&req.name);
            let bytes=file_bytes(&path)?.ok_or_else(||invalid("Native memory missing"))?;
            if revision(Some(&bytes))!=req.expected_revision{return Err(invalid("Native memory changed; refresh"));}
            std::fs::remove_file(&path)?;
            std::fs::File::open(&dir)?.sync_all()?;
            Ok(json!({"success":true}))
        }).await.map_err(|_|invalid("Native memory deletion stopped"))?
    }).await)
}
fn outcome(v:Result<io::Result<Value>,tokio::task::JoinError>)->Response{
    match v{Ok(Ok(v))=>response(StatusCode::OK,v),_=>fail(StatusCode::CONFLICT,"Claude native data operation failed; check mapping, revision or configuration")}
}
// Android attests actual host↔guest directories; Rust alone chooses the
// Claude-native repository identity, encoding and memory directory.
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct AutoScope {
    config_dir:PathBuf,
    workspace:PathBuf,
    mapped_ancestors:BTreeMap<PathBuf,String>,
    managed_config_dir:String,
    configured_dir:Option<String>,
    project_dir_override:Option<String>,
}
impl AutoScope {
    fn resolve(self)->io::Result<PathBuf>{
        if self.configured_dir.as_deref().is_some_and(|v|!v.trim().is_empty()&&v!=self.managed_config_dir){
            return Err(invalid("Custom Claude configuration mapping requires native discovery"));
        }
        auto_directory(&self.config_dir,&self.workspace,self.project_dir_override.as_deref(),
            |path|self.mapped_ancestors.get(path).cloned())
    }
}
fn auto_directory(config_dir:&FsPath,dir:&FsPath,project_dir_override:Option<&str>,
    mapped:impl Fn(&FsPath)->Option<String>)->io::Result<PathBuf>{
    let config_dir=root(config_dir)?;
    if root(dir)?!=dir{return Err(invalid("Invalid Claude workspace mapping"));}
    let mut project=dir;
    let mut identity=mapped(dir).ok_or_else(||invalid("Claude workspace is outside the mapped runtime"))?;
    for candidate in dir.ancestors(){
        let Some(mapping)=mapped(candidate) else{break;};
        if candidate.join(".git").exists(){
            if !candidate.join(".git").is_dir(){return Err(invalid("Git worktree needs native Claude memory discovery"));}
            project=candidate;identity=mapping;break;
        }
    }
    if project_dir_override.is_some_and(|v|!v.trim().is_empty()){
        return Err(invalid("Custom Claude project mapping requires native memory discovery"));
    }
    for path in [config_dir.join("settings.json"),project.join(".claude/settings.json"),
        project.join(".claude/settings.local.json"),dir.join(".claude/settings.json"),dir.join(".claude/settings.local.json")]{
        if let Some(bytes)=file_bytes(&path)?{
            let settings:Value=serde_json::from_slice(&bytes)?;
            if settings.get("autoMemoryDirectory").is_some(){return Err(invalid("Custom Claude memory directory requires native discovery"));}
        }
    }
    if !identity.starts_with('/') {return Err(invalid("Invalid Claude project identity"));}
    let encoded:String=identity.chars().map(|c|if c.is_ascii_alphanumeric(){c}else{'-'}).collect();
    if encoded.len()>200{return Err(invalid("Long Claude project path needs native memory discovery"));}
    let directory=config_dir.join("projects").join(encoded).join("memory");
    // As with the old local and remote paths, don't let a symlink replace the
    // chosen native memory directory or an existing ancestor.
    for part in directory.ancestors().take_while(|p|*p!=config_dir.as_path()){
        match std::fs::symlink_metadata(part){
            Ok(m) if m.is_dir() && part.canonicalize()?==part=>{},
            Ok(_)=>return Err(invalid("Invalid native memory directory mapping")),
            Err(e) if e.kind()==io::ErrorKind::NotFound=>{},
            Err(e)=>return Err(e),
        }
    }
    Ok(directory)
}
fn remote_auto_directory(config:&super::remote::Config,cwd:Option<&FsPath>)->io::Result<PathBuf>{
    let dir=config.directory(cwd)?;
    auto_directory(&config.config_dir,&dir,config.env.get("CLAUDE_CODE_PROJECT_DIR_NAME").map(String::as_str),
        |path|path.to_str().map(str::to_owned))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RemoteStorage { cwd:Option<PathBuf>, args:Value }
async fn remote_storage(State(host):State<Host>,
    axum::Extension(config):axum::Extension<super::remote::Config>,
    Path(operation):Path<String>,Json(req):Json<RemoteStorage>)->Response{
    let args=req.args;
    if !args.is_object(){return fail(StatusCode::BAD_REQUEST,"Invalid Claude storage arguments");}
    let text=|key:&str|args[key].as_str().map(str::to_owned);
    match operation.as_str(){
        "providers"=>provider_list(State(host),Json(Location{config_dir:config.config_dir})).await,
        "save-provider"|"delete-provider"=>{
            let Some(expected_revision)=text("expected_revision") else{return fail(StatusCode::BAD_REQUEST,"Provider revision required");};
            let Some(id)=text("id") else{return fail(StatusCode::BAD_REQUEST,"Provider id required");};
            let provider=if operation=="save-provider"{Some(args["provider"].clone())}else{None};
            provider_change(State(host),Json(Change{config_dir:config.config_dir,expected_revision,id,provider})).await
        }
        "memory"|"save-memory"=>{
            let Some(scope)=text("scope") else{return fail(StatusCode::BAD_REQUEST,"Memory scope required");};
            let directory=if scope=="user"{config.config_dir}else{
                match config.directory(req.cwd.as_deref()){Ok(p)=>p,Err(_)=>return fail(StatusCode::BAD_REQUEST,"Invalid Claude workspace")}
            };
            let content=if operation=="save-memory"{
                match text("content"){Some(v)=>Some(v),None=>return fail(StatusCode::BAD_REQUEST,"Memory content required")}
            }else{None};
            memory_route(State(host),Json(Memory{directory,scope,expected_revision:text("expected_revision"),content})).await
        }
        "auto-memory"|"delete-auto-memory"=>{
            let directory=match remote_auto_directory(&config,req.cwd.as_deref()){
                Ok(dir)=>dir,Err(e)=>return fail(StatusCode::CONFLICT,&e.to_string()),
            };
            if operation=="auto-memory"{auto_memory(State(host),Json(AutoMemory{directory:Some(directory),mapping:None})).await}
            else{
                let (Some(name),Some(expected_revision))=(text("name"),text("expected_revision")) else{
                    return fail(StatusCode::BAD_REQUEST,"Memory file revision required");
                };
                auto_delete(State(host),Json(AutoDelete{directory,name,expected_revision,mapping:None})).await
            }
        }
        _=>fail(StatusCode::NOT_FOUND,"Unsupported Claude storage operation"),
    }
}
pub(super) fn remote_routes(config:super::remote::Config)->Router<Host>{
    Router::new()
        .route("/api/claude/manage/storage/{operation}",post(remote_storage))
        .merge(models::remote_routes())
        .layer(axum::Extension(config))
        .layer(DefaultBodyLimit::max(3*1024*1024))
}
pub(super) fn routes()->Router<Host>{
    Router::new()
        .route("/api/local/claude/storage/providers/list",post(provider_list))
        .route("/api/local/claude/storage/providers/change",post(provider_change))
        .merge(models::routes())
        .route("/api/local/claude/storage/memory",post(memory_route))
        .route("/api/local/claude/storage/auto-memory",post(auto_memory))
        .route("/api/local/claude/storage/auto-memory/delete",post(auto_delete))
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn auto_memory_mapping_uses_guest_project_identity_and_rejects_ambiguous_paths(){
        let tmp=tempfile::tempdir().unwrap();let base=tmp.path().canonicalize().unwrap();
        let config=base.join("config");let repo=base.join("project");let cwd=repo.join("nested");
        std::fs::create_dir_all(&config).unwrap();std::fs::create_dir_all(repo.join(".git")).unwrap();std::fs::create_dir_all(&cwd).unwrap();
        let mapped=|path:&FsPath| if path==cwd {Some("/guest/workspace/nested".into())}
            else if path==repo {Some("/guest/workspace".into())}else{None};
        let local=auto_directory(&config,&cwd,None,mapped).unwrap();
        assert_eq!(local,config.join("projects/-guest-workspace/memory"));
        let remote=auto_directory(&config,&cwd,None,|path|path.to_str().map(str::to_owned)).unwrap();
        assert_ne!(local,remote);
        std::fs::create_dir_all(repo.join(".claude")).unwrap();
        std::fs::write(repo.join(".claude/settings.json"),br#"{"autoMemoryDirectory":"/custom"}"#).unwrap();
        assert!(auto_directory(&config,&cwd,None,mapped).is_err());
        std::fs::remove_file(repo.join(".claude/settings.json")).unwrap();
        assert!(auto_directory(&config,&cwd,Some("custom"),mapped).is_err());
        std::fs::remove_dir(repo.join(".git")).unwrap();std::fs::write(repo.join(".git"),"gitdir: other").unwrap();
        assert!(auto_directory(&config,&cwd,None,mapped).is_err());
        std::fs::remove_file(repo.join(".git")).unwrap();
        assert!(auto_directory(&config,&cwd,None,|_|None).is_err());
    }

    #[test]
    fn provider_secrets_stay_out_of_catalog_projection(){
        let p=json!({"id":"x","name":"X","base_url":"https://example.org","api_key":"secret","headers":{"X-Key":"private"},"models":[]});
        let s=view(&p).to_string();
        assert!(!s.contains("secret"));assert!(!s.contains("private"));
        assert_eq!(provider_env(&p,"x/model").unwrap()["ANTHROPIC_AUTH_TOKEN"],"secret");
        assert!(endpoint("http://example.org").is_err());
    }
}
