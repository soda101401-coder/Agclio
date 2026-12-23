//! Authority-bound DSH web cookies used only to reconnect the explicitly configured native endpoint.

use super::{DshDriver, DshEndpoint, DriverError, expected_cookie_name};
use sha2::{Digest, Sha256};
use std::{
    fs::{self, DirBuilder, File, OpenOptions},
    io::{self, Read, Write},
    os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
};

const MAX_COOKIE_BYTES: u64 = 8192;

pub(super) fn valid_cookie(authority: &str, cookie: &str) -> bool {
    cookie.len() as u64 <= MAX_COOKIE_BYTES
        && cookie.split_once('=').is_some_and(|(name, value)| {
            name == expected_cookie_name(authority) && !value.is_empty() && !value.contains(';')
        })
        && reqwest::header::HeaderValue::from_str(cookie).is_ok()
}

fn private_directory(path: &Path, create: bool, private: bool) -> io::Result<()> {
    if create {
        match DirBuilder::new().mode(0o700).create(path) {
            Ok(()) => {}
            Err(err) if err.kind() == io::ErrorKind::AlreadyExists => {}
            Err(err) => return Err(err),
        }
    }
    let meta = fs::symlink_metadata(path)?;
    let mode = if private { 0o077 } else { 0o022 };
    if !meta.is_dir() || meta.uid() != unsafe { libc::geteuid() } || meta.mode() & mode != 0 {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "Unsafe DSH credential directory"));
    }
    Ok(())
}

fn cookie_file(home: &Path, profile: &str, base: &str, authority: &str, create: bool) -> io::Result<PathBuf> {
    if !crate::services::storage::shared_profile(profile) {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "Invalid DSH credential profile"));
    }
    let settings = home.join(".agclio");
    private_directory(&settings, create, false)?;
    let vault = settings.join("dsh_remote_auth");
    private_directory(&vault, create, true)?;
    let profile = vault.join(profile);
    private_directory(&profile, create, true)?;
    let mut digest = Sha256::new();
    digest.update(base.as_bytes());
    digest.update([0]);
    digest.update(authority.as_bytes());
    Ok(profile.join(hex::encode(digest.finalize())))
}

fn load_cookie(home: &Path, profile: &str, base: &str, authority: &str) -> io::Result<Option<String>> {
    let open = (|| {
        let path = cookie_file(home, profile, base, authority, false)?;
        OpenOptions::new().read(true).custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK).open(path)
    })();
    let file = match open {
        Ok(file) => file,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(err) => return Err(err),
    };
    let meta = file.metadata()?;
    if !meta.is_file() || meta.uid() != unsafe { libc::geteuid() } || meta.nlink() != 1 ||
        meta.mode() & 0o077 != 0 || meta.len() > MAX_COOKIE_BYTES {
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, "Unsafe DSH credential file"));
    }
    let mut cookie = String::new();
    file.take(MAX_COOKIE_BYTES + 1).read_to_string(&mut cookie)?;
    if !valid_cookie(authority, &cookie) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "Invalid saved DSH cookie"));
    }
    Ok(Some(cookie))
}

fn store_cookie(home: &Path, profile: &str, base: &str, authority: &str, cookie: &str) -> io::Result<()> {
    if !valid_cookie(authority, cookie) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "Invalid DSH cookie"));
    }
    let path = cookie_file(home, profile, base, authority, true)?;
    let Some(parent) = path.parent() else { return Err(io::Error::other("Missing DSH credential directory")); };
    let mut temp = tempfile::NamedTempFile::new_in(parent)?;
    temp.write_all(cookie.as_bytes())?;
    temp.as_file().sync_all()?;
    temp.persist(&path).map_err(|err| err.error)?;
    File::open(parent)?.sync_all()
}

impl DshDriver {
    pub(super) async fn read_remote_cookie(&self, profile: &str, base: &str, authority: &str) -> Result<Option<String>, DriverError> {
        let Some(home) = self.store.sync().map(|sync| sync.home_dir().clone()) else { return Ok(None); };
        let (profile, base, authority) = (profile.to_owned(), base.to_owned(), authority.to_owned());
        tokio::task::spawn_blocking(move || load_cookie(&home, &profile, &base, &authority)).await
            .map_err(|_| DriverError::internal("Could not read DSH remote credentials"))?
            .map_err(|_| DriverError::internal("Could not read DSH remote credentials"))
    }

    pub(super) async fn save_remote_cookie(&self, ep: &DshEndpoint) -> Result<(), DriverError> {
        let Some(home) = self.store.sync().map(|sync| sync.home_dir().clone()) else { return Ok(()); };
        let owner = ep.transport_key();
        let Some(cookie) = self.cookies.lock().unwrap_or_else(|e| e.into_inner()).get(&owner).cloned() else { return Ok(()); };
        let endpoints = self.direct_endpoints.clone();
        let ep = ep.clone();
        tokio::task::spawn_blocking(move || {
            // A replaced generation cannot publish old authentication to disk.
            let active = endpoints.lock().unwrap_or_else(|e| e.into_inner());
            if !active.contains_key(&owner) {
                return Err(io::Error::other("DSH remote connection changed"));
            }
            store_cookie(&home, &ep.profile, &ep.base_url, &ep.authority, &cookie)
        }).await.map_err(|_| DriverError::internal("Could not save DSH remote credentials"))?
            .map_err(|_| DriverError::internal("Could not save DSH remote credentials"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn credentials_only_reopen_for_the_exact_profile_base_and_host() {
        let root = tempfile::tempdir().unwrap();
        let base = "https://example.invalid/rpc";
        let host = "engine.example.invalid:443";
        let cookie = format!("{}=fixture", expected_cookie_name(host));
        assert_eq!(load_cookie(root.path(), "work", base, host).unwrap(), None);
        store_cookie(root.path(), "work", base, host, &cookie).unwrap();
        assert_eq!(load_cookie(root.path(), "work", base, host).unwrap(), Some(cookie));
        assert_eq!(load_cookie(root.path(), "other", base, host).unwrap(), None);
        assert_eq!(load_cookie(root.path(), "work", "https://example.invalid/other", host).unwrap(), None);
        assert_eq!(load_cookie(root.path(), "work", base, "other.example.invalid").unwrap(), None);
        assert!(load_cookie(root.path(), "../other", base, host).is_err());
        let file = cookie_file(root.path(), "work", base, host, false).unwrap();
        assert_eq!(file.metadata().unwrap().mode() & 0o777, 0o600);
    }

    #[test]
    fn symlink_and_insecure_cookie_file_are_not_read() {
        use std::os::unix::{fs::PermissionsExt, fs::symlink};
        let root = tempfile::tempdir().unwrap();
        let base = "https://example.invalid";
        let host = "example.invalid";
        let path = cookie_file(root.path(), "work", base, host, true).unwrap();
        let elsewhere = root.path().join("not-a-credential");
        fs::write(&elsewhere, format!("{}=fixture", expected_cookie_name(host))).unwrap();
        symlink(&elsewhere, &path).unwrap();
        assert!(load_cookie(root.path(), "work", base, host).is_err());
        fs::remove_file(&path).unwrap();
        fs::rename(&elsewhere, &path).unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o644)).unwrap();
        assert!(load_cookie(root.path(), "work", base, host).is_err());
    }
}
