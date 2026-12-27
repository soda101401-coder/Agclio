use super::*;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileSaveReq {
    #[serde(default)]
    pub project: Option<String>,
    pub path: String,
    pub content: String,
    #[serde(default)]
    pub expected_hash: Option<String>,
    #[serde(default)]
    pub force: bool,
}

// Serialize competing app writes and publish through a private unique sibling.
// External processes can still race the final comparison and rename.
static FILE_WRITES: std::sync::Mutex<()> = std::sync::Mutex::new(());
static TEMP_ID: AtomicU64 = AtomicU64::new(0);

pub(super) fn digest(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}

pub(in super::super) fn atomic_save(path: &Path, content: &[u8]) -> io::Result<()> {
    let parent = path.parent().ok_or_else(|| io::Error::other("missing parent"))?;
    fs::create_dir_all(parent)?;
    let mode = fs::metadata(path).map(|m| m.permissions().mode() & 0o777).unwrap_or(0o600);
    let temp = parent.join(format!(".agclio-save-{}-{}", std::process::id(),
        TEMP_ID.fetch_add(1, Ordering::Relaxed)));
    let mut file = OpenOptions::new().write(true).create_new(true).mode(mode).open(&temp)?;
    let result = (|| {
        file.set_permissions(fs::Permissions::from_mode(mode))?;
        file.write_all(content)?;
        file.sync_all()?;
        fs::rename(&temp, path)?;
        if let Ok(dir) = fs::File::open(parent) {
            let _ = dir.sync_all();
        }
        Ok(())
    })();
    if result.is_err() { let _ = fs::remove_file(&temp); }
    result
}

enum AtomicSaveResult { Saved, Conflict(Option<Vec<u8>>) }

fn atomic_save_under(root: &Path, path: &Path, content: &[u8], expected_hash: Option<&str>, force: bool)
    -> io::Result<AtomicSaveResult> {
    let (parent, _, name) = crate::services::fs_stream::parent_and_name(root, path)?;
    let target = OsStr::from_bytes(name.as_bytes());
    let existing = crate::services::fs_stream::open_at(&parent, target, libc::O_RDONLY | libc::O_NONBLOCK, 0);
    let mode = match existing {
        Ok(file) => {
            let meta = file.metadata()?;
            if !meta.is_file() { return Err(io::Error::new(io::ErrorKind::InvalidInput, "target is not a regular file")); }
            let mode = meta.permissions().mode() & 0o777;
            if !force {
                if let Some(expected) = expected_hash {
                    let mut bytes = Vec::new();
                    file.take((16 << 20) + 1).read_to_end(&mut bytes)?;
                    if bytes.len() > 16 << 20 { return Err(io::Error::new(io::ErrorKind::InvalidData, "conflict file exceeds editor limit")); }
                    if !digest(&bytes).eq_ignore_ascii_case(expected) {
                        return Ok(AtomicSaveResult::Conflict(Some(bytes)));
                    }
                }
            }
            mode
        }
        Err(error) if error.kind() == io::ErrorKind::NotFound => {
            if !force && expected_hash.is_some() { return Ok(AtomicSaveResult::Conflict(None)); }
            0o644
        }
        Err(error) => return Err(error),
    };
    let temporary = format!(".agclio-save-{}-{}", std::process::id(), TEMP_ID.fetch_add(1, Ordering::Relaxed));
    let temp_name = std::ffi::CString::new(temporary.as_str()).expect("generated temporary name");
    let mut file = crate::services::fs_stream::open_at(&parent, OsStr::new(&temporary),
        libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL, 0o600)?;
    let result = (|| -> io::Result<AtomicSaveResult> {
        file.set_permissions(fs::Permissions::from_mode(mode))?;
        file.write_all(content)?;
        file.sync_all()?;
        // A CLI can write the target while the editor's temporary file is
        // being staged. Recheck the expected bytes immediately before publish.
        if !force {
            if let Some(expected) = expected_hash {
                match crate::services::fs_stream::open_at(&parent, target, libc::O_RDONLY | libc::O_NONBLOCK, 0) {
                    Ok(current) => {
                        if !current.metadata()?.is_file() {
                            return Err(io::Error::new(io::ErrorKind::InvalidInput, "target is not a regular file"));
                        }
                        let mut bytes = Vec::new();
                        current.take((16 << 20) + 1).read_to_end(&mut bytes)?;
                        if bytes.len() > 16 << 20 {
                            return Err(io::Error::new(io::ErrorKind::InvalidData, "conflict file exceeds editor limit"));
                        }
                        if !digest(&bytes).eq_ignore_ascii_case(expected) {
                            return Ok(AtomicSaveResult::Conflict(Some(bytes)));
                        }
                    }
                    Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(AtomicSaveResult::Conflict(None)),
                    Err(error) => return Err(error),
                }
            }
        }
        let rc = unsafe { libc::renameat(parent.as_raw_fd(), temp_name.as_ptr(), parent.as_raw_fd(), name.as_ptr()) };
        if rc != 0 { return Err(io::Error::last_os_error()); }
        if unsafe { libc::fsync(parent.as_raw_fd()) } != 0 { return Err(io::Error::last_os_error()); }
        Ok(AtomicSaveResult::Saved)
    })();
    if !matches!(&result, Ok(AtomicSaveResult::Saved)) {
        unsafe { libc::unlinkat(parent.as_raw_fd(), temp_name.as_ptr(), 0); }
    }
    result
}

fn conflict_response(bytes: Option<Vec<u8>>, removed_message: &str) -> Response {
    match bytes {
        Some(bytes) => (StatusCode::CONFLICT, Json(json!({
            "status":"conflict","error":"CONFLICT","message":"File on disk has been modified externally",
            "diskHash":digest(&bytes),"diskContent":String::from_utf8_lossy(&bytes)
        }))).into_response(),
        None => (StatusCode::CONFLICT, Json(json!({
            "status":"conflict","error":"CONFLICT","message":removed_message,"diskHash":"","diskContent":""
        }))).into_response(),
    }
}

pub async fn file_save(State(state): State<FsState>, Json(req): Json<FileSaveReq>) -> Response {
    match tokio::task::spawn_blocking(move || {
        let path = match state.resolve_project_path(req.project.as_deref(), &req.path) {
            Ok(path) => path,
            Err(error) => return (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":error}))).into_response(),
        };
        file_save_under(&state.projects_dir, &path, &path, req)
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(in super::super) fn file_save_under(root: &Path, path: &Path, displayed: &Path, req: FileSaveReq) -> Response {
    if req.content.len()>16<<20 { return (StatusCode::PAYLOAD_TOO_LARGE,Json(json!({"success":false,"error":"file too large"}))).into_response(); }
    let _guard = FILE_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    let expected = req.expected_hash.as_deref().filter(|value| !value.is_empty());
    match atomic_save_under(root, path, req.content.as_bytes(), expected, req.force) {
        Ok(AtomicSaveResult::Saved) => Json(json!({
            "success":true,"path":displayed.to_string_lossy(),"size":req.content.len(),"hash":digest(req.content.as_bytes())
        })).into_response(),
        Ok(AtomicSaveResult::Conflict(bytes)) => conflict_response(bytes, "File on disk was removed"),
        Err(error) => {
            let status = match error.kind() {
                io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
                io::ErrorKind::PermissionDenied => StatusCode::FORBIDDEN,
                io::ErrorKind::InvalidInput | io::ErrorKind::InvalidData => StatusCode::BAD_REQUEST,
                _ => StatusCode::INTERNAL_SERVER_ERROR,
            };
            (status,Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FilePatchReq {
    #[serde(default)]
    pub project: Option<String>,
    pub path: String,
    #[serde(default)]
    pub old_text: Option<String>,
    #[serde(default)]
    pub new_text: Option<String>,
    #[serde(default)]
    pub start_line: Option<usize>,
    #[serde(default)]
    pub end_line: Option<usize>,
    #[serde(default)]
    pub replacement: Option<String>,
}

pub async fn file_patch(State(state): State<FsState>, Json(req): Json<FilePatchReq>) -> Response {
    match tokio::task::spawn_blocking(move || {
        let path = match state.resolve_project_path(req.project.as_deref(), &req.path) {
            Ok(path) => path,
            Err(error) => return (StatusCode::BAD_REQUEST, Json(json!({"success":false,"error":error}))).into_response(),
        };
        file_patch_under(&state.projects_dir, &path, &path, req)
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(in super::super) fn file_patch_under(root: &Path, path: &Path, displayed: &Path, req: FilePatchReq) -> Response {
    let _guard = FILE_WRITES.lock().unwrap_or_else(|e| e.into_inner());
    let mut bytes = Vec::new();
    let file = match crate::services::fs_stream::open_regular(root, path) {
        Ok(file) => file,
        Err(error) => return (StatusCode::NOT_FOUND,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    };
    if let Err(error) = file.take((16 << 20) + 1).read_to_end(&mut bytes) {
        return (StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response();
    }
    if bytes.len() > 16 << 20 { return (StatusCode::PAYLOAD_TOO_LARGE,Json(json!({"success":false,"error":"file too large"}))).into_response(); }
    let content = match std::str::from_utf8(&bytes) {
        Ok(content) if !content.contains('\0') => content,
        _ => return (StatusCode::UNSUPPORTED_MEDIA_TYPE,Json(json!({"success":false,"error":"file is not UTF-8 text"}))).into_response(),
    };
    let updated = match (req.start_line,req.end_line,req.replacement,req.old_text,req.new_text) {
        (Some(start),Some(end),Some(replacement),None,None) => {
            let mut lines: Vec<&str> = content.split('\n').collect();
            if start==0 || start>end || end>lines.len() {
                return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":"invalid line range"}))).into_response();
            }
            lines.splice(start-1..end,replacement.split('\n'));
            lines.join("\n")
        }
        (None,None,None,Some(old),Some(new)) if !old.is_empty() && content.contains(&old) => content.replacen(&old,&new,1),
        (None,None,None,Some(_),Some(_)) => return (StatusCode::CONFLICT,Json(json!({"success":false,"error":"target text not found"}))).into_response(),
        _ => return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":"invalid patch parameters"}))).into_response(),
    };
    if updated.len()>16<<20 { return (StatusCode::PAYLOAD_TOO_LARGE,Json(json!({"success":false,"error":"file too large"}))).into_response(); }
    match atomic_save_under(root,path,updated.as_bytes(),Some(&digest(&bytes)),false) {
        Ok(AtomicSaveResult::Saved) => Json(json!({"success":true,"path":displayed.to_string_lossy()})).into_response(),
        Ok(AtomicSaveResult::Conflict(disk)) => conflict_response(disk,"File on disk was removed"),
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileCreateReq {
    #[serde(default)]
    pub project: Option<String>,
    pub path: String,
    #[serde(default)]
    pub is_dir: bool,
    #[serde(default)]
    pub content: Option<String>,
}

pub async fn file_create(State(state): State<FsState>, Json(req): Json<FileCreateReq>) -> Response {
    match tokio::task::spawn_blocking(move || {
        let path = match state.resolve_project_path(req.project.as_deref(), &req.path) {
            Ok(path) => path,
            Err(error) => return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":error}))).into_response(),
        };
        file_create_under(&state.projects_dir,&path,&path,req)
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(in super::super) fn file_create_under(root:&Path,path:&Path,displayed:&Path,req:FileCreateReq)->Response {
    let result = (|| -> io::Result<()> {
        let (parent,_,name) = crate::services::fs_stream::parent_and_name(root,path)?;
        let target = OsStr::from_bytes(name.as_bytes());
        if req.is_dir {
            if unsafe { libc::mkdirat(parent.as_raw_fd(),name.as_ptr(),0o755) } != 0 {
                return Err(io::Error::last_os_error());
            }
        } else {
            let mut file = crate::services::fs_stream::open_at(&parent,target,libc::O_WRONLY|libc::O_CREAT|libc::O_EXCL,0o644)?;
            file.write_all(req.content.unwrap_or_default().as_bytes())?;
            file.sync_all()?;
        }
        Ok(())
    })();
    match result {
        Ok(()) => Json(json!({"success":true,"path":displayed.to_string_lossy()})).into_response(),
        Err(error) => {
            let status = match error.kind() {
                io::ErrorKind::AlreadyExists => StatusCode::CONFLICT,
                io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
                io::ErrorKind::InvalidInput => StatusCode::BAD_REQUEST,
                io::ErrorKind::PermissionDenied => StatusCode::FORBIDDEN,
                _ => StatusCode::INTERNAL_SERVER_ERROR,
            };
            (status,Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
    }
}

#[derive(Deserialize)]
pub struct FileDeleteReq {
    #[serde(default)]
    pub project: Option<String>,
    #[serde(default)]
    pub path: Option<String>,
    #[serde(default)]
    pub paths: Vec<String>,
}

pub async fn file_delete(State(state): State<FsState>, Json(req): Json<FileDeleteReq>) -> Response {
    let mut targets=req.paths;
    if let Some(path)=req.path { targets.push(path); }
    if targets.is_empty() { return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":"missing path"}))).into_response(); }
    if targets.len()>1000 { return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":"too many paths"}))).into_response(); }
    let project = req.project.clone();
    let result=tokio::task::spawn_blocking(move || -> io::Result<()> {
        let mut budget=100_000usize;
        for target in targets {
            let path=state.resolve_project_path(project.as_deref(),&target).map_err(|e|io::Error::new(io::ErrorKind::InvalidInput,e))?;
            let (parent,_,name)=crate::services::fs_stream::parent_and_name(&state.projects_dir,&path)?;
            crate::services::fs_actions::remove_entry(&parent,OsStr::from_bytes(name.as_bytes()),0,&mut budget)?;
        }
        Ok(())
    }).await;
    match result {
        Ok(Ok(()))=>Json(json!({"success":true})).into_response(),
        Ok(Err(error))=>{
            let status=match error.kind(){io::ErrorKind::NotFound=>StatusCode::NOT_FOUND,io::ErrorKind::InvalidInput=>StatusCode::BAD_REQUEST,io::ErrorKind::PermissionDenied=>StatusCode::FORBIDDEN,io::ErrorKind::WouldBlock=>StatusCode::CONFLICT,_=>StatusCode::INTERNAL_SERVER_ERROR};
            (status,Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
        Err(error)=>(StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileRenameReq {
    #[serde(default)]
    pub project: Option<String>,
    #[serde(alias = "from", alias = "path", alias = "sourcePath")]
    pub old_path: String,
    #[serde(alias = "to", alias = "targetPath")]
    pub new_path: String,
}

pub async fn file_rename(State(state): State<FsState>, Json(req): Json<FileRenameReq>) -> Response {
    match tokio::task::spawn_blocking(move || {
        let from=match state.resolve_project_path(req.project.as_deref(),&req.old_path){Ok(p)=>p,Err(e)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":e}))).into_response()};
        let to=match state.resolve_project_path(req.project.as_deref(),&req.new_path){Ok(p)=>p,Err(e)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":e}))).into_response()};
        file_rename_under(&state.projects_dir,&from,&to,&to)
    }).await {
        Ok(response) => response,
        Err(error) => (StatusCode::INTERNAL_SERVER_ERROR, Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(in super::super) fn file_rename_under(root:&Path,from:&Path,to:&Path,displayed:&Path)->Response {
    let result=(|| -> io::Result<()> {
        let (from_parent,_,from_name)=crate::services::fs_stream::parent_and_name(root,from)?;
        let (to_parent,_,to_name)=crate::services::fs_stream::parent_and_name(root,to)?;
        if from == to {
            crate::services::fs_stream::open_at(&from_parent,OsStr::from_bytes(from_name.as_bytes()),libc::O_RDONLY|libc::O_NONBLOCK,0)?;
            return Ok(());
        }
        crate::services::fs_actions::rename_entry(&from_parent,&from_name,&to_parent,&to_name,false)
    })();
    match result {
        Ok(())=>Json(json!({"success":true,"path":displayed.to_string_lossy()})).into_response(),
        Err(error)=>{
            let status=match error.kind(){io::ErrorKind::AlreadyExists=>StatusCode::CONFLICT,io::ErrorKind::NotFound=>StatusCode::NOT_FOUND,io::ErrorKind::InvalidInput=>StatusCode::BAD_REQUEST,io::ErrorKind::PermissionDenied=>StatusCode::FORBIDDEN,_=>StatusCode::INTERNAL_SERVER_ERROR};
            (status,Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
    }
}

pub async fn file_copy(State(state): State<FsState>, Json(req): Json<FileRenameReq>) -> Response {
    let from=match state.resolve_project_path(req.project.as_deref(),&req.old_path){Ok(p)=>p,Err(e)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":e}))).into_response()};
    let to=match state.resolve_project_path(req.project.as_deref(),&req.new_path){Ok(p)=>p,Err(e)=>return (StatusCode::BAD_REQUEST,Json(json!({"success":false,"error":e}))).into_response()};
    match tokio::task::spawn_blocking(move || {
        file_copy_under(&state.projects_dir,&from,&to,&to)
    }).await {
        Ok(response)=>response,
        Err(error)=>(StatusCode::INTERNAL_SERVER_ERROR,Json(json!({"success":false,"error":error.to_string()}))).into_response(),
    }
}

pub(in super::super) fn file_copy_under(root:&Path,from:&Path,to:&Path,displayed:&Path)->Response {
    let result=(|| -> io::Result<()> {
        let (source_parent,_,source_name)=crate::services::fs_stream::parent_and_name(root,from)?;
        let source=crate::services::fs_stream::open_at(&source_parent,OsStr::from_bytes(source_name.as_bytes()),libc::O_RDONLY|libc::O_NONBLOCK,0)?;
        let metadata = source.metadata()?;
        if !metadata.is_file() && !metadata.is_dir(){return Err(io::Error::new(io::ErrorKind::InvalidInput,"unsupported source type"));}
        let (dest_parent,_,dest_name)=crate::services::fs_stream::parent_and_name(root,to)?;
        if metadata.is_dir() && crate::services::fs_actions::inside(&source,&dest_parent)? {
            return Err(io::Error::new(io::ErrorKind::InvalidInput,"cannot copy a directory into itself"));
        }
        let stage=crate::services::fs_actions::Stage::new(&dest_parent)?;
        let mut nodes=100_000usize;
        let mut bytes=8u64<<30;
        crate::services::fs_actions::copy_opened(source,&stage.dir,OsStr::new("payload"),0,&mut nodes,&mut bytes,&mut Vec::new())?;
        let payload=std::ffi::CString::new("payload").expect("static payload name");
        crate::services::fs_actions::rename_entry(&stage.dir,&payload,&dest_parent,&dest_name,false)
    })();
    match result {
        Ok(())=>Json(json!({"success":true,"path":displayed.to_string_lossy()})).into_response(),
        Err(error)=>{
            let status=match error.kind(){io::ErrorKind::AlreadyExists=>StatusCode::CONFLICT,io::ErrorKind::NotFound=>StatusCode::NOT_FOUND,io::ErrorKind::InvalidInput=>StatusCode::BAD_REQUEST,io::ErrorKind::PermissionDenied=>StatusCode::FORBIDDEN,_=>StatusCode::INTERNAL_SERVER_ERROR};
            (status,Json(json!({"success":false,"error":error.to_string()}))).into_response()
        }
    }
}
