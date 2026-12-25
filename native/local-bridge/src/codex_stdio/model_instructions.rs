//! Native Codex instructions use the exact CODEX_HOME pair from its launch
//! binding. Publish an immutable revision, then change only the actual
//! app-server user's config pointer with its native expectedVersion CAS.
use super::Codex;
use crate::codex_turn_meta::RolloutPaths;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    ffi::{CStr, CString},
    fs::{File, OpenOptions},
    io::{self, Read, Write},
    os::{
        fd::{AsRawFd, FromRawFd},
        unix::fs::{MetadataExt, OpenOptionsExt},
    },
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
    time::Duration,
};

pub(super) const ACTION: &str = "agclio/modelInstructions/write";
const MAX: usize = 128 * 1024;
static SEQUENCE: AtomicU64 = AtomicU64::new(0);
fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, message)
}
fn failure(message: &str) -> Value {
    json!({"success":false,"error":message})
}
fn open_at(dir: &File, name: &CStr, flags: i32, mode: u32) -> io::Result<File> {
    let fd = unsafe {
        libc::openat(
            dir.as_raw_fd(),
            name.as_ptr(),
            flags | libc::O_CLOEXEC | libc::O_NOFOLLOW,
            mode,
        )
    };
    if fd < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(unsafe { File::from_raw_fd(fd) })
    }
}
fn read_at(dir: &File, name: &CStr) -> io::Result<Option<Vec<u8>>> {
    let file = match open_at(dir, name, libc::O_RDONLY | libc::O_NONBLOCK, 0) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e),
    };
    let meta = file.metadata()?;
    if !meta.is_file()
        || meta.nlink() != 1
        || meta.len() > MAX as u64
        || meta.uid() != unsafe { libc::geteuid() }
    {
        return Err(invalid("Invalid native model instructions file"));
    }
    let mut bytes = Vec::new();
    file.take((MAX + 1) as u64).read_to_end(&mut bytes)?;
    if bytes.len() > MAX {
        return Err(invalid("Native instructions too large"));
    }
    Ok(Some(bytes))
}
struct Temporary<'a> {
    dir: &'a File,
    name: CString,
}
impl Drop for Temporary<'_> {
    fn drop(&mut self) {
        unsafe {
            libc::unlinkat(self.dir.as_raw_fd(), self.name.as_ptr(), 0);
        }
    }
}
#[cfg(any(target_os = "android", target_os = "linux"))]
fn publish(dir: &File, from: &CStr, to: &CStr) -> io::Result<()> {
    let rc = unsafe {
        libc::syscall(
            libc::SYS_renameat2,
            dir.as_raw_fd(),
            from.as_ptr(),
            dir.as_raw_fd(),
            to.as_ptr(),
            1u32,
        )
    };
    if rc == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}
#[cfg(target_os = "macos")]
fn publish(dir: &File, from: &CStr, to: &CStr) -> io::Result<()> {
    let rc = unsafe {
        libc::renameatx_np(
            dir.as_raw_fd(),
            from.as_ptr(),
            dir.as_raw_fd(),
            to.as_ptr(),
            libc::RENAME_EXCL,
        )
    };
    if rc == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}
#[cfg(not(any(target_os = "android", target_os = "linux", target_os = "macos")))]
fn publish(_dir: &File, _from: &CStr, _to: &CStr) -> io::Result<()> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "Atomic native instructions publication unavailable",
    ))
}

/// Never overwrite an already referenced file while a configuration pointer
/// might still use it. Identical content is idempotent; a failed/unknown config
/// commit leaves the prior config and its bytes intact.
fn publish_revision(home: &RolloutPaths, bytes: &[u8]) -> io::Result<PathBuf> {
    if bytes.len() > MAX || !home.host.is_absolute() || !home.guest.is_absolute() {
        return Err(invalid("Invalid CODEX_HOME or model instructions size"));
    }
    let dir = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
        .open(&home.host)?;
    let filename = format!(
        "agclio-model-instructions-{}.md",
        hex::encode(Sha256::digest(bytes))
    );
    let name = CString::new(filename.as_str())?;
    if let Some(existing) = read_at(&dir, &name)? {
        if existing == bytes {
            return Ok(home.guest.join(filename));
        }
        return Err(invalid(
            "Existing native instruction revision does not match its content",
        ));
    }
    let tmp_name = CString::new(format!(
        ".agclio-instructions-{}-{}",
        std::process::id(),
        SEQUENCE.fetch_add(1, Ordering::Relaxed)
    ))?;
    let mut file = open_at(
        &dir,
        &tmp_name,
        libc::O_WRONLY | libc::O_CREAT | libc::O_EXCL,
        0o600,
    )?;
    let staged = Temporary {
        dir: &dir,
        name: tmp_name,
    };
    file.write_all(bytes)?;
    file.sync_all()?;
    drop(file);
    match publish(&dir, &staged.name, &name) {
        Ok(()) => dir.sync_all()?,
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
        Err(e) => return Err(e),
    }
    if read_at(&dir, &name)?.as_deref() != Some(bytes) {
        return Err(invalid("Native instructions publication not confirmed"));
    }
    Ok(home.guest.join(filename))
}

struct UserLayer<'a> {
    file: &'a str,
    version: &'a str,
    config: &'a Value,
}
fn user_layer(response: &Value) -> Option<UserLayer<'_>> {
    let mut layers = response["result"]["layers"]
        .as_array()?
        .iter()
        .filter(|layer| {
            let name = &layer["name"];
            name["type"] == "user"
                && name["profile"].is_null()
                && layer["disabledReason"]
                    .as_str()
                    .is_none_or(|s| s.trim().is_empty())
        });
    let layer = layers.next()?;
    if layers.next().is_some() {
        return None;
    }
    Some(UserLayer {
        file: layer["name"]["file"].as_str()?,
        version: layer["version"].as_str()?,
        config: &layer["config"],
    })
}
fn user_path_is_home(file: &str, home: &Path) -> bool {
    let path = Path::new(file);
    path.is_absolute() && path.parent() == Some(home) && path.file_name().is_some()
}

pub(super) async fn write(codex: Codex, params: Value) -> Value {
    let Some(expected_file) = params["expectedConfigFile"]
        .as_str()
        .filter(|v| !v.is_empty())
    else {
        return failure("Missing native config path");
    };
    let Some(expected_version) = params["expectedVersion"].as_str().filter(|v| !v.is_empty())
    else {
        return failure("Missing native config revision");
    };
    let text = match params.get("text") {
        Some(Value::Null) => None,
        Some(Value::String(s)) if s.len() <= MAX => Some(s.clone()),
        _ => return failure("Invalid native instructions (128 KiB limit)"),
    };
    if params["expectedProfile"]
        .as_str()
        .is_some_and(|p| p != codex.profile())
    {
        return failure("Native Codex profile changed");
    }
    let Some(home) = codex.binding.rollout.clone() else {
        return failure("Native CODEX_HOME unavailable");
    };
    if !user_path_is_home(expected_file, &home.guest) {
        return failure("Native configuration is outside the active CODEX_HOME");
    }
    let _gate = codex.model_instructions_gate.lock().await;
    if !codex.is_running_fast() {
        return failure("Native Codex binding unavailable");
    }
    let before = codex
        .dispatch(
            "config/read".into(),
            json!({"includeLayers":true}),
            Duration::from_secs(10),
        )
        .await;
    if before["success"] != true {
        return before;
    }
    let Some(user) = user_layer(&before) else {
        return failure("Native user configuration unavailable");
    };
    if user.file != expected_file || user.version != expected_version {
        return failure("Native configuration revision changed; refresh before saving");
    }
    let pointer = if let Some(text) = text {
        match tokio::task::spawn_blocking(move || publish_revision(&home, text.as_bytes())).await {
            Ok(Ok(path)) => json!(path),
            _ => return failure("Could not atomically publish native instructions in CODEX_HOME"),
        }
    } else {
        Value::Null
    };
    let response=codex.dispatch("config/batchWrite".into(),json!({
        "filePath":expected_file,"expectedVersion":expected_version,"reloadUserConfig":true,
        "edits":[{"keyPath":"model_instructions_file","value":pointer,"mergeStrategy":"replace"}]
    }),Duration::from_secs(10)).await;
    if response["success"] != true {
        return response;
    }
    let status = response["result"]["status"].as_str();
    if !matches!(status, Some("ok" | "okOverridden")) {
        return failure("Native configuration write result unconfirmed; refresh before retrying");
    }
    let after = codex
        .dispatch(
            "config/read".into(),
            json!({"includeLayers":true}),
            Duration::from_secs(10),
        )
        .await;
    if after["success"] != true {
        return after;
    }
    let Some(user) = user_layer(&after) else {
        return failure("Native user configuration reread unavailable");
    };
    if user.file != expected_file
        || !user.config.is_object()
        || user.config["model_instructions_file"] != pointer
    {
        return failure("Native instructions pointer not confirmed; refresh before retrying");
    }
    json!({"success":true,"result":{"path":pointer,"status":status,"verified":true}})
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::fs::symlink;
    #[test]
    fn immutable_revisions_use_real_profile_codex_home_and_keep_old_content() {
        let temp = tempfile::tempdir().unwrap();
        let home = RolloutPaths {
            host: temp.path().join("profiles/work/codex"),
            guest: "/opt/agclio/agent-data/profiles/work/codex".into(),
        };
        std::fs::create_dir_all(&home.host).unwrap();
        let first = publish_revision(&home, b"old").unwrap();
        let second = publish_revision(&home, b"new").unwrap();
        assert_ne!(first, second);
        assert!(first.starts_with(&home.guest) && second.starts_with(&home.guest));
        let physical = |path: &Path| home.host.join(path.file_name().unwrap());
        assert_eq!(std::fs::read(physical(&first)).unwrap(), b"old");
        assert_eq!(std::fs::read(physical(&second)).unwrap(), b"new");
        assert_eq!(publish_revision(&home, b"new").unwrap(), second);
        assert!(publish_revision(&home, &vec![0; MAX + 1]).is_err());
        let empty = publish_revision(&home, b"").unwrap();
        assert_eq!(std::fs::read(physical(&empty)).unwrap(), b"");
        let forged = home.host.join(format!(
            "agclio-model-instructions-{}.md",
            hex::encode(Sha256::digest(b"forged"))
        ));
        symlink(physical(&first), &forged).unwrap();
        assert!(publish_revision(&home, b"forged").is_err());
        assert_eq!(std::fs::read(physical(&first)).unwrap(), b"old");
        assert!(!user_path_is_home("/root/.codex/config.toml", &home.guest));
        assert!(user_path_is_home(
            "/opt/agclio/agent-data/profiles/work/codex/config.toml",
            &home.guest
        ));
    }
}
