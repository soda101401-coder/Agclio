//! Read-only local HOME explorer; guest uses the existing persistence lease, Termux uses its native HOME identity.
use super::{fs::{FsState, FsItemNode, node_from_path, guess_mime},
    fs_actions::{open_directory, result_response},
    fs_stream::{open_regular, stream_file, parent_and_name},
    mcp_memory::{SharedStoreState, persistence_scope::with_memory_scope}};
use axum::{extract::{Query, State, Path as Route}, http::HeaderMap, response::Response};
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
fn stat(root: &Path, prefix: &Path, rel: &Path) -> io::Result<Value> {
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
    obj.insert("writable".into(),json!(false));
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
                let Some(item)=node(&fd,&name,&prefix.join(&next)) else {continue};
                if item.is_dir && next.components().count()<128 &&
                    !matches!(label,".git"|".gradle"|"node_modules"|"target"|"build") {stack.push(next.clone());}
                let matched=if needle.contains('/') {next.strip_prefix(rel).unwrap_or(&next).to_string_lossy().to_lowercase().contains(&needle)}
                    else {label.to_lowercase().contains(&needle)};
                if matched&&(q.files!=Some(1)||!item.is_dir){items.push(item);}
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
                {"name":if termux {"Termux HOME (read-only)"} else {"Linux HOME (read-only)"},
                 "path":prefix,"kind":if termux {"termux-home"} else {"guest-home"}}]}));
        }
        let path=q.path.as_deref().ok_or_else(||bad("missing guest path"))?;
        let rel=relative(Path::new(path),prefix)?;
        match op.as_str(){
            "browse"=>browse(root,prefix,&rel),
            "stat"=>stat(root,prefix,&rel),
            "search"=>search(root,prefix,&rel,&q),
            _=>Err(bad("unsupported guest operation")),
        }
    })).await;
    result_response(result.map_err(|e|io::Error::other(e.to_string())).and_then(|r|r))
}
#[cfg(test)]
mod tests{
    use super::*;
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
