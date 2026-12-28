//! Profile boundaries and cancellable-request-safe storage operations.

use super::fs::atomic_save;
pub(crate) use super::mcp_memory::persistence_scope::shared_profile;
use axum::{
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    Json,
};
use serde::{de::DeserializeOwned, Serialize};
use serde_json::json;
use std::{
    collections::{hash_map::DefaultHasher, HashMap, VecDeque},
    fs::{File, Metadata},
    hash::{Hash, Hasher},
    io,
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};
use tokio::sync::RwLock;

pub(crate) const ENV_HEADER: &str = "x-agclio-persistence-environment";

pub(crate) fn resolve_profile(headers: &HeaderMap) -> io::Result<String> {
    let Some(raw) = headers.get(ENV_HEADER) else {
        return Ok("default".to_owned());
    };
    let profile = raw.to_str().ok()
        .map(|s| s.strip_prefix("shared:").unwrap_or(s))
        .filter(|s| shared_profile(s))
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "invalid shared profile"))?;
    Ok(profile.to_owned())
}

pub(super) fn reply_err(err: io::Error) -> Response {
    let status = match err.kind() {
        io::ErrorKind::InvalidInput => StatusCode::BAD_REQUEST,
        io::ErrorKind::NotFound => StatusCode::NOT_FOUND,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    };
    (status, Json(json!({ "success": false, "error": err.to_string() }))).into_response()
}

pub(crate) fn write_json_atomic<T: Serialize + ?Sized>(path: &Path, value: &T) -> io::Result<()> {
    let bytes = serde_json::to_vec_pretty(value).map_err(io::Error::other)?;
    atomic_save(path, &bytes)
}

/// A bounded set of locks avoids growing an entry for every profile ever requested.
#[derive(Clone)]
pub(super) struct ProfileLocks(Arc<[Arc<RwLock<()>>; 64]>);

impl ProfileLocks {
    pub(super) fn new() -> Self {
        Self(Arc::new(std::array::from_fn(|_| Arc::new(RwLock::new(())))))
    }

    pub(super) fn for_profile(&self, profile: &str) -> Arc<RwLock<()>> {
        let mut hash = DefaultHasher::new();
        profile.hash(&mut hash);
        self.0[hash.finish() as usize % self.0.len()].clone()
    }
}

#[derive(PartialEq, Eq)]
struct FileVersion {
    device: u64,
    inode: u64,
    size: u64,
    modified: (i64, i64),
    changed: (i64, i64),
}

impl From<Metadata> for FileVersion {
    fn from(meta: Metadata) -> Self {
        Self {
            device: meta.dev(),
            inode: meta.ino(),
            size: meta.len(),
            modified: (meta.mtime(), meta.mtime_nsec()),
            changed: (meta.ctime(), meta.ctime_nsec()),
        }
    }
}

struct CacheInner<T> {
    entries: HashMap<PathBuf, (FileVersion, Arc<T>)>,
    order: VecDeque<PathBuf>,
    bytes: u64,
}

/// Cache decoded snapshots, while the on-disk file remains authoritative.
pub(super) struct JsonCache<T> {
    inner: Mutex<CacheInner<T>>,
    max_entries: usize,
}

impl<T: DeserializeOwned> JsonCache<T> {
    pub(super) fn new(max_entries: usize) -> Self {
        Self {
            inner: Mutex::new(CacheInner { entries: HashMap::new(), order: VecDeque::new(), bytes: 0 }),
            max_entries,
        }
    }

    pub(super) fn read(&self, path: &Path) -> io::Result<Option<Arc<T>>> {
        const MAX_CACHED_BYTES: u64 = 8 * 1024 * 1024;
        let file = match File::open(path) {
            Ok(file) => file,
            Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(None),
            Err(err) => return Err(err),
        };
        let version = FileVersion::from(file.metadata()?);
        {
            let cache = self.inner.lock().unwrap_or_else(|err| err.into_inner());
            if let Some((cached, value)) = cache.entries.get(path) {
                if *cached == version {
                    return Ok(Some(value.clone()));
                }
            }
        }
        let value: Arc<T> = Arc::new(serde_json::from_reader(io::BufReader::new(file)).map_err(io::Error::other)?);
        if version.size <= MAX_CACHED_BYTES {
            let mut cache = self.inner.lock().unwrap_or_else(|err| err.into_inner());
            if let Some((previous, _)) = cache.entries.remove(path) {
                cache.bytes -= previous.size;
                cache.order.retain(|entry| entry.as_path() != path);
            }
            while cache.entries.len() >= self.max_entries || cache.bytes + version.size > MAX_CACHED_BYTES {
                let Some(evicted) = cache.order.pop_front() else { break };
                if let Some((previous, _)) = cache.entries.remove(&evicted) {
                    cache.bytes -= previous.size;
                }
            }
            cache.bytes += version.size;
            cache.order.push_back(path.to_owned());
            cache.entries.insert(path.to_owned(), (version, value.clone()));
        }
        Ok(Some(value))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cache_observes_replacements_and_deletions() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("data.json");
        let cache = JsonCache::<u64>::new(2);
        write_json_atomic(&path, &11).unwrap();
        assert_eq!(*cache.read(&path).unwrap().unwrap(), 11);
        write_json_atomic(&path, &22).unwrap();
        assert_eq!(*cache.read(&path).unwrap().unwrap(), 22);
        std::fs::remove_file(&path).unwrap();
        assert!(cache.read(&path).unwrap().is_none());
    }
}
