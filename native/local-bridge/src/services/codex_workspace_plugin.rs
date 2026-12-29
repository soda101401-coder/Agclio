//! Codex's real project-local marketplace and trusted project config.
//! Native discovery/installation remains the provider's responsibility.
use super::{author_lock, archive, authoring::{fd_path, mapped_workspace, open_child, relative_open}};
use super::*;
use sha2::{Digest,Sha256};
use std::{ffi::OsStr, fs::File, io::Write, os::unix::fs::PermissionsExt, sync::atomic::{AtomicU64,Ordering}};
use toml_edit::{DocumentMut,Item,Table,value};

const CONFIG_LIMIT:u64=1024*1024;
const SOURCE_LIMIT:u64=128*1024*1024;

#[derive(Clone,Debug,PartialEq,Eq)]
struct Snapshot { identity:(u64,u64), mode:u32, bytes:Vec<u8> }

fn snapshot(dir:&File,name:&str)->io::Result<Option<Snapshot>> {
    let mut file=match open_child(dir,OsStr::new(name),false,false){
        Ok(file)=>file,Err(e) if e.kind()==io::ErrorKind::NotFound=>return Ok(None),Err(e)=>return Err(e),
    };
    let meta=file.metadata()?;
    if !meta.is_file()||meta.nlink()!=1||meta.len()>CONFIG_LIMIT{return Err(invalid("Unsafe project configuration file"))}
    let mut bytes=Vec::new();
    (&mut file).take(CONFIG_LIMIT+1).read_to_end(&mut bytes)?;
    if bytes.len() as u64!=meta.len(){return Err(invalid("Project configuration changed while reading"))}
    Ok(Some(Snapshot{identity:(meta.dev(),meta.ino()),mode:meta.mode()&0o777,bytes}))
}

struct Temporary { path:PathBuf, preserve:bool, identity:(u64,u64) }
impl Drop for Temporary {
    fn drop(&mut self){
        if !self.preserve && fs::symlink_metadata(&self.path).is_ok_and(|m|m.is_file()&&(m.dev(),m.ino())==self.identity){
            let _=fs::remove_file(&self.path);
        }
    }
}

/// Compare the exact original snapshot before publication and, on exchange,
/// the displaced file afterward. Never delete a concurrent writer's version.
fn compare_write(dir:&File,name:&str,before:Option<&Snapshot>,bytes:&[u8])->io::Result<()> {
    if bytes.len() as u64>CONFIG_LIMIT{return Err(invalid("Project configuration exceeds limit"))}
    if snapshot(dir,name)?.as_ref()!=before{return Err(invalid("Project configuration changed; inspect before retrying"))}
    if before.is_some_and(|old|old.bytes==bytes){return Ok(())}
    static SEQ:AtomicU64=AtomicU64::new(1);
    let temp_name=format!(".agclio-extension-{}-{}.tmp",std::process::id(),SEQ.fetch_add(1,Ordering::Relaxed));
    let root=fd_path(dir);let path=root.join(&temp_name);let target=root.join(name);
    let file=OpenOptions::new().write(true).create_new(true).mode(before.map_or(0o600,|old|old.mode))
        .custom_flags(libc::O_NOFOLLOW).open(&path)?;
    let created=file.metadata()?;
    let mut guard=Temporary{path:path.clone(),preserve:false,identity:(created.dev(),created.ino())};
    if let Some(old)=before{file.set_permissions(fs::Permissions::from_mode(old.mode))?;}
    (&file).write_all(bytes)?;file.sync_all()?;
    let own=snapshot(dir,&temp_name)?.ok_or_else(||invalid("Project stage disappeared"))?;
    if own.identity!=guard.identity || snapshot(dir,&temp_name)?.as_ref()!=Some(&own) ||
        snapshot(dir,name)?.as_ref()!=before{return Err(invalid("Project configuration changed; inspect before retrying"))}
    archive::publish(&path,&target,before.is_some())?;
    if before.is_some(){
        // The temporary name now owns the displaced original. Retain it on
        // *every* uncertain read/restore, including a concurrent replacement.
        guard.preserve=true;
        if snapshot(dir,&temp_name)?.as_ref()!=before {
            if snapshot(dir,name)?.as_ref()==Some(&own){
                archive::publish(&path,&target,true)?;
                guard.preserve=false;dir.sync_all()?;
            }
            return Err(invalid("Concurrent project configuration write; original backup retained if restore unconfirmed"));
        }
        // Do not erase the displaced original if another process replaced
        // the just-published target or its stage before readback.
        if snapshot(dir,name)?.as_ref()!=Some(&own){
            return Err(invalid("Project configuration outcome unconfirmed; original backup retained"))
        }
        dir.sync_all()?;
        guard.identity=before.expect("exchange requires original").identity;
        guard.preserve=false;
    }else if snapshot(dir,name)?.as_ref()!=Some(&own){
        return Err(invalid("Project configuration outcome unconfirmed; inspect before retrying"))
    }
    dir.sync_all()?;
    Ok(())
}

fn valid_segment(name:&str,plugin:bool)->bool {
    !name.is_empty()&&name.len()<=128&&(!plugin||(!name.starts_with('.')&&!name.ends_with('.')&&!name.contains(".."))) &&
        name.chars().all(|c|c.is_ascii_alphanumeric()||matches!(c,'_'|'-')||(plugin&&c=='.'))
}

fn normalized_path(path:&str)->io::Result<String>{
    let p=Path::new(path);
    let mut parts=Vec::new();
    for c in p.components(){let Component::Normal(part)=c else{return Err(invalid("Use a relative plugin source inside this workspace"))};
        parts.push(part.to_str().ok_or_else(||invalid("Plugin path is not UTF-8"))?);
    }
    if parts.is_empty()||path.len()>2048{return Err(invalid("Invalid plugin source path"))}Ok(parts.join("/"))
}

fn digest_tree(dir:&File,prefix:&str,digest:&mut Sha256,budget:&mut u64,entries:&mut usize,depth:usize)->io::Result<()> {
    if depth>32{return Err(invalid("Plugin source nesting exceeds limit"))}
    let mut names=fs::read_dir(fd_path(dir))?.map(|e|e.map(|e|e.file_name())).collect::<io::Result<Vec<_>>>()?;
    names.sort();
    for name in names {
        *entries+=1;if *entries>10000{return Err(invalid("Plugin source has too many files"))}
        let name_text=name.to_str().ok_or_else(||invalid("Plugin source path is not UTF-8"))?;
        let path=format!("{prefix}/{name_text}");
        let mut file=open_child(dir,&name,false,false)?;
        let meta=file.metadata()?;
        digest.update(path.len().to_le_bytes());digest.update(path.as_bytes());
        if meta.is_dir(){digest.update(b"D");digest_tree(&file,&path,digest,budget,entries,depth+1)?;}
        else {
            digest.update(b"F");digest.update(meta.len().to_le_bytes());
            if meta.len()>*budget{return Err(invalid("Plugin source exceeds inspection budget"))}
            let mut remaining=meta.len();let mut chunk=[0u8;8192];
            while remaining>0{
                let limit=chunk.len().min(remaining as usize);
                let n=file.read(&mut chunk[..limit])?;if n==0{return Err(invalid("Plugin source changed while inspecting"))}
                digest.update(&chunk[..n]);remaining-=n as u64;
            }
            if file.read(&mut chunk[..1])?!=0{return Err(invalid("Plugin source changed while inspecting"))}
            *budget-=meta.len();
        }
    }
    Ok(())
}

fn source_info(workspace:&File,path:&str)->io::Result<(String,Option<String>,String)>{
    let dir=relative_open(workspace,Path::new(path))?;
    if !dir.metadata()?.is_dir(){return Err(invalid("Plugin source must be a directory"))}
    let manifest_dir=open_child(&dir,OsStr::new(".codex-plugin"),true,false)?;
    let manifest=snapshot(&manifest_dir,"plugin.json")?.ok_or_else(||invalid("Missing native .codex-plugin/plugin.json"))?;
    let value:Value=serde_json::from_slice(&manifest.bytes).map_err(io::Error::other)?;
    let name=value["name"].as_str().filter(|name|valid_segment(name,true)).ok_or_else(||invalid("Invalid native plugin manifest name"))?.to_owned();
    let version=value["version"].as_str().filter(|s|!s.is_empty()&&s.len()<=256).map(str::to_owned);
    let mut digest=Sha256::new();let mut budget=SOURCE_LIMIT;let mut entries=0;
    digest_tree(&dir,"",&mut digest,&mut budget,&mut entries,0)?;
    Ok((name,version,hex::encode(digest.finalize())))
}

fn entry_path(entry:&Value)->Option<String>{
    let source=&entry["source"];
    let path=if let Some(path)=source.as_str(){path}else{
        if source["source"]!="local"{return None} source["path"].as_str()?
    };
    normalized_path(path.strip_prefix("./").unwrap_or(path)).ok()
}

fn merge_marketplace(before:Option<&Snapshot>,cwd:&str,name:&str,source:&str)->io::Result<(String,Vec<u8>)>{
    let mut value=match before{
        Some(old)=>serde_json::from_slice::<Value>(&old.bytes).map_err(io::Error::other)?,
        None=>json!({"name":format!("agclio-project-{}",hex::encode(&Sha256::digest(cwd.as_bytes())[..12])),"plugins":[]}),
    };
    let market=value["name"].as_str().filter(|name|valid_segment(name,false)).ok_or_else(||invalid("Invalid existing marketplace identity"))?.to_owned();
    let plugins=value["plugins"].as_array_mut().ok_or_else(||invalid("Invalid existing marketplace plugin array"))?;
    let matches:Vec<_>=plugins.iter().filter(|plugin|plugin["name"].as_str()==Some(name)).collect();
    match matches.as_slice(){
        []=>plugins.push(json!({"name":name,"source":{"source":"local","path":format!("./{source}")}})),
        [plugin] if entry_path(plugin).as_deref()==Some(source)=>return Ok((market,before.ok_or_else(||invalid("Invalid marketplace"))?.bytes.clone())),
        _=>return Err(invalid("Existing native plugin identity refers to another source; original marketplace unchanged")),
    }
    let mut bytes=serde_json::to_vec_pretty(&value).map_err(io::Error::other)?;bytes.push(b'\n');Ok((market,bytes))
}

fn merge_project_config(before:Option<&Snapshot>,plugin_id:&str)->io::Result<Vec<u8>>{
    let raw=before.map(|old|std::str::from_utf8(&old.bytes).map_err(io::Error::other)).transpose()?.unwrap_or("");
    let mut doc=raw.parse::<DocumentMut>().map_err(io::Error::other)?;
    if doc.get("plugins").is_none(){doc.insert("plugins",Item::Table(Table::new()));}
    let plugins=doc.get_mut("plugins").and_then(Item::as_table_like_mut).ok_or_else(||invalid("Existing project plugin configuration is not a table"))?;
    if plugins.get(plugin_id).is_none(){plugins.insert(plugin_id,Item::Table(Table::new()));}
    let plugin=plugins.get_mut(plugin_id).and_then(Item::as_table_like_mut).ok_or_else(||invalid("Existing plugin configuration is not a table"))?;
    if plugin.get("enabled").and_then(Item::as_bool)==Some(true){return Ok(raw.as_bytes().to_vec())}
    if let Some(existing)=plugin.get_mut("enabled") {
        let old=existing.as_value().filter(|v|v.as_bool().is_some()).ok_or_else(||invalid("Existing enabled flag is not boolean"))?;
        let mut replacement=toml_edit::Value::from(true);
        *replacement.decor_mut()=old.decor().clone();
        *existing=Item::Value(replacement);
    }else{plugin.insert("enabled",value(true));}
    Ok(doc.to_string().into_bytes())
}

#[derive(Debug)]
pub(crate) struct WorkspacePlugin {
    pub(crate) cwd:String,pub(crate) name:String,pub(crate) id:String,
    pub(crate) marketplace_path:String,pub(crate) source_path:String,pub(crate) version:Option<String>,
    pub(crate) source_version:String,
    workspace_identity:(u64,u64),marketplace_digest:String,marketplace_before:Option<Snapshot>,marketplace_bytes:Vec<u8>,
}
impl WorkspacePlugin{
    pub(crate) fn receipt(&self)->Value{json!({"id":self.id,"name":self.name,"sourcePath":self.source_path,
        "marketplacePath":self.marketplace_path,"version":self.version,"sourceVersion":self.source_version})}
}

fn market_dir(workspace:&File)->io::Result<File>{
    let agents=open_child(workspace,OsStr::new(".agents"),true,true)?;
    open_child(&agents,OsStr::new("plugins"),true,true)
}

pub(crate) fn stage_workspace_plugin(projects:&Path,cwd:&str,source_path:&str,still_current:impl Fn()->bool)->io::Result<WorkspacePlugin>{
    let _lock=author_lock().lock().map_err(|_|invalid("Extension catalog unavailable"))?;
    let workspace=mapped_workspace(projects,cwd)?;
    let source_path=normalized_path(source_path)?;
    let (name,version,source_version)=source_info(&workspace,&source_path)?;
    let meta=workspace.metadata()?;
    if !still_current(){return Err(invalid("Native workspace or turn changed"))}
    // Ensure native config/read can observe this exact project layer; no
    // config value or trust level is written until its real trust receipt.
    let _=open_child(&workspace,OsStr::new(".codex"),true,true)?;
    let market=market_dir(&workspace)?;
    let before=snapshot(&market,"marketplace.json")?;
    let (market_name,bytes)=merge_marketplace(before.as_ref(),cwd,&name,&source_path)?;
    if !still_current(){return Err(invalid("Native workspace or turn changed"))}
    Ok(WorkspacePlugin{cwd:cwd.into(),id:format!("{name}@{market_name}"),name,version,source_version,
        marketplace_path:Path::new(cwd).join(".agents/plugins/marketplace.json").to_string_lossy().into_owned(),
        source_path,workspace_identity:(meta.dev(),meta.ino()),marketplace_digest:hex::encode(Sha256::digest(&bytes)),marketplace_before:before,marketplace_bytes:bytes})
}

/// Publish only after the actual native trusted project layer and other
/// configuration scopes have been inspected. A source plan alone is inert.
pub(crate) fn publish_workspace_marketplace(projects:&Path,plan:&WorkspacePlugin,trusted:bool,still_current:impl Fn()->bool)->io::Result<()>{
    if !trusted{return Err(invalid("Native project trust has not been confirmed; source remains staged"))}
    let _lock=author_lock().lock().map_err(|_|invalid("Extension catalog unavailable"))?;
    let workspace=mapped_workspace(projects,&plan.cwd)?;
    let meta=workspace.metadata()?;
    if (meta.dev(),meta.ino())!=plan.workspace_identity || !still_current(){return Err(invalid("Native workspace changed"))}
    let (name,version,digest)=source_info(&workspace,&plan.source_path)?;
    if name!=plan.name||version!=plan.version||digest!=plan.source_version{return Err(invalid("Plugin source changed; inspect before registering"))}
    let market=market_dir(&workspace)?;
    if !still_current(){return Err(invalid("Native workspace or turn changed"))}
    compare_write(&market,"marketplace.json",plan.marketplace_before.as_ref(),&plan.marketplace_bytes)
}

pub(crate) fn workspace_plugin_source_current(projects:&Path,plan:&WorkspacePlugin)->io::Result<bool>{
    let _lock=author_lock().lock().map_err(|_|invalid("Extension catalog unavailable"))?;
    let workspace=mapped_workspace(projects,&plan.cwd)?;
    let meta=workspace.metadata()?;
    if (meta.dev(),meta.ino())!=plan.workspace_identity{return Ok(false)}
    let (name,version,digest)=source_info(&workspace,&plan.source_path)?;
    if name!=plan.name||version!=plan.version||digest!=plan.source_version{return Ok(false)}
    let agents=open_child(&workspace,OsStr::new(".agents"),true,false)?;
    let market=open_child(&agents,OsStr::new("plugins"),true,false)?;
    let manifest=match snapshot(&market,"marketplace.json")?{Some(file)=>file,None=>return Ok(false)};
    Ok(hex::encode(Sha256::digest(&manifest.bytes))==plan.marketplace_digest)
}

pub(crate) fn enable_workspace_plugin(projects:&Path,plan:&WorkspacePlugin, trusted:bool,still_current:impl Fn()->bool)->io::Result<()>{
    if !trusted{return Err(invalid("Native project config is not trusted; plugin remains staged"))}
    let _lock=author_lock().lock().map_err(|_|invalid("Extension catalog unavailable"))?;
    let workspace=mapped_workspace(projects,&plan.cwd)?;
    let meta=workspace.metadata()?;
    if (meta.dev(),meta.ino())!=plan.workspace_identity || !still_current(){return Err(invalid("Native project changed; plugin remains staged"))}
    let (name,version,digest)=source_info(&workspace,&plan.source_path)?;
    if name!=plan.name||version!=plan.version||digest!=plan.source_version{return Err(invalid("Plugin source changed; preview before enabling"))}
    let market=market_dir(&workspace)?;
    let manifest=snapshot(&market,"marketplace.json")?.ok_or_else(||invalid("Native marketplace disappeared"))?;
    if hex::encode(Sha256::digest(&manifest.bytes))!=plan.marketplace_digest{return Err(invalid("Marketplace changed; preview before enabling"))}
    let config=open_child(&workspace,OsStr::new(".codex"),true,false)?;
    let before=snapshot(&config,"config.toml")?;
    let bytes=merge_project_config(before.as_ref(),&plan.id)?;
    if !still_current(){return Err(invalid("Native workspace or turn changed"))}
    compare_write(&config,"config.toml",before.as_ref(),&bytes)
}

#[cfg(test)]
mod tests{
    use super::*;
    const CWD:&str="/opt/agclio/projects/one";
    fn fixture()->(tempfile::TempDir,PathBuf,PathBuf){
        let tmp=tempfile::tempdir().unwrap();let projects=tmp.path().join("projects");
        let repo=projects.join("one");
        fs::create_dir_all(repo.join("my-plugin/.codex-plugin")).unwrap();
        fs::create_dir_all(repo.join("my-plugin/skills/sample")).unwrap();
        fs::write(repo.join("my-plugin/.codex-plugin/plugin.json"),r#"{"name":"sample","version":"1.0.0"}"#).unwrap();
        fs::write(repo.join("my-plugin/skills/sample/SKILL.md"),"---\nname: sample\ndescription: Test\n---\nReview only").unwrap();
        fs::create_dir_all(projects.join("two")).unwrap();
        (tmp,projects,repo)
    }
    #[test]
    fn native_project_scope_stages_then_preserves_user_fields_and_comments(){
        let (_tmp,projects,repo)=fixture();
        fs::create_dir_all(repo.join(".agents/plugins")).unwrap();fs::create_dir_all(repo.join(".codex")).unwrap();
        let marketplace=repo.join(".agents/plugins/marketplace.json");
        fs::write(&marketplace,r#"{"name":"existing-market","owner":{"name":"user"},"plugins":[{"name":"other","source":{"source":"local","path":"./other"},"custom":42}]}"#).unwrap();
        let config=repo.join(".codex/config.toml");
        let original="# user note\nmodel = \"custom\"\n[plugins.\"other@existing-market\"]\nenabled = false # preserve\n";
        fs::write(&config,original).unwrap();
        let staged=stage_workspace_plugin(&projects,CWD,"my-plugin",||true).unwrap();
        assert_eq!(staged.id,"sample@existing-market");
        assert_eq!(fs::read_to_string(&config).unwrap(),original);
        let market_before=fs::read(&marketplace).unwrap();
        assert!(publish_workspace_marketplace(&projects,&staged,false,||true).is_err());
        assert_eq!(fs::read(&marketplace).unwrap(),market_before);
        assert!(enable_workspace_plugin(&projects,&staged,false,||true).is_err());
        assert_eq!(fs::read_to_string(&config).unwrap(),original);
        publish_workspace_marketplace(&projects,&staged,true,||true).unwrap();
        enable_workspace_plugin(&projects,&staged,true,||true).unwrap();
        let market:Value=serde_json::from_slice(&fs::read(&marketplace).unwrap()).unwrap();
        assert_eq!(market["owner"]["name"],"user");assert_eq!(market["plugins"][0]["custom"],42);
        assert_eq!(market["plugins"][1]["source"]["path"],"./my-plugin");
        let raw=fs::read_to_string(&config).unwrap();
        assert!(raw.contains("# user note")&&raw.contains("# preserve"));
        let doc=raw.parse::<DocumentMut>().unwrap();
        assert_eq!(doc["model"].as_str(),Some("custom"));
        assert_eq!(doc["plugins"]["other@existing-market"]["enabled"].as_bool(),Some(false));
        assert_eq!(doc["plugins"]["sample@existing-market"]["enabled"].as_bool(),Some(true));
        assert!(!projects.join("two/.codex").exists());
    }
    #[test]
    fn source_change_conflicting_marketplace_and_redirects_do_not_activate(){
        let (_tmp,projects,repo)=fixture();
        let staged=stage_workspace_plugin(&projects,CWD,"my-plugin",||true).unwrap();
        assert!(!repo.join(".agents/plugins/marketplace.json").exists());
        publish_workspace_marketplace(&projects,&staged,true,||true).unwrap();
        fs::write(repo.join("my-plugin/skills/sample/SKILL.md"),"Changed").unwrap();
        assert!(enable_workspace_plugin(&projects,&staged,true,||true).is_err());
        assert!(!workspace_plugin_source_current(&projects,&staged).unwrap());
        assert!(!repo.join(".codex/config.toml").exists());
        let market=repo.join(".agents/plugins/marketplace.json");
        let mut parsed:Value=serde_json::from_slice(&fs::read(&market).unwrap()).unwrap();
        parsed["plugins"][0]["source"]["path"]=json!("./different");
        let bytes=serde_json::to_vec(&parsed).unwrap();fs::write(&market,&bytes).unwrap();
        assert!(stage_workspace_plugin(&projects,CWD,"my-plugin",||true).is_err());
        assert_eq!(fs::read(&market).unwrap(),bytes);
        symlink(projects.join("two"),repo.join("outside")).unwrap();
        assert!(stage_workspace_plugin(&projects,CWD,"outside",||true).is_err());
    }
    #[test]
    fn compare_write_rejects_concurrent_change_and_toml_inline_table_is_preserved(){
        let (_tmp,projects,repo)=fixture();
        let stage=stage_workspace_plugin(&projects,CWD,"my-plugin",||true).unwrap();
        publish_workspace_marketplace(&projects,&stage,true,||true).unwrap();
        let config=open_child(&mapped_workspace(&projects,CWD).unwrap(),OsStr::new(".codex"),true,false).unwrap();
        let path=repo.join(".codex/config.toml");
        fs::write(&path,"plugins = { other = { enabled = false } }\nmodel = \"custom\"\n").unwrap();
        let before=snapshot(&config,"config.toml").unwrap();
        fs::write(&path,"model = \"changed\"\n").unwrap();
        assert!(compare_write(&config,"config.toml",before.as_ref(),b"model = \"wrong\"\n").is_err());
        assert_eq!(fs::read_to_string(&path).unwrap(),"model = \"changed\"\n");
        fs::write(&path,"plugins = { other = { enabled = false } }\nmodel = \"custom\"\n").unwrap();
        enable_workspace_plugin(&projects,&stage,true,||true).unwrap();
        let doc=fs::read_to_string(&path).unwrap().parse::<DocumentMut>().unwrap();
        assert_eq!(doc["plugins"]["other"]["enabled"].as_bool(),Some(false));
        assert_eq!(doc["plugins"][stage.id.as_str()]["enabled"].as_bool(),Some(true));
    }
}
