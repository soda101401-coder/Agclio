//! Stage a verified, private Hub executable without rewriting the shared CLI.
//! Only direct ELF binaries are supported by this preparation. Runtime launch
//! adapters must resolve and validate their own launcher/loader companion.
use crate::agy_hub::prepare_framed_header;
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
/// be supplied by the runtime/component adapter, together with the verified
/// digest of the exact installed binary. Do not apply to a shell launcher.
pub(crate) struct PrivateHubImage {
    path: PathBuf,
    remove_on_drop: bool,
    owner_marker: Option<PathBuf>,
}

impl PrivateHubImage {
    pub(crate) fn prepare(
        source: &Path, expected_sha256: &str, destination: &Path, token: &str,
        _lease: &HubLease,
    ) -> io::Result<Self> {
        private_directory(destination)?;
        if !source.is_absolute() || source.canonicalize()? != source
            || expected_sha256.len() != 64
            || !expected_sha256.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(io::Error::other("Invalid Hub binary identity"));
        }
        let mut input = OpenOptions::new().read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC).open(source)?;
        let meta = input.metadata()?;
        if !meta.is_file() || meta.len() > MAX_IMAGE || meta.mode() & 0o111 == 0 {
            return Err(io::Error::other("Unsupported Hub executable"));
        }
        let mut bytes = Vec::new();
        (&mut input).take(MAX_IMAGE + 1).read_to_end(&mut bytes)?;
        if bytes.len() as u64 != meta.len() || !bytes.starts_with(b"\x7fELF")
            || !hex::encode(Sha256::digest(&bytes)).eq_ignore_ascii_case(expected_sha256) {
            return Err(io::Error::other("Hub binary content or digest changed"));
        }
        prepare_framed_header(&mut bytes, token)?;
        // HubLease already guarantees exclusive ownership across processes.
        // Safely clear a stale regular image left behind by a prior crash/kill
        // (refusing symlinks or directories) before staging the fresh binary.
        let path = destination.join("agy-hub");
        match fs::symlink_metadata(&path) {
            Ok(existing) if existing.is_file() => {
                let _ = fs::remove_file(&path);
            }
            Ok(_) => return Err(io::Error::other("Hub staging target is not a regular file")),
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
        let mut output = OpenOptions::new().write(true).create_new(true)
            .mode(0o600).custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC).open(&path)?;
        let result = (|| {
            output.write_all(&bytes)?;
            output.sync_all()?;
            output.set_permissions(fs::Permissions::from_mode(0o700))?;
            output.sync_all()?;
            File::open(destination)?.sync_all()?;
            Ok::<(), io::Error>(())
        })();
        if let Err(error) = result {
            let _ = fs::remove_file(&path);
            return Err(error);
        }
        Ok(Self { path, remove_on_drop: true, owner_marker: None })
    }

    /// The guest binary is a distinct private copy inside its rootfs. The
    /// same stable owner directory keeps a durable blocker for both backends.
    pub(crate) fn prepare_guest(
        source: &Path, digest: &str, destination: &Path, owner: &Path,
        token: &str, execution_id: &str, lease: &HubLease,
    ) -> io::Result<Self> {
        private_directory(owner)?;
        private_directory(destination)?;
        let marker = owner.join("agy-hub");
        match fs::symlink_metadata(&marker) {
            Ok(existing) if existing.is_file() => {
                let _ = fs::remove_file(&marker);
            }
            Ok(_) => return Err(io::Error::other("Hub owner marker is not a regular file")),
            Err(e) if e.kind() == io::ErrorKind::NotFound => {}
            Err(e) => return Err(e),
        }
        let mut file = OpenOptions::new().write(true).create_new(true)
            .mode(0o600).custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC).open(&marker)?;
        let result = (|| {
            file.write_all(execution_id.as_bytes())?;
            file.sync_all()?;
            File::open(owner)?.sync_all()?;
            let mut image = Self::prepare(source, digest, destination, token, lease)?;
            image.owner_marker = Some(marker.clone());
            Ok::<_, io::Error>(image)
        })();
        // No process was launched here. A pre-existing guest file remains a
        // blocker; do not remove a marker if such a file was encountered.
        if result.is_err() && !destination.join("agy-hub").try_exists().unwrap_or(true) {
            let _ = fs::remove_file(&marker);
        }
        result
    }

    pub(crate) fn path(&self) -> &Path { &self.path }

    // Keep a durable blocker after an unconfirmed tree exit. Neither Go nor
    // Rust may silently reuse the image or start a competing Hub.
    pub(crate) fn preserve_on_failure(&mut self) { self.remove_on_drop = false; }
}

impl Drop for PrivateHubImage {
    fn drop(&mut self) {
        if self.remove_on_drop {
            // Only clear the shared owner marker after the image is removed.
            if fs::remove_file(&self.path).is_ok() {
                if let Some(marker) = &self.owner_marker { let _ = fs::remove_file(marker); }
            }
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
    fn private_image_checks_digest_and_preserves_shared_source() {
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
        let image = PrivateHubImage::prepare(&source, &digest,
            dir.path(), "abcdefghijkl", &lease).unwrap();
        let path = image.path().to_owned();
        assert_eq!(fs::read(&source).unwrap(), original);
        assert!(fs::read(&path).unwrap().windows(20)
            .any(|v| v == b"x-agabcdefghijkl_9qx"));
        // Stale regular image can be safely replaced while exclusive HubLease is held.
        let replaced = PrivateHubImage::prepare(&source, &digest,
            dir.path(), "abcdefghijkl", &lease).unwrap();
        drop(image);
        drop(replaced);
        assert!(!path.exists());
    }
}
