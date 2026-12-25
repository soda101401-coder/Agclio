//! Same-UID Android host package activation receipts. Not an HTTP mutation
//! endpoint: installation may finish with the bridge stopped.
use super::types::{ProviderId, valid_profile};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{fs, io::{self, Read}, path::{Path, PathBuf}};

const DIRECTORY: &str = "provider-inventory-v1";
pub(super) type Revision = Result<Option<String>, ()>;

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Receipt {
    provider: ProviderId,
    profile: Option<String>,
    runtime_id: Option<String>,
    revision: String,
}

fn filename(provider: ProviderId, profile: Option<&str>, runtime_id: Option<&str>) -> String {
    let key = format!("{}\0{}\0{}", provider.as_str(), profile.unwrap_or(""), runtime_id.unwrap_or(""));
    format!("{:x}.json", Sha256::digest(key.as_bytes()))
}

fn read(directory: &Path, provider: ProviderId, profile: Option<&str>, runtime_id: Option<&str>) -> Revision {
    let path = directory.join(filename(provider, profile, runtime_id));
    let meta = match fs::symlink_metadata(&path) {
        Ok(meta) => meta,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(_) => return Err(()),
    };
    if !meta.is_file() || meta.len() > 4096 { return Err(()); }
    let mut options = fs::OpenOptions::new();
    options.read(true);
    #[cfg(unix)] {
        use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
        if meta.uid() != unsafe { libc::geteuid() } { return Err(()); }
        options.custom_flags(libc::O_NOFOLLOW);
    }
    let mut file = options.open(path).map_err(|_| ())?;
    let opened = file.metadata().map_err(|_| ())?;
    if !opened.is_file() { return Err(()); }
    #[cfg(unix)] {
        use std::os::unix::fs::MetadataExt;
        if opened.uid() != unsafe { libc::geteuid() } { return Err(()); }
    }
    let mut bytes = Vec::new();
    file.by_ref().take(4097).read_to_end(&mut bytes).map_err(|_| ())?;
    if bytes.len() > 4096 { return Err(()); }
    let receipt: Receipt = serde_json::from_slice(&bytes).map_err(|_| ())?;
    if receipt.provider != provider || receipt.profile.as_deref() != profile || receipt.runtime_id.as_deref() != runtime_id
        || receipt.revision.len() != 32 || !receipt.revision.bytes().all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase()) {
        return Err(());
    }
    Ok(Some(receipt.revision))
}

/// No file/access for standalone/unscoped runtime. Shared package revisions
/// affect all profile caches for that runtime; profile-specific ACP registry
/// changes affect only their original logical owner. ACP physical uninstall
/// removes the shared ACP installation directory across runtime buckets.
pub(super) fn revision(home: Option<&Path>, profile: &str, provider: ProviderId, runtime_id: Option<&str>) -> Revision {
    let runtime = match runtime_id {
        Some(id) if id.starts_with("app:") => Some(id),
        None if provider == ProviderId::Acp => None,
        _ => return Ok(None),
    };
    let Some(home) = home else { return Ok(None); };
    if !valid_profile(profile) { return Err(()); }
    let directory: PathBuf = home.join(DIRECTORY);
    let meta = match fs::symlink_metadata(&directory) {
        Ok(meta) => meta,
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(_) => return Err(()),
    };
    if !meta.is_dir() { return Err(()); }
    #[cfg(unix)] {
        use std::os::unix::fs::MetadataExt;
        if meta.uid() != unsafe { libc::geteuid() } { return Err(()); }
    }
    let shared = runtime.map(|id| read(&directory, provider, None, Some(id))).transpose()?.flatten();
    let scoped = runtime.map(|id| read(&directory, provider, Some(profile), Some(id))).transpose()?.flatten();
    let global = if provider == ProviderId::Acp { read(&directory, provider, None, None)? } else { None };
    if shared.is_none() && scoped.is_none() && global.is_none() { return Ok(None); }
    Ok(Some(format!("{}:{}:{}", global.as_deref().unwrap_or("-"), shared.as_deref().unwrap_or("-"), scoped.as_deref().unwrap_or("-"))))
}

#[cfg(test)]
pub(super) fn publish_fixture(home: &Path, provider: ProviderId, profile: Option<&str>, runtime: Option<&str>, revision: &str) {
    let directory = home.join(DIRECTORY);
    fs::create_dir_all(&directory).unwrap();
    let path = directory.join(filename(provider, profile, runtime));
    crate::services::storage::write_json_atomic(&path, &Receipt {
        provider, profile: profile.map(str::to_owned), runtime_id: runtime.map(str::to_owned), revision: revision.to_owned(),
    }).unwrap();
}

/// The native component worker has finished an actual alias activation under
/// its existing deployment lock. It records the receipt before reporting job
/// success, including when Android UI / local-bridge is not alive.
pub(crate) fn record_component_activation(store: &Path, tool: &str, runtime_id: &str, operation_id: &str) -> io::Result<()> {
    let Some(provider) = ProviderId::parse(tool) else { return Ok(()); };
    if store.file_name().and_then(|name| name.to_str()) != Some("components") { return Ok(()); }
    if !runtime_id.starts_with("app:") || operation_id.is_empty() { return Err(io::Error::other("Invalid inventory owner")); }
    let home = store.parent().ok_or_else(|| io::Error::other("Missing app component parent"))?;
    let directory = home.join(DIRECTORY);
    match fs::create_dir(&directory) {
        Ok(()) => {},
        Err(err) if err.kind()==io::ErrorKind::AlreadyExists => {},
        Err(err) => return Err(err),
    }
    let metadata = fs::symlink_metadata(&directory)?;
    if !metadata.is_dir() { return Err(io::Error::other("Invalid inventory receipt directory")); }
    #[cfg(unix)] {
        use std::os::unix::fs::MetadataExt;
        if metadata.uid() != unsafe { libc::geteuid() } { return Err(io::Error::other("Invalid inventory receipt owner")); }
    }
    let revision = format!("{:x}", Sha256::digest(operation_id.as_bytes()))[..32].to_owned();
    let path = directory.join(filename(provider,None,Some(runtime_id)));
    crate::services::storage::write_json_atomic(&path, &Receipt { provider, profile: None, runtime_id: Some(runtime_id.to_owned()), revision })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn component_activation_receipt_is_exact_no_agent_for_gh_and_no_symlink_read() {
        let home=tempfile::tempdir().unwrap();
        let store=home.path().join("components"); fs::create_dir(&store).unwrap();
        assert_eq!(filename(ProviderId::Acp,Some("default"),Some("app:linux:debian")),
            "cf3dac33790e75dc904d0c0bd5f9ca20129a60d3597915a597ae2311c81846a6.json");
        record_component_activation(&store,"gh","app:termux","job-a").unwrap();
        assert!(!home.path().join(DIRECTORY).exists());
        record_component_activation(&store,"codex","app:termux","job-b").unwrap();
        assert!(revision(Some(home.path()),"default",ProviderId::Codex,Some("app:termux")).unwrap().is_some());
        assert!(revision(Some(home.path()),"work",ProviderId::Codex,Some("app:linux:debian")).unwrap().is_none());
        #[cfg(unix)] {
            let path=home.path().join(DIRECTORY).join(filename(ProviderId::Codex,None,Some("app:termux")));
            let other=home.path().join("untrusted.json"); fs::rename(&path,&other).unwrap();
            std::os::unix::fs::symlink(&other,&path).unwrap();
            assert_eq!(revision(Some(home.path()),"default",ProviderId::Codex,Some("app:termux")),Err(()));
        }
    }
}
