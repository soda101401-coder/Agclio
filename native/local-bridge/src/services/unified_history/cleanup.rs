//! Profile-scoped bulk removal for the unified history store.

use super::{STORE_LOCK, SharedStoreState, ThreadIndex, read_legacy_index, reply_err,
    resolve_conversations_root, thread_file_key};
use crate::services::storage::write_json_atomic;
use axum::{
    Json,
    extract::State,
    http::HeaderMap,
    response::{IntoResponse, Response},
};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::{
    collections::HashSet,
    fs::{self, File},
    io,
    os::fd::AsRawFd,
    path::{Path, PathBuf},
    time::{Duration, UNIX_EPOCH},
};

const PENDING: &str = ".pending-cleanup.json";

#[derive(Deserialize)]
#[serde(tag = "mode", rename_all = "snake_case")]
pub(super) enum CleanupRequest {
    OlderThan { cutoff_ms: u64 },
    All,
}

#[derive(Deserialize, Serialize)]
struct CleanupPlan {
    all: bool,
    files: Vec<String>,
}

pub(super) async fn cleanup_history(
    State(state): State<SharedStoreState>,
    headers: HeaderMap,
    Json(request): Json<CleanupRequest>,
) -> Response {
    let outcome = tokio::task::spawn_blocking(move || {
        if !headers.contains_key(super::super::storage::ENV_HEADER) {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "missing cleanup profile"));
        }
        let _guard = STORE_LOCK.lock().unwrap_or_else(|e| e.into_inner());
        let root = resolve_conversations_root(&state.home_dir, &headers)?;
        let reclaimed_bytes = cleanup(&root, request)?;
        Ok(json!({ "success": true, "reclaimed_bytes": reclaimed_bytes }))
    })
    .await
    .unwrap_or_else(|err| Err(io::Error::other(err)));
    match outcome {
        Ok(value) => Json(value).into_response(),
        Err(err) => reply_err(err),
    }
}

fn thread_filename(name: &str) -> bool {
    let Some((prefix, hash)) = name.strip_suffix(".json").and_then(|stem| stem.rsplit_once('-')) else {
        return false;
    };
    !prefix.is_empty() && prefix.len() <= 24
        && prefix.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
        && hash.len() == 16 && hash.bytes().all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
}

fn open_history_directory(root: &Path) -> io::Result<File> {
    // Anchor traversal at the Bridge's data root, above agent-data/profiles/<profile>/conversations.
    let base = root.ancestors().nth(4).ok_or_else(|| io::Error::other("invalid conversation storage"))?;
    super::super::fs_actions::open_directory(base, root)
}

fn fd_path(file: &File) -> PathBuf {
    PathBuf::from(format!("/proc/self/fd/{}", file.as_raw_fd()))
}

fn open_threads(root: &File) -> io::Result<File> {
    super::super::fs_stream::open_at(root, std::ffi::OsStr::new("threads"), libc::O_RDONLY | libc::O_DIRECTORY, 0)
}

fn cleanup(root: &Path, request: CleanupRequest) -> io::Result<u64> {
    let recovered_bytes = finish_pending(root)?;
    let cutoff_ms = match request { CleanupRequest::OlderThan{cutoff_ms:0}=>return Err(io::Error::new(io::ErrorKind::InvalidInput,"invalid cleanup cutoff")), CleanupRequest::OlderThan{cutoff_ms}=>Some(cutoff_ms), CleanupRequest::All=>None };
    let root_dir = open_history_directory(root)?;
    let threads_dir = open_threads(&root_dir)?;
    let root_path = fd_path(&root_dir);
    let cutoff = match request {
        CleanupRequest::OlderThan { cutoff_ms: 0 } => {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid cleanup cutoff"));
        }
        CleanupRequest::OlderThan { cutoff_ms } => Some(UNIX_EPOCH + Duration::from_millis(cutoff_ms)),
        CleanupRequest::All => None,
    };
    // A corrupt index can be explicitly cleared. Age-based cleanup must
    // preserve it for repair rather than replace it with a partial index.
    if cutoff.is_some() {
        read_legacy_index(&root_path)?;
    }
    let mut plan = CleanupPlan { all: cutoff.is_none(), files: Vec::new() };
    for entry in fs::read_dir(fd_path(&threads_dir))? {
        let entry = entry?;
        let name = entry.file_name();
        let Some(name) = name.to_str().filter(|name| thread_filename(name)) else {
            continue;
        };
        if !entry.file_type()?.is_file() {
            continue;
        }
        let expired = match cutoff {
            None => true,
            Some(cutoff) => {
                let modified = entry.metadata()?.modified()?;
                modified > UNIX_EPOCH && modified < cutoff
            }
        };
        if expired {
            plan.files.push(name.to_owned());
        }
    }
    // Validate the old backup and deletion plan before committing the new
    // authoritative database mutation. A failed legacy cleanup after commit
    // must not be reported as though SQL deletion had rolled back.
    let db_bytes=super::db::cleanup(root,cutoff_ms)?;
    let legacy_bytes=match write_json_atomic(&root_path.join(PENDING), &plan)
        .and_then(|_|apply_pending(&root_dir)) {
        Ok(bytes)=>bytes,
        Err(error)=>{eprintln!("agclio: legacy history cleanup pending: {error}");0}
    };
    Ok(recovered_bytes.saturating_add(db_bytes).saturating_add(legacy_bytes))
}

// All callers hold STORE_LOCK. Replay only the filenames selected before
// removal. Never add unindexed files, including pre-migration rollback copies.
pub(super) fn finish_pending(root: &Path) -> io::Result<u64> {
    match fs::symlink_metadata(root.join(PENDING)) {
        Ok(_) => apply_pending(&open_history_directory(root)?),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(0),
        Err(err) => Err(err),
    }
}

fn apply_pending(root_dir: &File) -> io::Result<u64> {
    let root = fd_path(root_dir);
    let pending = root.join(PENDING);
    if !fs::symlink_metadata(&pending)?.is_file() {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid conversation cleanup plan"));
    }
    let plan: CleanupPlan = serde_json::from_slice(&fs::read(&pending)?).map_err(io::Error::other)?;
    if plan.files.iter().any(|name| !thread_filename(name)) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid conversation cleanup filename"));
    }
    let index_path = root.join("index.json");
    let mut index = if plan.all { ThreadIndex::default() } else { read_legacy_index(&root)? };
    let threads_dir = open_threads(root_dir)?;
    let threads = fd_path(&threads_dir);
    let mut reclaimed = 0u64;
    for name in plan.files {
        reclaimed = reclaimed.saturating_add(remove_file(&threads.join(name))?);
    }
    threads_dir.sync_all()?;
    if plan.all {
        reclaimed = reclaimed.saturating_add(remove_file(&index_path)?);
    } else {
        let remaining = fs::read_dir(&threads)?
            .map(|entry| entry.map(|entry| entry.file_name()))
            .collect::<io::Result<HashSet<_>>>()?;
        let before = index.threads.len();
        index.threads.retain(|thread| {
            thread_file_key(&thread.id).is_ok_and(|name| remaining.contains(std::ffi::OsStr::new(&name)))
        });
        if index.threads.len() != before {
            write_json_atomic(&index_path, &index)?;
        }
    }
    fs::remove_file(pending)?;
    root_dir.sync_all()?;
    Ok(reclaimed)
}

// Explicit per-conversation deletion must remove the matching rollback copy,
// not a same-id record owned by another provider or a multi-engine group.
pub(super) fn remove_selected_legacy(root:&Path, selected:&super::UnifiedThread) -> io::Result<()> {
    let root_dir=open_history_directory(root)?;
    let threads_dir=open_threads(&root_dir)?;
    let root=fd_path(&root_dir);
    let threads=fd_path(&threads_dir);
    let mut ids=vec![selected.id.clone()];
    if let Some(key)=&selected.native_key {
        if super::read_legacy_thread(&root,&key.conversation_id)?.is_some_and(|t|super::legacy_belongs_to(&t,key)){
            ids.push(key.conversation_id.clone());
        }
    }
    for id in &ids {
        let path=threads.join(thread_file_key(id)?);
        remove_file(&path)?;
    }
    threads_dir.sync_all()?;
    let index_path=root.join("index.json");
    if index_path.exists() {
        let mut index=read_legacy_index(&root)?;
        let before=index.threads.len();
        index.threads.retain(|t|!ids.contains(&t.id));
        if before!=index.threads.len(){write_json_atomic(&index_path,&index)?;}
    }
    root_dir.sync_all()
}

fn remove_file(path: &Path) -> io::Result<u64> {
    let size = match fs::symlink_metadata(path) {
        Ok(meta) => {
            if meta.is_file() { meta.len() } else { 0 }
        }
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(0),
        Err(err) => return Err(err),
    };
    match fs::remove_file(path) {
        Ok(()) => Ok(size),
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(0),
        Err(err) => Err(err),
    }
}


#[cfg(test)]
mod tests {
    use super::*;
    use super::super::{UnifiedThread, summarize_thread, read_index, select_thread};

    fn seed(home: &Path, profile: &str, id: &str, modified_ms: u64) -> PathBuf {
        let root = super::super::conversations_root(home, profile);
        fs::create_dir_all(root.join("threads")).unwrap();
        let thread: UnifiedThread = serde_json::from_value(json!({ "id": id, "title":id, "primary_agent":"codex" })).unwrap();
        let path = root.join("threads").join(thread_file_key(id).unwrap());
        write_json_atomic(&path,&thread).unwrap();
        let mut index=read_legacy_index(&root).unwrap();
        index.threads.push(summarize_thread(&thread));
        write_json_atomic(&root.join("index.json"),&index).unwrap();
        File::open(&path).unwrap().set_modified(UNIX_EPOCH + Duration::from_millis(modified_ms)).unwrap();
        path
    }

    #[test]
    fn prune_keeps_exact_cutoff_and_other_profiles() {
        let home = tempfile::tempdir().unwrap();
        let expired = seed(home.path(), "default", "expired", 1000);
        let retained = seed(home.path(), "default", "retained", 2000);
        let other = seed(home.path(), "other", "expired", 1000);
        let root = super::super::conversations_root(home.path(), "default");
        let size = fs::metadata(&expired).unwrap().len();
        assert!(cleanup(&root, CleanupRequest::OlderThan { cutoff_ms: 2000 }).unwrap() >= size);
        assert!(!expired.exists());
        assert!(retained.exists() && other.exists());
        let index = read_index(&root).unwrap();
        assert_eq!(index.threads.len(), 1);
        assert_eq!(index.threads[0].id, "retained");
    }

    #[test]
    fn read_finishes_interrupted_cleanup_without_indexing_old_copies() {
        let home = tempfile::tempdir().unwrap();
        let deleted = seed(home.path(), "default", "deleted", 1000);
        let pending = seed(home.path(), "default", "pending", 1000);
        let retained = seed(home.path(), "default", "retained", 2000);
        let root = super::super::conversations_root(home.path(), "default");
        let rollback = root.join("threads").join(thread_file_key("rollback").unwrap());
        fs::copy(&retained, &rollback).unwrap();
        write_json_atomic(&root.join(PENDING), &CleanupPlan {
            all: false,
            files: vec![thread_file_key("deleted").unwrap(), thread_file_key("pending").unwrap()],
        }).unwrap();
        fs::remove_file(deleted).unwrap();

        assert!(select_thread(&root, "pending", None).is_err());
        assert!(!pending.exists() && !root.join(PENDING).exists());
        let index = read_index(&root).unwrap();
        assert_eq!(index.threads.len(), 1);
        assert_eq!(index.threads[0].id, "retained");
        assert!(rollback.exists());

        cleanup(&root, CleanupRequest::All).unwrap();
        assert!(!rollback.exists() && !retained.exists() && !root.join("index.json").exists());
    }
}
