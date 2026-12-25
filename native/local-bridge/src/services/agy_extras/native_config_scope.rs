//! Scoped, directly hosted AGY global config access. Android supplies only the
//! verified mount/installation identities. Rust decides which native file to
//! open and owns discovery, revision checks and writes.
use super::{
    native_config_fs::{self, Base, Volume, Volumes},
    reply_err, reply_msg, reply_ok, resolve_profile, NativeConfigRequest, NativeExtensionsState,
};
use crate::{
    services::{fs_actions::open_directory, fs_stream::open_at},
    session_runtime::{host_requests::HostRequest, types::ProviderId},
};
use axum::{
    http::{HeaderMap, StatusCode},
    response::Response,
};
use serde_json::{json, Value};
use std::{
    ffi::OsStr,
    fs::{self, File},
    io,
    os::{fd::AsRawFd, unix::fs::MetadataExt},
    path::Path,
};

struct Scope {
    volumes: Volumes,
    _admission: File,
    _runtime: File,
}

fn invalid() -> io::Error {
    io::Error::new(
        io::ErrorKind::InvalidInput,
        "AGY native storage scope unavailable",
    )
}

fn identity(file: &File) -> io::Result<String> {
    let m = file.metadata()?;
    Ok(format!("{}:{}", m.dev(), m.ino()))
}

fn shared_lock(dir: &File, name: &str, create: bool) -> io::Result<File> {
    let file = open_at(
        dir,
        OsStr::new(name),
        libc::O_RDWR | libc::O_NONBLOCK | if create { libc::O_CREAT } else { 0 },
        0o600,
    )?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.nlink() != 1 || meta.uid() != unsafe { libc::geteuid() } {
        return Err(invalid());
    }
    let mut lock: libc::flock = unsafe { std::mem::zeroed() };
    lock.l_type = libc::F_RDLCK as _;
    lock.l_whence = libc::SEEK_SET as _;
    if unsafe { libc::fcntl(file.as_raw_fd(), libc::F_OFD_SETLK, &lock) } != 0 {
        return Err(io::Error::new(
            io::ErrorKind::WouldBlock,
            "AGY runtime maintenance is active",
        ));
    }
    Ok(file)
}

fn open_scope(
    home: &Path,
    leases: &Path,
    profile: &str,
    runtime: &str,
    receipt: &Value,
) -> io::Result<Scope> {
    let distro = runtime
        .strip_prefix("app:linux:")
        .filter(|d| {
            d.starts_with("agclio-")
                && d.len() <= 80
                && d.bytes()
                    .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
        })
        .ok_or_else(invalid)?;
    if !super::super::storage::shared_profile(profile)
        || receipt["profile"].as_str() != Some(profile)
        || receipt["runtimeId"].as_str() != Some(runtime)
        || receipt["scope"].as_str() != Some("agyConfigHome")
    {
        return Err(invalid());
    }
    let backup = leases.parent().ok_or_else(invalid)?;
    let saved = open_directory(backup, backup)?;
    let admission = shared_lock(&saved, "linux-environment-admission-v1.lock", true)?;
    let runtime_dir = open_directory(backup, &leases.join(distro))?;
    let runtime_lock = shared_lock(&runtime_dir, "use.lock", false)?;
    let maintenance = backup.join("linux-maintenance-v1");
    match fs::symlink_metadata(&maintenance) {
        Ok(meta) if meta.is_dir() && maintenance.canonicalize()? == maintenance => {
            match fs::symlink_metadata(maintenance.join(format!("{distro}.json"))) {
                Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                _ => {
                    return Err(io::Error::new(
                        io::ErrorKind::WouldBlock,
                        "AGY runtime maintenance is pending",
                    ))
                }
            }
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        _ => return Err(invalid()),
    }
    let installation = open_directory(home, &home.join("linux-runtimes").join(distro))?;
    if receipt["installIdentity"].as_str() != Some(identity(&installation)?.as_str()) {
        return Err(invalid());
    }
    let gemini = open_directory(
        home,
        &home
            .join("agent-data/profiles")
            .join(profile)
            .join("agy-home/.gemini"),
    )?;
    if receipt["volumeIdentity"].as_str() != Some(identity(&gemini)?.as_str()) {
        return Err(invalid());
    }
    Ok(Scope {
        volumes: [(
            Base::Gemini,
            Volume {
                directory: gemini,
                visible_root: "/root/.gemini".into(),
            },
        )]
        .into_iter()
        .collect(),
        _admission: admission,
        _runtime: runtime_lock,
    })
}

pub(super) async fn global_observation(
    state: &NativeExtensionsState,
    headers: &HeaderMap,
    req: NativeConfigRequest,
) -> Response {
    let profile = match resolve_profile(headers) {
        Ok(p) => p,
        Err(e) => return reply_err(e),
    };
    let Some(broker) = state.broker.clone() else {
        return reply_msg(
            StatusCode::SERVICE_UNAVAILABLE,
            "Android storage host unavailable",
        );
    };
    let Some(home) = state.home_dir.clone() else {
        return reply_msg(
            StatusCode::SERVICE_UNAVAILABLE,
            "Android storage home unavailable",
        );
    };
    let Some(leases) = crate::bootstrap::persistence_lease_root() else {
        return reply_msg(
            StatusCode::SERVICE_UNAVAILABLE,
            "Android storage lease unavailable",
        );
    };
    let profile_lock = state.locks.for_profile(&profile);
    let guard = profile_lock.write_owned().await;
    let before = match broker
        .selected_runtime_stamp(&profile, &req.runtime_id)
        .await
    {
        Ok(v) => v,
        Err(e) => return crate::session_runtime::err_response(e),
    };
    let receipt = match broker
        .request(HostRequest {
            provider: ProviderId::Agy,
            profile: profile.clone(),
            runtime_id: None,
            conversation_id: None,
            kind: "nativeStorageScope".into(),
            intent: json!({"scope":"agyConfigHome","expectedRuntimeId":req.runtime_id}),
        })
        .await
    {
        Ok(v) => v,
        Err(e) => return crate::session_runtime::err_response(e),
    };
    if before["installIdentity"] != receipt["installIdentity"] {
        return reply_msg(StatusCode::CONFLICT, "AGY installation changed");
    }
    let runtime = req.runtime_id.clone();
    let result = tokio::task::spawn_blocking(move || {
        // Keep the selected-runtime observation stable across synchronous
        // file work and retain the profile lock if the HTTP request ends.
        let _guard = guard;
        broker.with_selected_runtime_stamp(&before, || {
            let scope = open_scope(&home, &leases, &profile, &req.runtime_id, &receipt)?;
            let kind = req.kind.as_deref().ok_or_else(invalid)?;
            let mut observed = match req.operation.as_str() {
                "readMcpCache" if kind == "MCP" && req.text.is_none() => {
                    let server = req
                        .name
                        .as_deref()
                        .filter(|name| super::native_cache::valid_server_name(name))
                        .ok_or_else(invalid)?;
                    let fingerprint = req
                        .fingerprint
                        .as_deref()
                        .filter(|fp| fp.len() == 64 && fp.bytes().all(|b| b.is_ascii_hexdigit()))
                        .ok_or_else(invalid)?;
                    let before_config =
                        native_config_fs::inspect(&scope.volumes, "MCP", None, false)?;
                    let mut proof =
                        serde_json::to_value(&before_config).map_err(io::Error::other)?;
                    proof["profile"] = json!(profile);
                    proof["sharedAgentMounts"] = json!(true);
                    super::native_cache::cache_config(&proof, &profile, fingerprint, server)?;
                    let volume = scope.volumes.get(&Base::Gemini).ok_or_else(invalid)?;
                    let cache = super::native_cache::read_bound_cache(&volume.directory, server)?;
                    let after = native_config_fs::inspect(&scope.volumes, "MCP", None, false)?;
                    if after.fingerprint != before_config.fingerprint
                        || after.path != before_config.path
                    {
                        return Err(io::Error::new(
                            io::ErrorKind::WouldBlock,
                            "AGY native config changed",
                        ));
                    }
                    json!({"configPath":before_config.path,"cache":cache})
                }
                "inspect" => serde_json::to_value(native_config_fs::inspect(
                    &scope.volumes,
                    kind,
                    req.name.as_deref(),
                    false,
                )?)
                .map_err(io::Error::other)?,
                "save" => serde_json::to_value(native_config_fs::save(
                    &scope.volumes,
                    kind,
                    req.name.as_deref(),
                    false,
                    req.fingerprint.as_deref().ok_or_else(invalid)?,
                    req.text.as_deref().ok_or_else(invalid)?,
                )?)
                .map_err(io::Error::other)?,
                "listNames" if req.name.is_none() => {
                    json!({"names":native_config_fs::list_names(&scope.volumes,kind,false)?})
                }
                _ => return Err(invalid()),
            };
            observed["profile"] = json!(profile);
            Ok(observed)
        })
    })
    .await;
    match result {
        Ok(Ok(value)) => reply_ok(&json!({"success":true,"runtimeId":runtime,"observation":value})),
        Ok(Err(e)) => reply_msg(
            match e.kind() {
                io::ErrorKind::AlreadyExists | io::ErrorKind::WouldBlock => StatusCode::CONFLICT,
                io::ErrorKind::InvalidInput | io::ErrorKind::InvalidData => StatusCode::BAD_REQUEST,
                _ => StatusCode::SERVICE_UNAVAILABLE,
            },
            e.to_string(),
        ),
        Err(_) => reply_msg(
            StatusCode::SERVICE_UNAVAILABLE,
            "AGY storage operation interrupted",
        ),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn scope_requires_same_install_volume_and_lease() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path().join("files");
        let leases = temp.path().join("backup/linux-environment-leases-v1");
        let distro = "agclio-debian";
        let install = home.join("linux-runtimes").join(distro);
        let volume = home.join("agent-data/profiles/work/agy-home/.gemini");
        fs::create_dir_all(&install).unwrap();
        fs::create_dir_all(&volume).unwrap();
        fs::create_dir_all(leases.join(distro)).unwrap();
        fs::write(leases.join(distro).join("use.lock"), "").unwrap();
        let runtime = "app:linux:agclio-debian";
        let mut receipt = json!({"profile":"work","runtimeId":runtime,"scope":"agyConfigHome",
            "installIdentity":identity(&File::open(install).unwrap()).unwrap(),
            "volumeIdentity":identity(&File::open(&volume).unwrap()).unwrap()});
        let scope = open_scope(&home, &leases, "work", runtime, &receipt).unwrap();
        assert!(
            native_config_fs::save(&scope.volumes, "MCP", None, false, "MISSING", "{}")
                .unwrap()
                .exists
        );
        let writer = File::options()
            .read(true)
            .write(true)
            .open(leases.join(distro).join("use.lock"))
            .unwrap();
        let mut lock: libc::flock = unsafe { std::mem::zeroed() };
        lock.l_type = libc::F_WRLCK as _;
        lock.l_whence = libc::SEEK_SET as _;
        assert_ne!(
            unsafe { libc::fcntl(writer.as_raw_fd(), libc::F_OFD_SETLK, &lock) },
            0
        );
        drop(scope);
        assert_eq!(
            unsafe { libc::fcntl(writer.as_raw_fd(), libc::F_OFD_SETLK, &lock) },
            0
        );
        assert!(open_scope(&home, &leases, "work", runtime, &receipt).is_err());
        drop(writer);
        assert!(open_scope(&home, &leases, "personal", runtime, &receipt).is_err());
        receipt["volumeIdentity"] = json!("0:0");
        assert!(open_scope(&home, &leases, "work", runtime, &receipt).is_err());
        assert_eq!(
            fs::read_to_string(volume.join("config/mcp_config.json")).unwrap(),
            "{}"
        );
    }
}
