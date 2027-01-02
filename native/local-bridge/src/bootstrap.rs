//! Versioned, private Android host bootstrap. No UI settings or provider processes.
use crate::session_runtime::types::ProviderId;
use serde::Deserialize;
use std::{
    env, fs::{File, OpenOptions}, io::{self, Read},
    os::{fd::AsRawFd, unix::fs::{MetadataExt, OpenOptionsExt}}, path::{Path, PathBuf}, sync::OnceLock,
};

pub(crate) const ARG: &str = "--android-bootstrap";
pub(crate) const CAPABILITY: &str = "android-bootstrap-v1";
pub(crate) const OWNER_CAPABILITY: &str = "android-bridge-single-owner-v1";
const MAX_CONTRACT: u64 = 16 * 1024;
static ANDROID: OnceLock<InstalledAndroid> = OnceLock::new();

struct InstalledAndroid {
    config: AndroidBootstrap,
    // The lease belongs to the native bridge, not a UI activity or IPC client.
    // It is never unlinked while live or passed to a provider child.
    _process_owner: File,
}

#[derive(Clone, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct ProviderSeed {
    pub chosen: bool,
    pub enabled: Vec<ProviderId>,
    pub selectable: Vec<ProviderId>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct AndroidBootstrap {
    version: u32,
    pub owner_generation: String,
    pub files_dir: PathBuf,
    cache_dir: PathBuf,
    no_backup_dir: PathBuf,
    native_library_dir: PathBuf,
    runtime_core: PathBuf,
    pub bridge_token_file: PathBuf,
    host_control_file: PathBuf,
    provider_selection: ProviderSeed,
}

fn invalid(message: &'static str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

fn open_private(path: &Path, limit: u64) -> io::Result<File> {
    if !path.is_absolute() {
        return Err(invalid("Android bootstrap requires absolute private files"));
    }
    // Do not follow links or block opening an unexpected FIFO.
    let file = OpenOptions::new().read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.uid() != unsafe { libc::geteuid() } || meta.mode() & 0o077 != 0
        || meta.nlink() != 1 || meta.len() > limit {
        return Err(invalid("Invalid Android bootstrap private file"));
    }
    Ok(file)
}

impl AndroidBootstrap {
    fn read(path: &Path) -> io::Result<Self> {
        let mut data = Vec::new();
        open_private(path, MAX_CONTRACT)?.take(MAX_CONTRACT + 1).read_to_end(&mut data)?;
        if data.len() as u64 > MAX_CONTRACT {
            return Err(invalid("Android bootstrap is too large"));
        }
        let config: Self = serde_json::from_slice(&data)
            .map_err(|_| invalid("Invalid Android bootstrap data"))?;
        if config.version != 1 || config.owner_generation.len() != 32
            || !config.owner_generation.bytes().all(|byte| byte.is_ascii_hexdigit()) {
            return Err(invalid("Unsupported Android bootstrap version or generation"));
        }
        for dir in [&config.files_dir, &config.cache_dir, &config.no_backup_dir, &config.native_library_dir] {
            if !dir.is_absolute() || !dir.is_dir() || dir.canonicalize()? != *dir {
                return Err(invalid("Invalid Android bootstrap root directory"));
            }
        }
        for file in [path, &config.bridge_token_file, &config.host_control_file] {
            if file.parent() != Some(config.cache_dir.as_path()) {
                return Err(invalid("Android bootstrap files must be in private cache"));
            }
            open_private(file, MAX_CONTRACT)?;
        }
        if config.bridge_token_file == config.host_control_file
            || config.bridge_token_file == path || config.host_control_file == path {
            return Err(invalid("Android bootstrap credentials must be separate files"));
        }
        if config.runtime_core.parent() != Some(config.native_library_dir.as_path())
            || config.runtime_core.file_name().and_then(|n| n.to_str()) != Some("libagclio_runtime_core.so")
            || !config.runtime_core.is_file() || config.runtime_core.canonicalize()? != config.runtime_core {
            return Err(invalid("Android Runtime Core must come from installed native libraries"));
        }
        let projects = config.projects_dir();
        if !projects.is_dir() || projects.canonicalize()? != projects {
            return Err(invalid("Android projects directory must not be redirected"));
        }
        Ok(config)
    }

    pub fn projects_dir(&self) -> PathBuf { self.files_dir.join("home/projects") }
    pub fn components_dir(&self) -> PathBuf { self.files_dir.join("components") }
    pub fn unix_socket_path(&self) -> PathBuf {
        let short_gen = &self.owner_generation[..self.owner_generation.len().min(12)];
        self.cache_dir.join(format!("agclio-bridge-{short_gen}.sock"))
    }
}

fn claim_process_owner(config: &AndroidBootstrap) -> io::Result<File> {
    let path = config.no_backup_dir.join("local-bridge-owner-v1.lock");
    let file = OpenOptions::new().read(true).write(true).create(true).mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK)
        .open(&path)?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.uid() != unsafe { libc::geteuid() }
        || meta.mode() & 0o077 != 0 || meta.nlink() != 1 {
        return Err(invalid("Invalid private Android bridge owner lock"));
    }
    let ret = unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) };
    if ret != 0 {
        let err = io::Error::last_os_error();
        return if err.kind() == io::ErrorKind::WouldBlock {
            Err(io::Error::new(io::ErrorKind::AlreadyExists,
                "Another native Android local bridge already owns this app installation"))
        } else { Err(err) };
    }
    let current = std::fs::symlink_metadata(&path)?;
    if !current.is_file() || current.dev() != meta.dev() || current.ino() != meta.ino()
        || current.nlink() != 1 {
        return Err(invalid("Android bridge owner lock changed during startup"));
    }
    Ok(file)
}

pub(crate) fn install(path: &Path) -> io::Result<()> {
    let config = AndroidBootstrap::read(path)?;
    let process_owner = claim_process_owner(&config)?;
    ANDROID.set(InstalledAndroid { config, _process_owner: process_owner })
        .map_err(|_| invalid("Android bootstrap already installed"))
}

pub(crate) fn android() -> Option<&'static AndroidBootstrap> { ANDROID.get().map(|active| &active.config) }

pub(crate) fn runtime_core() -> Option<PathBuf> {
    android().map(|c| c.runtime_core.clone())
        .or_else(|| env::var_os("AGCLIO_RUNTIME_CORE").map(PathBuf::from))
}

pub(crate) fn host_control_file() -> Option<PathBuf> {
    android().map(|c| c.host_control_file.clone())
        .or_else(|| env::var_os("AGCLIO_HOST_CONTROL_FILE").map(PathBuf::from))
}

/// The app-private verified bootstrap is the only source of this statistics location.
pub(crate) fn usage_statistics_no_backup() -> Option<PathBuf> {
    android().map(|config| config.no_backup_dir.clone())
}

pub(crate) fn persistence_lease_root() -> Option<PathBuf> {
    android().map(|c| c.no_backup_dir.join("linux-environment-leases-v1"))
        .or_else(|| env::var_os("AGCLIO_PERSISTENCE_LEASE_ROOT").map(PathBuf::from))
}

pub(crate) fn shared_mcp_catalog() -> Option<PathBuf> {
    android().map(|c| c.no_backup_dir.join("shared-mcp.json"))
        .or_else(|| env::var_os("AGCLIO_SHARED_MCP_CATALOG").map(PathBuf::from))
}

pub(crate) fn agy_preview_dir() -> Option<PathBuf> {
    android().map(|c| c.files_dir.join("agy-hub-preview"))
        .or_else(|| env::var_os("AGCLIO_AGY_HUB_PREVIEW_DIR").map(PathBuf::from))
}

pub(crate) fn provider_seed() -> Option<ProviderSeed> {
    android().map(|c| c.provider_selection.clone())
        .or_else(|| env::var("AGCLIO_PROVIDER_SELECTION_SEED").ok().and_then(|raw| serde_json::from_str(&raw).ok()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::fs;

    fn fixture() -> (tempfile::TempDir, PathBuf, serde_json::Value) {
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path().canonicalize().unwrap();
        let cache = root.join("cache");
        let files = root.join("files");
        let backup = root.join("no_backup");
        let lib = root.join("lib");
        for dir in [files.join("home/projects"), cache.clone(), backup.clone(), lib.clone()] {
            fs::create_dir_all(dir).unwrap();
        }
        let core = lib.join("libagclio_runtime_core.so");
        fs::write(&core, "").unwrap();
        let token = cache.join("token");
        let host = cache.join("host");
        for file in [&token, &host] {
            OpenOptions::new().write(true).create_new(true).mode(0o600).open(file).unwrap();
        }
        (temp, cache.join("launch.json"), json!({
            "version":1, "ownerGeneration":"a".repeat(32), "filesDir":files,
            "cacheDir":cache, "noBackupDir":backup, "nativeLibraryDir":lib,
            "runtimeCore":core, "bridgeTokenFile":token, "hostControlFile":host,
            "providerSelection":{"chosen":false,"enabled":[],"selectable":["codex"]},
        }))
    }

    fn write(path: &Path, config: &serde_json::Value) {
        use std::io::Write;
        let mut file = OpenOptions::new().write(true).create(true).truncate(true).mode(0o600).open(path).unwrap();
        file.write_all(config.to_string().as_bytes()).unwrap();
    }

    #[test]
    fn android_bootstrap_accepts_only_this_version_and_private_paths() {
        let (tmp, path, mut config) = fixture();
        write(&path, &config);
        assert_eq!(AndroidBootstrap::read(&path).unwrap().projects_dir(),
            tmp.path().canonicalize().unwrap().join("files/home/projects"));
        config["version"] = json!(2);
        write(&path, &config);
        assert!(AndroidBootstrap::read(&path).is_err());
        config["version"] = json!(1);
        config["hostControlFile"] = json!(tmp.path().join("outside"));
        write(&path, &config);
        assert!(AndroidBootstrap::read(&path).is_err());
    }

    #[test]
    fn android_bridge_ownership_is_exclusive_per_installation_until_close() {
        let (_first, path, config) = fixture();
        write(&path, &config);
        let installed = AndroidBootstrap::read(&path).unwrap();
        let owner = claim_process_owner(&installed).unwrap();
        let flags = unsafe { libc::fcntl(owner.as_raw_fd(), libc::F_GETFD) };
        assert_ne!(flags & libc::FD_CLOEXEC, 0, "Provider processes cannot inherit ownership");
        assert_eq!(claim_process_owner(&installed).unwrap_err().kind(), io::ErrorKind::AlreadyExists);

        let (_second, other_path, other_config) = fixture();
        write(&other_path, &other_config);
        let other = claim_process_owner(&AndroidBootstrap::read(&other_path).unwrap()).unwrap();
        drop(owner);
        assert!(claim_process_owner(&installed).is_ok());
        drop(other);
    }

    #[test]
    fn android_bridge_owner_refuses_a_redirected_lock_file() {
        let (dir, path, config) = fixture();
        write(&path, &config);
        let config = AndroidBootstrap::read(&path).unwrap();
        let other = dir.path().join("unrelated");
        fs::write(&other, "keep").unwrap();
        std::os::unix::fs::symlink(&other, config.no_backup_dir.join("local-bridge-owner-v1.lock")).unwrap();
        assert!(claim_process_owner(&config).is_err());
        assert_eq!(fs::read_to_string(other).unwrap(), "keep");
    }

    #[test]
    fn android_bootstrap_rejects_redirected_or_nonprivate_credential() {
        use std::os::unix::fs::{symlink, PermissionsExt};
        let (_tmp, path, config) = fixture();
        write(&path, &config);
        let host = Path::new(config["hostControlFile"].as_str().unwrap());
        fs::set_permissions(host, fs::Permissions::from_mode(0o644)).unwrap();
        assert!(AndroidBootstrap::read(&path).is_err());
        fs::remove_file(host).unwrap();
        symlink(config["bridgeTokenFile"].as_str().unwrap(), host).unwrap();
        assert!(AndroidBootstrap::read(&path).is_err());
    }
}
