//! Scoped local HOME explorer; system scopes remain read-only.
use super::{fs::{FsState, FsItemNode, node_from_path, guess_mime},
    fs_actions::{self, open_directory, result_response, ProgressSender},
    fs_archive,
    fs_stream::{open_regular, stream_file, parent_and_name},
    mcp_memory::{SharedStoreState, persistence_scope::with_memory_scope}};
use axum::{body::Body, extract::{Query, State, Path as Route}, http::HeaderMap, response::Response, Json};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{fs::{self, File}, io, os::{fd::AsRawFd, unix::{ffi::OsStrExt, fs::{PermissionsExt, MetadataExt}}},
    path::{Component, Path, PathBuf}, time::{Duration, Instant}};

fn bad(s: &str) -> io::Error { io::Error::new(io::ErrorKind::InvalidInput, s) }
fn namespace(headers: &HeaderMap) -> io::Result<PathBuf> {
    let id = headers.get("x-agclio-persistence-environment").and_then(|v| v.to_str().ok()).ok_or_else(|| bad("missing guest identity"))?;
    let identity = headers.get("x-agclio-persistence-home-identity").and_then(|v| v.to_str().ok()).ok_or_else(|| bad("missing guest HOME identity"))?;
    let valid_identity = identity.split_once(':').map_or(false, |(a,b)| !a.is_empty() && !b.is_empty() && a.bytes().chain(b.bytes()).all(|c| c.is_ascii_digit()));
    if !id.starts_with("agclio-") || id.len()>80 || !id.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-') || !valid_identity {
        return Err(bad("invalid guest identity"));
    }
    let base = Path::new("/@agclio-guest").join(id).join(identity);
    match system_scope(headers)? {
        Some((scope, _, root_identity)) => Ok(base.join("system").join(root_identity).join(scope)),
        None => Ok(base.join("root")),
    }
}
fn system_scope(headers: &HeaderMap) -> io::Result<Option<(&str, &str, &str)>> {
    let Some(scope) = headers.get("x-agclio-guest-system-scope") else { return Ok(None); };
    let scope = scope.to_str().map_err(|_| bad("invalid system scope"))?;
    let directory = match scope {
        "etc" => "etc", "logs" => "var/log", "apt" => "etc/apt",
        "apk" => "etc/apk", "rpm" => "etc/yum.repos.d",
        "config" => "root/.config", "tools" => "opt/agclio",
        _ => return Err(bad("unsupported system scope")),
    };
    let identity = headers.get("x-agclio-guest-root-identity").and_then(|v| v.to_str().ok())
        .ok_or_else(|| bad("missing rootfs identity"))?;
    if !identity.split_once(':').is_some_and(|(a,b)| !a.is_empty() && !b.is_empty() && a.bytes().chain(b.bytes()).all(|c| c.is_ascii_digit())) {
        return Err(bad("invalid rootfs identity"));
    }
    Ok(Some((scope, directory, identity)))
}

fn system_directory(home: &Path, directory: &str, identity: &str) -> io::Result<PathBuf> {
    let root = home.parent().ok_or_else(|| bad("missing rootfs"))?;
    let meta = fs::symlink_metadata(root)?;
    if !meta.is_dir() || root.canonicalize()? != root || format!("{}:{}",meta.dev(),meta.ino()) != identity {
        return Err(bad("rootfs changed; reopen file manager"));
    }
    let mut target = root.to_owned();
    for part in Path::new(directory).components() {
        let Component::Normal(name) = part else { return Err(bad("invalid system scope")); };
        target.push(name);
        let m = fs::symlink_metadata(&target)?;
        if !m.is_dir() || target.canonicalize()? != target || m.dev() != meta.dev() {
            return Err(bad("linked or mounted directory; use guest terminal"));
        }
    }
    // Refuse physical mounts including same-device bind mounts in or above this scope.
    let mountinfo = fs::read_to_string("/proc/self/mountinfo")?;
    for line in mountinfo.lines() {
        let encoded = line.split_ascii_whitespace().nth(4).ok_or_else(|| bad("mountinfo unavailable"))?;
        let decoded = encoded.replace("\\040"," ").replace("\\011","\t").replace("\\012","\n").replace("\\134","\\");
        let mount = Path::new(&decoded);
        if mount.starts_with(root) && (mount.starts_with(&target) || target.starts_with(mount)) {
            return Err(bad("mounted system scope; use guest terminal"));
        }
    }
    Ok(target)
}
fn relative(path: &Path, prefix: &Path) -> io::Result<PathBuf> {
    let rel = path.strip_prefix(prefix).map_err(|_| bad("guest environment changed; reopen the file manager"))?;
    if rel.components().any(|c| !matches!(c, Component::Normal(_))) { return Err(bad("invalid guest path")); }
    Ok(rel.to_owned())
}
fn scoped<T>(state: &FsState, headers: &HeaderMap, action: impl FnOnce(&Path, &Path) -> io::Result<T>) -> io::Result<T> {
    if std::env::var_os("AGCLIO_RUNTIME_CORE").is_none() { return Err(bad("guest explorer requires Android runtime")); }
    let prefix = namespace(headers)?;
    with_memory_scope(&SharedStoreState { home_dir: state.home_dir.clone() }, headers, |scope| {
        if let Some((_, directory, identity)) = system_scope(headers)? {
            let root = system_directory(&scope.home_dir, directory, identity)?;
            action(&root, &prefix)
        } else { action(&scope.home_dir, &prefix) }
    })
}
// Native Termux HOME is the fixed app-owned directory, not a caller-supplied
// root. Do not use this branch for guest paths or standalone remote servers.
fn read_scope<T>(state: &FsState, headers: &HeaderMap, termux: bool,
    action: impl FnOnce(&Path,&Path)->io::Result<T>) -> io::Result<T> {
    if !termux { return scoped(state,headers,action); }
    if std::env::var_os("AGCLIO_RUNTIME_CORE").is_none() { return Err(bad("Termux explorer requires Android runtime")); }
    let root=state.home_dir.canonicalize()?.join("home");
    let meta=fs::symlink_metadata(&root)?;
    if !meta.is_dir() || root.canonicalize()? != root { return Err(bad("unsafe Termux HOME")); }
    let identity=format!("{}:{}",meta.dev(),meta.ino());
    if headers.get("x-agclio-termux-home-identity").and_then(|v|v.to_str().ok())!=Some(identity.as_str()){
        return Err(bad("Termux HOME changed; reopen the file manager"));
    }
    action(&root,&root)
}
fn fd_path(dir: &File) -> PathBuf { PathBuf::from(format!("/proc/self/fd/{}", dir.as_raw_fd())) }
fn node(dir: &File, name: &std::ffi::OsStr, displayed: &Path) -> Option<FsItemNode> {
    name.to_str()?;
    let mut item = node_from_path(&fd_path(dir).join(name))?;
    item.path = displayed.to_str()?.to_owned();
    Some(item)
}
fn browse(root: &Path, prefix: &Path, rel: &Path) -> io::Result<Value> {
    let dir = open_directory(root, &root.join(rel))?;
    let shown = prefix.join(rel);
    let mut items = Vec::new();
    for (index, entry) in fs::read_dir(fd_path(&dir))?.enumerate() {
        if index >= 20_000 { return Err(bad("directory has too many entries; use search")); }
        let name = entry?.file_name();
        if let Some(item) = node(&dir, &name, &shown.join(&name)) { items.push(item); }
    }
    items.sort_by(|a,b| b.is_dir.cmp(&a.is_dir).then_with(|| a.name.cmp(&b.name)));
    let parent = shown.parent().filter(|p| p.starts_with(prefix));
    Ok(json!({"success":true,"currentPath":shown,"path":shown,"parentPath":parent,
        "parent":parent,"homePath":prefix,"items":items,"directories":items.iter().filter(|i| i.is_dir).collect::<Vec<_>>() }))
}
fn stat(root: &Path, prefix: &Path, rel: &Path, system: bool) -> io::Result<Value> {
    let (meta, item) = if rel.as_os_str().is_empty() {
        let dir = open_directory(root, root)?;
        let meta = dir.metadata()?;
        let mut item = node_from_path(root).ok_or_else(|| bad("guest HOME unavailable"))?;
        item.path = prefix.to_string_lossy().into_owned();
        (meta,item)
    } else {
        let (parent, _, name) = parent_and_name(root, &root.join(rel))?;
        let name = std::ffi::OsStr::from_bytes(name.as_bytes());
        let meta = fs::symlink_metadata(fd_path(&parent).join(name))?;
        let item = node(&parent, name, &prefix.join(rel)).ok_or_else(|| bad("file not found"))?;
        (meta,item)
    };
    let mode = meta.permissions().mode() & 0o777;
    let mut value = serde_json::to_value(item).map_err(io::Error::other)?;
    let obj = value.as_object_mut().ok_or_else(|| bad("invalid file metadata"))?;
    obj.insert("success".into(),json!(true));
    obj.insert("modeOctal".into(),json!(format!("{mode:04o}")));
    obj.insert("mime".into(),json!(if meta.is_dir() {"inode/directory"} else {guess_mime(rel)}));
    obj.insert("readable".into(),json!(mode & 0o400 != 0));
    let shown = prefix.join(rel);
    let writable = !system && !meta.file_type().is_symlink() && mode & 0o200 != 0 &&
        shown.to_str().is_some_and(|p| writable_path(root,prefix,p,false).is_ok());
    obj.insert("writable".into(),json!(writable));
    obj.insert("executable".into(),json!(!meta.is_dir() && mode & 0o100 != 0));
    obj.insert("partial".into(),json!(meta.is_dir()));
    Ok(value)
}
#[derive(Deserialize)]
pub struct GuestQuery {
    #[serde(default,alias="dir")]
    path: Option<String>,
    #[serde(default,alias="q")]
    query: String,
    #[serde(default)]
    limit: Option<usize>,
    #[serde(default)]
    hidden: Option<u8>,
    #[serde(default)]
    files: Option<u8>,
    #[serde(default)]
    depth: Option<usize>,
}
fn search(root:&Path,prefix:&Path,rel:&Path,q:&GuestQuery)->io::Result<Value>{
    let needle=q.query.trim().to_lowercase();
    let limit=q.limit.unwrap_or(300).clamp(1,2000);
    let deadline=Instant::now()+Duration::from_secs(8);
    let mut items=Vec::new();
    let mut stack=vec![rel.to_owned()];
    let mut visited=0usize;
    let mut truncated=false;
    if !needle.is_empty() {
        'walk: while let Some(dir)=stack.pop(){
            let fd=match open_directory(root,&root.join(&dir)) {Ok(fd)=>fd,Err(_) if dir!=rel=>continue,Err(e)=>return Err(e)};
            for entry in fs::read_dir(fd_path(&fd))?{
                if visited>=100_000 || Instant::now()>=deadline || items.len()>=limit {truncated=true;break 'walk;}
                visited+=1;
                let entry=entry?;
                let name=entry.file_name();
                let Some(label)=name.to_str() else {continue};
                if q.hidden!=Some(1)&&label.starts_with('.') {continue}
                let next=dir.join(&name);
                let matched=if needle.contains('/') {next.strip_prefix(rel).unwrap_or(&next).to_string_lossy().to_lowercase().contains(&needle)}
                    else {label.to_lowercase().contains(&needle)};
                let is_dir=entry.file_type().map(|kind|kind.is_dir()).unwrap_or(false);
                if is_dir && next.components().count()<128 &&
                    !matches!(label,".git"|".gradle"|"node_modules"|"target"|"build") {stack.push(next.clone());}
                if matched&&(q.files!=Some(1)||!is_dir){
                    if let Some(item)=node(&fd,&name,&prefix.join(&next)) {items.push(item);}
                }
            }
        }
    }
    items.sort_by(|a,b|b.is_dir.cmp(&a.is_dir).then_with(||a.name.cmp(&b.name)));
    Ok(json!({"success":true,"items":items,"truncated":truncated}))
}
pub async fn read(State(state):State<FsState>,Route(op):Route<String>,Query(q):Query<GuestQuery>,headers:HeaderMap)->Response{
    read_home(state,op,q,headers,false).await
}

pub async fn read_termux(State(state):State<FsState>,Route(op):Route<String>,Query(q):Query<GuestQuery>,headers:HeaderMap)->Response{
    read_home(state,op,q,headers,true).await
}

async fn read_home(state:FsState,op:String,q:GuestQuery,headers:HeaderMap,termux:bool)->Response{
    if matches!(op.as_str(),"ide-read"|"ide-tree"|"ide-search") {
        let result=tokio::task::spawn_blocking(move||read_scope(&state,&headers,termux,|root,prefix|{
            let path=q.path.as_deref().ok_or_else(||bad("missing file path"))?;
            let rel=relative(Path::new(path),prefix)?;
            let actual=root.join(rel);
            let displayed=Path::new(path);
            Ok(match op.as_str() {
                "ide-tree"=>super::fs::file_tree_under(root,&actual,displayed,q.depth.unwrap_or(2),true),
                "ide-search"=>super::fs::content_search_under(root,&actual,displayed,&q.query,q.limit.unwrap_or(100)),
                _=>super::fs::file_read_under(root,&actual,true,&headers),
            })
        })).await;
        return match result {
            Ok(Ok(response))=>response,
            Ok(Err(e))=>result_response(Err(e)),
            Err(e)=>result_response(Err(io::Error::other(e.to_string()))),
        };
    }
    if op=="raw"{
        let scope_headers=headers.clone();
        let result=tokio::task::spawn_blocking(move||read_scope(&state,&scope_headers,termux,|root,prefix|{
            let path=q.path.as_deref().ok_or_else(||bad("missing guest path"))?;
            let rel=relative(Path::new(path),prefix)?;
            Ok((open_regular(root,&root.join(&rel))?,rel))
        })).await;
        return match result {
            Ok(Ok((file,path)))=>stream_file(file,&path,&headers).await,
            Ok(Err(e))=>result_response(Err(e)),
            Err(e)=>result_response(Err(io::Error::other(e.to_string()))),
        }
    }
    let result=tokio::task::spawn_blocking(move||read_scope(&state,&headers,termux,|root,prefix|{
        if op=="roots" {
            return Ok(json!({"success":true,"home":state.projects_dir,"roots":[
                {"name":"Projects","path":state.projects_dir,"kind":"projects"},
                {"name":if termux {"Termux HOME"} else {"Linux HOME"},
                 "path":prefix,"kind":if termux {"termux-home"} else {"guest-home"}}]}));
        }
        let path=q.path.as_deref().ok_or_else(||bad("missing guest path"))?;
        let rel=relative(Path::new(path),prefix)?;
        match op.as_str(){
            "browse"=>browse(root,prefix,&rel),
            "stat"=>stat(root,prefix,&rel,system_scope(&headers)?.is_some()),
            "search"=>search(root,prefix,&rel,&q),
            "archive-list"=>fs_archive::list_sync(root,fs_archive::ListQuery { path: root.join(&rel).to_string_lossy().into_owned() }),
            _=>Err(bad("unsupported guest operation")),
        }
    })).await;
    result_response(result.map_err(|e|io::Error::other(e.to_string())).and_then(|r|r))
}
// Protect application-owned storage and the separately managed shared project
// mount. HOME is not authority to mutate these subtrees. System scope writes
// are intentionally not supported by this endpoint.
fn protected_home_path(rel: &Path) -> bool {
    rel.components().next().is_some_and(|part| match part {
        Component::Normal(name) => matches!(name.to_str(),
            Some(".antigem" | ".agclio" | "projects" | "storage" | ".agclio-runtime" | ".agclio-stage")),
        _ => true,
    }) || rel.components().any(|part| part.as_os_str().to_str().is_some_and(|n| n.starts_with(".agclio-stage-") || n.starts_with(".agclio-save-") || n.starts_with(".agclio-upload-")))
}
fn writable_path(root:&Path,prefix:&Path,input:&str,allow_root:bool)->io::Result<PathBuf>{
    let rel=relative(Path::new(input),prefix)?;
    if (!allow_root && rel.as_os_str().is_empty()) || protected_home_path(&rel) {
        return Err(bad("managed HOME path is read-only; use the corresponding management page or shared workspace"));
    }
    let target=root.join(rel);
    // A recursive delete must not traverse another mounted filesystem or
    // bind mount, even one with the same device number.
    for line in fs::read_to_string("/proc/self/mountinfo")?.lines() {
        let encoded=line.split_ascii_whitespace().nth(4).ok_or_else(||bad("mountinfo unavailable"))?;
        let decoded=encoded.replace("\\040"," ").replace("\\011","\t").replace("\\012","\n").replace("\\134","\\");
        let mount=Path::new(&decoded);
        if mount != root && mount.starts_with(root) && (target.starts_with(mount) || (!allow_root || target != root) && mount.starts_with(&target)) {
            return Err(bad("mounted HOME subtree; use the runtime terminal"));
        }
    }
    Ok(target)
}
fn map_field(value:&mut Value,key:&str,root:&Path,prefix:&Path,allow_root:bool)->io::Result<()>{
    let input=value.get(key).and_then(Value::as_str).ok_or_else(||bad("missing HOME path"))?;
    let target=writable_path(root,prefix,input,allow_root)?;
    value[key]=json!(target);
    Ok(())
}
fn map_result(value:&mut Value,root:&Path,prefix:&Path){
    if let Some(obj)=value.as_object_mut(){
        for (key,v) in obj.iter_mut(){
            if matches!(key.as_str(),"path"|"source"|"target"|"targetDir"){
                if let Some(p)=v.as_str().and_then(|p|Path::new(p).strip_prefix(root).ok()){
                    *v=json!(prefix.join(p));
                }
            }else{map_result(v,root,prefix);}
        }
    } else if let Some(items)=value.as_array_mut(){for item in items{map_result(item,root,prefix);}}
}
fn map_sources(body:&mut Value,root:&Path,prefix:&Path)->io::Result<()>{
    let sources=body.get_mut("sources").and_then(Value::as_array_mut).ok_or_else(||bad("missing sources"))?;
    if sources.is_empty() || sources.len()>1000{return Err(bad("invalid source count"));}
    for path in sources {
        *path=json!(writable_path(root,prefix,path.as_str().ok_or_else(||bad("invalid path"))?,false)?);
    }
    Ok(())
}
fn validate_destination(root:&Path,prefix:&Path,path:&Path)->io::Result<()>{
    let rel=path.strip_prefix(root).map_err(|_|bad("destination outside HOME"))?;
    let shown=prefix.join(rel);
    writable_path(root,prefix,shown.to_str().ok_or_else(||bad("invalid destination"))?,false)?;
    Ok(())
}
// The shared projects root is a distinct authority even when physically
// nested inside native Termux HOME. Never use a common ancestor as a root.
fn transfer_path(projects:&Path,home:&Path,prefix:&Path,input:&str,allow_root:bool)->io::Result<(PathBuf,bool)>{
    let path=Path::new(input);
    if path.starts_with(projects) {
        let rel=relative(path,projects)?;
        if !allow_root && rel.as_os_str().is_empty(){return Err(bad("shared projects root cannot be transferred"));}
        // App-managed project attachments and internal temporary entries are
        // not part of the cross-scope transfer surface.
        if rel.components().next().is_some_and(|p|p.as_os_str()==".antigem") ||
            rel.components().any(|p|p.as_os_str().to_str().is_some_and(|n|n.starts_with(".agclio-stage-")||n.starts_with(".agclio-save-")||n.starts_with(".agclio-upload-"))){
            return Err(bad("managed project path cannot be transferred"));
        }
        return Ok((projects.join(rel),true));
    }
    Ok((writable_path(home,prefix,input,allow_root)?,false))
}
fn mutate_home(state:&FsState,headers:&HeaderMap,termux:bool,op:&str,mut body:Value,sender:Option<&ProgressSender>)->io::Result<Value>{
    if system_scope(headers)?.is_some(){return Err(bad("system directories are read-only"));}
    read_scope(state,headers,termux,|root,prefix|{
        let mut result=match op {
            "new"=>{
                let name=body.get("name").and_then(Value::as_str).ok_or_else(||bad("missing name"))?.trim();
                if name.is_empty() || name.contains('/') || name.contains('\\') || matches!(name,"."|".."){return Err(bad("invalid name"));}
                let dir=body.get("dir").and_then(Value::as_str).ok_or_else(||bad("missing directory"))?;
                let target=Path::new(dir).join(name);
                writable_path(root,prefix,target.to_str().ok_or_else(||bad("invalid path"))?,false)?;
                map_field(&mut body,"dir",root,prefix,true)?;
                fs_actions::create_sync(root,serde_json::from_value(body).map_err(io::Error::other)?)?
            }
            "rename"=>{
                let path=body.get("path").and_then(Value::as_str).ok_or_else(||bad("missing path"))?;
                let name=body.get("newName").and_then(Value::as_str).ok_or_else(||bad("missing name"))?.trim();
                if name.is_empty() || name.contains('/') || name.contains('\\') || matches!(name,"."|".."){return Err(bad("invalid name"));}
                let target=Path::new(path).with_file_name(name);
                writable_path(root,prefix,target.to_str().ok_or_else(||bad("invalid path"))?,false)?;
                map_field(&mut body,"path",root,prefix,false)?;
                fs_actions::rename_sync(root,serde_json::from_value(body).map_err(io::Error::other)?)?
            }
            "chmod"=>{
                map_field(&mut body,"path",root,prefix,false)?;
                fs_actions::chmod_sync(root,serde_json::from_value(body).map_err(io::Error::other)?)?
            }
            "delete"=>{
                let paths=body.get_mut("paths").and_then(Value::as_array_mut).ok_or_else(||bad("missing paths"))?;
                if paths.is_empty()||paths.len()>1000{return Err(bad("invalid selected paths"));}
                // Validate the full batch before any destructive operation.
                for path in paths.iter_mut(){
                    *path=json!(writable_path(root,prefix,path.as_str().ok_or_else(||bad("invalid path"))?,false)?);
                }
                fs_actions::delete_sync(root,serde_json::from_value(body).map_err(io::Error::other)?)?
            }
            "transfer"=>{
                let projects=state.projects_dir.canonicalize()?;
                if projects!=state.projects_dir || !fs::symlink_metadata(&projects)?.is_dir(){return Err(bad("unsafe shared projects root"));}
                let (dest,dest_shared)=transfer_path(&projects,root,prefix,body["targetDir"].as_str().ok_or_else(||bad("missing destination"))?,true)?;
                let sources=body.get_mut("sources").and_then(Value::as_array_mut).ok_or_else(||bad("missing sources"))?;
                if sources.is_empty()||sources.len()>1000{return Err(bad("invalid source count"));}
                let mut source_shared=None;
                let validate=|p:&Path|->io::Result<()>{
                    if dest_shared {
                        transfer_path(&projects,root,prefix,p.to_str().ok_or_else(||bad("invalid destination"))?,false)?;
                        Ok(())
                    } else {validate_destination(root,prefix,p)}
                };
                for source in sources {
                    let (actual,shared)=transfer_path(&projects,root,prefix,source.as_str().ok_or_else(||bad("invalid source"))?,false)?;
                    if source_shared.is_some_and(|old|old!=shared){return Err(bad("select files from one source scope"));}
                    source_shared=Some(shared);
                    let name=actual.file_name().ok_or_else(||bad("invalid source name"))?;
                    validate(&dest.join(name))?;
                    *source=json!(actual);
                }
                let source_shared=source_shared.ok_or_else(||bad("missing sources"))?;
                if source_shared && dest_shared{return Err(bad("use the shared project transfer endpoint"));}
                body["targetDir"]=json!(dest);
                fs_actions::transfer_sync(if source_shared{&projects}else{root},if dest_shared{&projects}else{root},serde_json::from_value(body).map_err(io::Error::other)?,sender,validate)?
            }
            "compress"=>{
                map_sources(&mut body,root,prefix)?;
                map_field(&mut body,"target",root,prefix,false)?;
                fs_archive::compress_sync(root,serde_json::from_value(body).map_err(io::Error::other)?,sender,|p|validate_destination(root,prefix,p))?
            }
            "extract"=>{
                map_field(&mut body,"path",root,prefix,false)?;
                if body.get("targetDir").and_then(Value::as_str).is_some_and(|s|!s.trim().is_empty()){
                    map_field(&mut body,"targetDir",root,prefix,true)?;
                }
                fs_archive::extract_sync(root,serde_json::from_value(body).map_err(io::Error::other)?,sender,|p|validate_destination(root,prefix,p))?
            }
            _=>return Err(bad("unsupported HOME mutation")),
        };
        map_result(&mut result,root,prefix);
        Ok(result)
    })
}
pub async fn upload(State(state):State<FsState>,Query(q):Query<super::fs_stream::UploadQuery>,headers:HeaderMap,body:Body)->Response{
    upload_home(state,q,headers,body,false).await
}
pub async fn upload_termux(State(state):State<FsState>,Query(q):Query<super::fs_stream::UploadQuery>,headers:HeaderMap,body:Body)->Response{
    upload_home(state,q,headers,body,true).await
}
async fn upload_home(state:FsState,mut q:super::fs_stream::UploadQuery,headers:HeaderMap,body:Body,termux:bool)->Response{
    // Keep the existing process-scoped POSIX lease and mutex on one blocking
    // worker for the complete streaming upload. Dropping the HTTP future
    // closes the cancellation channel, dropping the pending upload before
    // the worker releases the lease.
    let runtime=tokio::runtime::Handle::current();
    let (cancel,mut cancelled)=tokio::sync::oneshot::channel::<()>();
    let result=tokio::task::spawn_blocking(move||{
        let _admission = super::mcp_memory::persistence_scope::acquire_shared_project_use()?;
        if system_scope(&headers)?.is_some(){return Err(bad("system directories are read-only"));}
        read_scope(&state,&headers,termux,|root,prefix|{
            q.path=writable_path(root,prefix,&q.path,false)?.to_str().ok_or_else(||bad("invalid upload path"))?.to_owned();
            let upload_headers=headers.clone();
            runtime.block_on(async {
                tokio::select! {
                    biased;
                    _ = &mut cancelled => Err(io::Error::new(io::ErrorKind::Interrupted,"upload cancelled")),
                    response = super::fs_stream::upload_under(root,Some(prefix),q,upload_headers,body,|p|validate_destination(root,prefix,p)) => Ok(response),
                }
            })
        })
    }).await;
    drop(cancel);
    match result {
        Ok(Ok(response))=>response,
        Ok(Err(e))=>result_response(Err(e)),
        Err(e)=>result_response(Err(io::Error::other(e.to_string()))),
    }
}
pub async fn save_ide(State(state):State<FsState>,headers:HeaderMap,Json(body):Json<Value>)->Response{
    write_home(state,"ide-save".into(),headers,body,false).await
}
pub async fn patch_ide(State(state):State<FsState>,headers:HeaderMap,Json(body):Json<Value>)->Response{
    write_home(state,"ide-patch".into(),headers,body,false).await
}
pub async fn save_ide_termux(State(state):State<FsState>,headers:HeaderMap,Json(body):Json<Value>)->Response{
    write_home(state,"ide-save".into(),headers,body,true).await
}
pub async fn patch_ide_termux(State(state):State<FsState>,headers:HeaderMap,Json(body):Json<Value>)->Response{
    write_home(state,"ide-patch".into(),headers,body,true).await
}
pub async fn write(State(state):State<FsState>,Route(op):Route<String>,headers:HeaderMap,Json(body):Json<Value>)->Response{
    write_home(state,op,headers,body,false).await
}
pub async fn write_termux(State(state):State<FsState>,Route(op):Route<String>,headers:HeaderMap,Json(body):Json<Value>)->Response{
    write_home(state,op,headers,body,true).await
}
async fn write_home(state:FsState,op:String,headers:HeaderMap,body:Value,termux:bool)->Response{
    if matches!(op.as_str(),"ide-save"|"ide-patch"|"ide-create"|"ide-delete"|"ide-rename"|"ide-copy") {
        let result=tokio::task::spawn_blocking(move||{
            let _admission = super::mcp_memory::persistence_scope::acquire_shared_project_use()?;
            if system_scope(&headers)?.is_some(){return Err(bad("system directories are read-only"));}
            read_scope(&state,&headers,termux,|root,prefix|{
                if op=="ide-patch" {
                    let req:super::fs::FilePatchReq=serde_json::from_value(body).map_err(io::Error::other)?;
                    let displayed=PathBuf::from(&req.path);
                    let path=writable_path(root,prefix,&req.path,false)?;
                    return Ok(super::fs::file_patch_under(root,&path,&displayed,req));
                }
                if matches!(op.as_str(),"ide-create"|"ide-delete"|"ide-rename"|"ide-copy") {
                    let input=body.get(if op=="ide-copy" {"sourcePath"} else {"path"}).and_then(Value::as_str).ok_or_else(||bad("missing file path"))?;
                    let path=writable_path(root,prefix,input,false)?;
                    let displayed=PathBuf::from(input);
                    return Ok(match op.as_str() {
                        "ide-create"=>super::fs::file_create_under(root,&path,&displayed,serde_json::from_value(body).map_err(io::Error::other)?),
                        "ide-delete"=>{
                            let (parent,_,name)=parent_and_name(root,&path)?;
                            fs_actions::remove_entry(&parent,std::ffi::OsStr::from_bytes(name.as_bytes()),0,&mut 100_000usize)?;
                            result_response(Ok(json!({"success":true})))
                        }
                        "ide-rename"|"ide-copy"=>{
                            let to=body.get(if op=="ide-copy" {"targetPath"} else {"newPath"}).and_then(Value::as_str).ok_or_else(||bad("missing destination"))?;
                            let dest=writable_path(root,prefix,to,false)?;
                            if op=="ide-copy" {super::fs::file_copy_under(root,&path,&dest,Path::new(to))}
                            else {super::fs::file_rename_under(root,&path,&dest,Path::new(to))}
                        }
                        _=>return Err(bad("unsupported IDE mutation")),
                    });
                }
                let req:super::fs::FileSaveReq=serde_json::from_value(body).map_err(io::Error::other)?;
                if req.content.len()>16<<20{return Err(bad("file too large"));}
                let displayed=PathBuf::from(&req.path);
                let path=writable_path(root,prefix,&req.path,false)?;
                Ok(super::fs::file_save_under(root,&path,&displayed,req))
            })
        }).await;
        return match result {
            Ok(Ok(response))=>response,
            Ok(Err(e))=>result_response(Err(e)),
            Err(e)=>result_response(Err(io::Error::other(e.to_string()))),
        };
    }
    if matches!(op.as_str(), "transfer" | "compress" | "extract") {
        let scope_headers=headers.clone();
        return fs_actions::progress_job(headers,move|sender|mutate_home(&state,&scope_headers,termux,&op,body,sender)).await;
    }
    let result=tokio::task::spawn_blocking(move||{
        let _admission = super::mcp_memory::persistence_scope::acquire_shared_project_use()?;
        mutate_home(&state,&headers,termux,&op,body,None)
    }).await;
    result_response(result.map_err(|e|io::Error::other(e.to_string())).and_then(|r|r))
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]
    fn transfer_resolves_separate_home_and_shared_project_roots(){
        let temp=tempfile::tempdir().unwrap();
        let home=temp.path().canonicalize().unwrap();
        let projects=home.join("projects");
        fs::create_dir(&projects).unwrap();
        let prefix=home.as_path();
        assert_eq!(transfer_path(&projects,&home,prefix,projects.join("a").to_str().unwrap(),false).unwrap(),(projects.join("a"),true));
        assert_eq!(transfer_path(&projects,&home,prefix,home.join("a").to_str().unwrap(),false).unwrap(),(home.join("a"),false));
        assert!(transfer_path(&projects,&home,prefix,projects.to_str().unwrap(),false).is_err());
        assert!(transfer_path(&projects,&home,prefix,projects.join(".antigem/uploads/a").to_str().unwrap(),false).is_err());
        assert!(transfer_path(&projects,&home,prefix,home.join("storage/a").to_str().unwrap(),false).is_err());
    }
    #[test]
    fn generated_home_destinations_cannot_publish_managed_entries(){
        let temp=tempfile::tempdir().unwrap();
        let root=temp.path().canonicalize().unwrap();
        let prefix=Path::new("/@agclio-guest/agclio-a/1:2/root");
        for name in ["projects","storage",".antigem",".agclio-stage-1"] {
            assert!(validate_destination(&root,prefix,&root.join(name)).is_err());
        }
        assert!(validate_destination(&root,prefix,&root.join("documents")).is_ok());
    }
    #[test]
    fn managed_paths_are_not_home_mutations(){
        for path in [".antigem/memory", ".agclio/runtime", "projects/a", "storage/downloads", "a/.agclio-stage-1-2"] {
            assert!(protected_home_path(Path::new(path)));
        }
        assert!(!protected_home_path(Path::new("documents/report.txt")));
    }
    #[test]
    fn system_scopes_reject_arbitrary_directory_and_missing_identity(){
        let mut headers = HeaderMap::new();
        headers.insert("x-agclio-guest-system-scope", "etc".parse().unwrap());
        assert!(system_scope(&headers).is_err());
        headers.insert("x-agclio-guest-root-identity", "1:2".parse().unwrap());
        assert_eq!(system_scope(&headers).unwrap(), Some(("etc","etc","1:2")));
        headers.insert("x-agclio-guest-system-scope", "proc".parse().unwrap());
        assert!(system_scope(&headers).is_err());
        headers.insert("x-agclio-guest-system-scope", "../host".parse().unwrap());
        assert!(system_scope(&headers).is_err());
    }
    #[test]
    fn system_directory_refuses_guest_absolute_link(){
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path().canonicalize().unwrap();
        let home = root.join("root");
        fs::create_dir(&home).unwrap();
        let metadata = fs::metadata(&root).unwrap();
        let identity = format!("{}:{}",metadata.dev(),metadata.ino());
        std::os::unix::fs::symlink("/etc",root.join("etc")).unwrap();
        assert!(system_directory(&home,"etc",&identity).is_err());
        assert!(system_directory(&home,"root","0:0").is_err());
    }
    #[test]
    fn scoped_paths_reject_other_environment_and_parent(){
        let prefix=Path::new("/@agclio-guest/agclio-a/1:2/root");
        assert_eq!(relative(&prefix.join("docs/a.txt"),prefix).unwrap(),PathBuf::from("docs/a.txt"));
        assert!(relative(Path::new("/@agclio-guest/agclio-b/1:2/root/a"),prefix).is_err());
        assert!(relative(&prefix.join("../escape"),prefix).is_err());
    }
}
