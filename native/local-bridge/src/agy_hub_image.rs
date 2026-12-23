//! Stage a verified, private Hub executable without rewriting the shared CLI.
//! Only direct ELF binaries are supported by this preparation. Runtime launch
//! adapters must resolve and validate their own launcher/loader companion.
use crate::agy_hub::{framed_header, is_framed_header, DEFAULT_CSRF_HEADER};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Read, Write},
    os::unix::{
        fs::{MetadataExt, OpenOptionsExt, PermissionsExt},
        io::AsRawFd,
    },
    path::{Path, PathBuf},
};

const MAX_IMAGE: u64 = 512 * 1024 * 1024;
const STREAM_CHUNK: usize = 256 * 1024;
const HEADER_LEN: usize = 20;
const ACTIVE_MARKER: &str = "hub-active.marker";
const IMAGE_META: &str = "agy-hub.meta";

#[derive(Serialize, Deserialize)]
struct ImageMeta {
    source_path: String,
    source_sha256: String,
    framed_token: String,
    source_dev: u64,
    source_ino: u64,
    source_size: u64,
    source_mtime_sec: i64,
    source_mtime_nsec: i64,
    image_dev: u64,
    image_ino: u64,
    image_size: u64,
    image_mtime_sec: i64,
    image_mtime_nsec: i64,
}

fn private_directory(dir: &Path) -> io::Result<()> {
    let meta = fs::symlink_metadata(dir)?;
    if !dir.is_absolute() || dir.canonicalize()? != dir || !meta.is_dir()
        || meta.uid() != unsafe { libc::geteuid() } || meta.mode() & 0o077 != 0 {
        return Err(io::Error::other("Hub staging directory is not private"));
    }
    Ok(())
}

/// Stable OS lock shared with updated app-managed Termux Go processes.
/// Keep the file (not just its path) until the owned supervisor is reaped.
pub(crate) struct HubLease(File);

impl HubLease {
    pub(crate) fn acquire(dir: &Path) -> io::Result<Self> {
        private_directory(dir)?;
        let file = OpenOptions::new().read(true).write(true).create(true)
            .mode(0o600).custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(dir.join("hub-owner.lock"))?;
        let meta = file.metadata()?;
        if !meta.is_file() || meta.uid() != unsafe { libc::geteuid() }
            || meta.mode() & 0o077 != 0 || meta.nlink() != 1 {
            return Err(io::Error::other("Invalid Hub owner lock"));
        }
        if unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(Self(file))
    }
}

/// The source is never modified. A dedicated private staging directory must
/// be supplied by the runtime/component adapter. The digest is calculated
/// here when staging the image; callers may supply an expected digest.
pub(crate) struct PrivateHubImage {
    path: PathBuf,
    active_marker: PathBuf,
    remove_on_drop: bool,
    owner_marker: Option<PathBuf>,
    reused: bool,
    source_sha256: String,
}

fn write_active_marker(path: &Path, content: &[u8]) -> io::Result<()> {
    match fs::symlink_metadata(path) {
        Ok(existing) if existing.is_file() => {
            let _ = fs::remove_file(path);
        }
        Ok(_) => return Err(io::Error::other("Hub active marker is not a regular file")),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => return Err(e),
    }
    let mut file = OpenOptions::new().write(true).create_new(true)
        .mode(0o600).custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC).open(path)?;
    file.write_all(content)?;
    file.sync_all()?;
    Ok(())
}

fn try_reuse_cached(
    source: &Path, source_meta: &fs::Metadata, expected_sha256: &str,
    destination: &Path, token: &str,
) -> Option<(PathBuf, String)> {
    let path = destination.join("agy-hub");
    let meta_path = destination.join(IMAGE_META);
    let uid = unsafe { libc::geteuid() };
    let img_meta = fs::symlink_metadata(&path).ok()?;
    if !img_meta.is_file() || img_meta.uid() != uid || (img_meta.mode() & 0o777) != 0o700
        || img_meta.nlink() != 1 || img_meta.len() != source_meta.len() {
        return None;
    }
    let meta_file = OpenOptions::new().read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC).open(&meta_path).ok()?;
    let mf_meta = meta_file.metadata().ok()?;
    if !mf_meta.is_file() || mf_meta.uid() != uid || (mf_meta.mode() & 0o077) != 0
        || mf_meta.len() > 8192 {
        return None;
    }
    let mut raw = Vec::new();
    meta_file.take(8193).read_to_end(&mut raw).ok()?;
    let saved: ImageMeta = serde_json::from_slice(&raw).ok()?;
    if saved.source_path == source.to_string_lossy()
        && (expected_sha256.is_empty() || saved.source_sha256.eq_ignore_ascii_case(expected_sha256))
        && saved.framed_token == token
        && saved.source_dev == source_meta.dev()
        && saved.source_ino == source_meta.ino()
        && saved.source_size == source_meta.len()
        && saved.source_mtime_sec == source_meta.mtime()
        && saved.source_mtime_nsec == source_meta.mtime_nsec()
        && saved.image_dev == img_meta.dev()
        && saved.image_ino == img_meta.ino()
        && saved.image_size == img_meta.len()
        && saved.image_mtime_sec == img_meta.mtime()
        && saved.image_mtime_nsec == img_meta.mtime_nsec()
    {
        Some((path, saved.source_sha256))
    } else {
        None
    }
}

impl PrivateHubImage {
    pub(crate) fn has_active_marker(dir: &Path) -> io::Result<bool> {
        match fs::symlink_metadata(dir.join(ACTIVE_MARKER)) {
            Ok(_) => Ok(true),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
            Err(e) => Err(e),
        }
    }

    pub(crate) fn prepare(
        source: &Path, expected_sha256: &str, destination: &Path, token: &str,
        _lease: &HubLease,
    ) -> io::Result<Self> {
        private_directory(destination)?;
        if !source.is_absolute() || source.canonicalize()? != source
            || (!expected_sha256.is_empty() && (expected_sha256.len() != 64
            || !expected_sha256.bytes().all(|b| b.is_ascii_hexdigit()))) {
            return Err(io::Error::other("Invalid Hub binary identity"));
        }
        let mut input = OpenOptions::new().read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC).open(source)?;
        let meta = input.metadata()?;
        if !meta.is_file() || meta.len() > MAX_IMAGE || meta.mode() & 0o111 == 0 {
            return Err(io::Error::other("Unsupported Hub executable"));
        }
        let active_marker = destination.join(ACTIVE_MARKER);
        if let Some((cached_path, source_sha256)) = try_reuse_cached(source, &meta, expected_sha256, destination, token) {
            write_active_marker(&active_marker, b"active")?;
            return Ok(Self {
                path: cached_path,
                active_marker,
                remove_on_drop: true,
                owner_marker: None,
                reused: true,
                source_sha256,
            });
        }
        let desired = framed_header(token)?;
        // HubLease already guarantees exclusive ownership across processes.
        // Stream-hash, patch CSRF header anchors in fixed chunks, chmod 0700, sync once, then rename.
        let path = destination.join("agy-hub");
        let tmp_path = destination.join(".agy-hub.tmp");
        let meta_path = destination.join(IMAGE_META);
        let meta_tmp_path = destination.join(".agy-hub.meta.tmp");
        let _ = fs::remove_file(&tmp_path);
        let _ = fs::remove_file(&meta_tmp_path);
        match fs::symlink_metadata(&path) {
            Ok(existing) if existing.is_file() => {}
            Ok(_) => return Err(io::Error::other("Hub staging target is not a regular file")),
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
        let mut output = OpenOptions::new().write(true).create_new(true)
            .mode(0o600).custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC).open(&tmp_path)?;
        let result = (|| {
            let mut hasher = Sha256::new();
            let mut buf = vec![0u8; STREAM_CHUNK + (HEADER_LEN - 1)];
            let mut carry = 0usize;
            let mut scan_from = 0usize;
            let mut total_read = 0u64;
            let mut magic = [0u8; 4];
            let mut magic_len = 0usize;
            let mut old_anchor: Option<[u8; HEADER_LEN]> = None;

            loop {
                let n = input.read(&mut buf[carry..carry + STREAM_CHUNK])?;
                let eof = n == 0;
                if n > 0 {
                    total_read = total_read.saturating_add(n as u64);
                    if total_read > MAX_IMAGE {
                        return Err(io::Error::other("Hub binary content or digest changed"));
                    }
                    let chunk = &buf[carry..carry + n];
                    hasher.update(chunk);
                    if magic_len < 4 {
                        let take = (4 - magic_len).min(chunk.len());
                        magic[magic_len..magic_len + take].copy_from_slice(&chunk[..take]);
                        magic_len += take;
                    }
                }
                let total = carry + n;
                let flush_len = if eof { total } else { total.saturating_sub(HEADER_LEN - 1) };
                let mut pos = scan_from;
                let mut last_match_end = scan_from;
                while pos < flush_len && pos + HEADER_LEN <= total {
                    if let Some(rel) = memchr::memmem::find(&buf[pos..total], b"x-") {
                        let start = pos + rel;
                        if start >= flush_len || start + HEADER_LEN > total {
                            break;
                        }
                        let candidate = &buf[start..start + HEADER_LEN];
                        if candidate == DEFAULT_CSRF_HEADER || is_framed_header(candidate) {
                            let current: [u8; HEADER_LEN] = candidate.try_into().expect("fixed-size header");
                            match old_anchor {
                                Some(previous) if previous != current => {
                                    return Err(io::Error::other("Ambiguous Hub CSRF header anchors"));
                                }
                                None => old_anchor = Some(current),
                                _ => {}
                            }
                            if current != desired {
                                buf[start..start + HEADER_LEN].copy_from_slice(&desired);
                            }
                            pos = start + HEADER_LEN;
                            last_match_end = pos;
                        } else {
                            pos = start + 1;
                        }
                    } else {
                        break;
                    }
                }
                if flush_len > 0 {
                    output.write_all(&buf[..flush_len])?;
                }
                if eof {
                    break;
                }
                let rem = total - flush_len;
                buf.copy_within(flush_len..total, 0);
                carry = rem;
                scan_from = last_match_end.saturating_sub(flush_len);
            }

            let source_sha256 = hex::encode(hasher.finalize());
            if total_read != meta.len()
                || magic_len < 4
                || &magic != b"\x7fELF"
                || (!expected_sha256.is_empty() && !source_sha256.eq_ignore_ascii_case(expected_sha256))
            {
                return Err(io::Error::other("Hub binary content or digest changed"));
            }
            if old_anchor.is_none() {
                return Err(io::Error::other("Hub CSRF header anchor not found"));
            }
            output.set_permissions(fs::Permissions::from_mode(0o700))?;
            output.sync_all()?;
            let img_meta = output.metadata()?;
            drop(output);
            fs::rename(&tmp_path, &path)?;
            let saved = ImageMeta {
                source_path: source.to_string_lossy().into_owned(),
                source_sha256: source_sha256.clone(),
                framed_token: token.to_owned(),
                source_dev: meta.dev(),
                source_ino: meta.ino(),
                source_size: meta.len(),
                source_mtime_sec: meta.mtime(),
                source_mtime_nsec: meta.mtime_nsec(),
                image_dev: img_meta.dev(),
                image_ino: img_meta.ino(),
                image_size: img_meta.len(),
                image_mtime_sec: img_meta.mtime(),
                image_mtime_nsec: img_meta.mtime_nsec(),
            };
            let encoded = serde_json::to_vec(&saved).map_err(io::Error::other)?;
            let mut mf = OpenOptions::new().write(true).create_new(true)
                .mode(0o600).custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC).open(&meta_tmp_path)?;
            mf.write_all(&encoded)?;
            mf.sync_all()?;
            drop(mf);
            fs::rename(&meta_tmp_path, &meta_path)?;
            write_active_marker(&active_marker, b"active")?;
            File::open(destination)?.sync_all()?;
            Ok::<String, io::Error>(source_sha256)
        })();
        let source_sha256 = match result {
            Ok(digest) => digest,
            Err(error) => {
                let _ = fs::remove_file(&tmp_path);
                let _ = fs::remove_file(&meta_tmp_path);
                let _ = fs::remove_file(&active_marker);
                return Err(error);
            }
        };
        Ok(Self { path, active_marker, remove_on_drop: true, owner_marker: None, reused: false, source_sha256 })
    }

    /// The guest binary is a distinct private copy inside its rootfs. The
    /// same stable owner directory keeps a durable blocker for both backends.
    pub(crate) fn prepare_guest(
        source: &Path, digest: &str, destination: &Path, owner: &Path,
        token: &str, execution_id: &str, lease: &HubLease,
    ) -> io::Result<Self> {
        private_directory(owner)?;
        private_directory(destination)?;
        let marker = owner.join(ACTIVE_MARKER);
        write_active_marker(&marker, execution_id.as_bytes())?;
        File::open(owner)?.sync_all()?;
        let result = (|| {
            let mut image = Self::prepare(source, digest, destination, token, lease)?;
            image.owner_marker = Some(marker.clone());
            Ok::<_, io::Error>(image)
        })();
        if result.is_err() {
            let _ = fs::remove_file(&marker);
        }
        result
    }

    pub(crate) fn path(&self) -> &Path { &self.path }
    pub(crate) fn cache_hit(&self) -> bool { self.reused }
    pub(crate) fn source_sha256(&self) -> &str { &self.source_sha256 }

    // Keep a durable blocker after an unconfirmed tree exit. Neither Go nor
    // Rust may silently reuse the image or start a competing Hub.
    pub(crate) fn preserve_on_failure(&mut self) { self.remove_on_drop = false; }
}

impl Drop for PrivateHubImage {
    fn drop(&mut self) {
        if self.remove_on_drop {
            // Remove active markers on clean shutdown while retaining the verified
            // private Hub binary + metadata for fast reuse on subsequent starts.
            let _ = fs::remove_file(&self.active_marker);
            if let Some(marker) = &self.owner_marker { let _ = fs::remove_file(marker); }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lock_excludes_other_rust_owners_and_releases_on_drop() {
        let dir = tempfile::tempdir().unwrap();
        fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o700)).unwrap();
        let lease = HubLease::acquire(dir.path()).unwrap();
        assert!(HubLease::acquire(dir.path()).is_err());
        drop(lease);
        assert!(HubLease::acquire(dir.path()).is_ok());
    }

    #[test]
    fn private_image_checks_digest_reuses_verified_cache_and_preserves_shared_source() {
        let dir = tempfile::tempdir().unwrap();
        fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o700)).unwrap();
        let source = dir.path().join("shared-agy");
        let original = b"\x7fELF test x-codeium-csrf-token";
        fs::write(&source, original).unwrap();
        fs::set_permissions(&source, fs::Permissions::from_mode(0o700)).unwrap();
        let lease = HubLease::acquire(dir.path()).unwrap();
        assert!(PrivateHubImage::prepare(&source, &"0".repeat(64),
            dir.path(), "abcdefghijkl", &lease).is_err());
        let digest = hex::encode(Sha256::digest(original));
        let image = PrivateHubImage::prepare(&source, "",
            dir.path(), "abcdefghijkl", &lease).unwrap();
        assert_eq!(image.source_sha256(), digest);
        assert!(!image.cache_hit());
        assert!(PrivateHubImage::has_active_marker(dir.path()).unwrap());
        let path = image.path().to_owned();
        assert_eq!(fs::read(&source).unwrap(), original);
        assert!(fs::read(&path).unwrap().windows(20)
            .any(|v| v == b"x-agabcdefghijkl_9qx"));
        drop(image);
        assert!(!PrivateHubImage::has_active_marker(dir.path()).unwrap());
        assert!(path.exists());
        // Second prepare with identical source + token reuses verified private image.
        let reused = PrivateHubImage::prepare(&source, "",
            dir.path(), "abcdefghijkl", &lease).unwrap();
        assert_eq!(reused.source_sha256(), digest);
        assert!(reused.cache_hit());
        drop(reused);
        // Rotating framed token invalidates cache and re-stages.
        let rotated = PrivateHubImage::prepare(&source, &digest,
            dir.path(), "123456789abc", &lease).unwrap();
        assert!(!rotated.cache_hit());
        assert!(fs::read(&path).unwrap().windows(20)
            .any(|v| v == b"x-ag123456789abc_9qx"));
        drop(rotated);
        assert!(!PrivateHubImage::has_active_marker(dir.path()).unwrap());
    }

    #[test]
    fn streaming_patch_handles_anchor_across_chunk_boundary() {
        let dir = tempfile::tempdir().unwrap();
        fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o700)).unwrap();
        let source = dir.path().join("boundary-agy");
        let mut original = vec![b'A'; STREAM_CHUNK + 64];
        original[..4].copy_from_slice(b"\x7fELF");
        let split = STREAM_CHUNK - 10;
        original[split..split + HEADER_LEN].copy_from_slice(DEFAULT_CSRF_HEADER);
        fs::write(&source, &original).unwrap();
        fs::set_permissions(&source, fs::Permissions::from_mode(0o700)).unwrap();
        let lease = HubLease::acquire(dir.path()).unwrap();
        let expected_digest = hex::encode(Sha256::digest(&original));
        let image = PrivateHubImage::prepare(&source, &expected_digest, dir.path(), "abcdefghijkl", &lease).unwrap();
        let patched = fs::read(image.path()).unwrap();
        assert_eq!(patched.len(), original.len());
        assert_eq!(&patched[split..split + HEADER_LEN], b"x-agabcdefghijkl_9qx");
    }
}
