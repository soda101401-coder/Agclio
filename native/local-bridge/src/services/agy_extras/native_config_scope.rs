//! Scoped, directly hosted AGY native config access. Android supplies only the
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
    path::{Component, Path, PathBuf},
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

pub(in crate::services) fn lock_runtime_storage(leases: &Path, environment: &str) -> io::Result<(File, File)> {
    if environment != "termux" && (!environment.starts_with("agclio-") || environment.len() > 80 ||
        !environment.bytes().all(|byte| byte.is_ascii_lowercase() || byte.is_ascii_digit() || byte == b'-')) {
        return Err(invalid());
    }
    let backup = leases.parent().ok_or_else(invalid)?;
    let saved = open_directory(backup, backup)?;
    let admission = shared_lock(&saved, "linux-environment-admission-v1.lock", true)?;
    let runtime_dir = open_directory(backup, &leases.join(environment))?;
    let runtime_lock = shared_lock(&runtime_dir, "use.lock", false)?;
    let maintenance = backup.join("linux-maintenance-v1");
    match fs::symlink_metadata(&maintenance) {
        Ok(meta) if meta.is_dir() && maintenance.canonicalize()? == maintenance => {
            match fs::symlink_metadata(maintenance.join(format!("{environment}.json"))) {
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
    Ok((admission, runtime_lock))
}

fn open_scope(
    home: &Path,
    leases: &Path,
    profile: &str,
    runtime: &str,
    receipt: &Value,
    base: Base,
    workspace: Option<&str>,
    needs_cache: bool,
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
        || receipt["scope"].as_str() != Some("agyNativeConfig")
    {
        return Err(invalid());
    }
    let (admission, runtime_lock) = lock_runtime_storage(leases, distro)?;
    let installation = open_directory(home, &home.join("linux-runtimes").join(distro))?;
    if receipt["installIdentity"].as_str() != Some(identity(&installation)?.as_str()) {
        return Err(invalid());
    }
    let mut volumes = Volumes::new();
    for volume_base in [Some(base), needs_cache.then_some(Base::Gemini)]
        .into_iter()
        .flatten()
    {
        if volumes.contains_key(&volume_base) {
            continue;
        }
        let profile_path = home.join("agent-data/profiles").join(profile);
        let guest_profile = PathBuf::from("/opt/agclio/agent-data/profiles").join(profile);
        let (source, visible_root) = match volume_base {
            Base::Home => (
                home.join("linux-runtimes").join(distro).join("rootfs/root"),
                "/root".into(),
            ),
            Base::Gemini => (
                profile_path.join("agy-home/.gemini"),
                "/root/.gemini".into(),
            ),
            Base::AgentSkills => (
                profile_path
                    .join("runtime-skills")
                    .join(distro)
                    .join("agents/skills"),
                "/root/.agents/skills".into(),
            ),
            Base::Dsh => (profile_path.join("dsh"), guest_profile.join("dsh")),
            Base::Codex => (profile_path.join("codex"), guest_profile.join("codex")),
            Base::Claude => (profile_path.join("claude"), guest_profile.join("claude")),
            Base::OpenCodeConfig => (
                profile_path.join("xdg/config"),
                guest_profile.join("xdg/config"),
            ),
            Base::Workspace => {
                let guest = workspace.ok_or_else(invalid)?;
                let path = Path::new(guest);
                let relative = path
                    .strip_prefix("/opt/agclio/projects")
                    .map_err(|_| invalid())?;
                if relative
                    .components()
                    .any(|c| !matches!(c, Component::Normal(_)))
                    || receipt["workspace"].as_str() != Some(guest)
                {
                    return Err(invalid());
                }
                (home.join("home/projects").join(relative), path.to_owned())
            }
        };
        let directory = open_directory(home, &source)?;
        if receipt["volumes"][volume_base.wire()].as_str() != Some(identity(&directory)?.as_str()) {
            return Err(invalid());
        }
        volumes.insert(
            volume_base,
            Volume {
                directory,
                visible_root,
            },
        );
    }
    Ok(Scope {
        volumes,
        _admission: admission,
        _runtime: runtime_lock,
    })
}

/// Only the actual shared projects mount can be opened by this direct mapping.
/// Explicit guest-private paths still use the platform's native path resolver.
pub(super) fn shared_workspace(workspace: &str) -> bool {
    workspace == "/opt/agclio/projects" || workspace.starts_with("/opt/agclio/projects/")
}

pub(super) async fn observation(
    state: &NativeExtensionsState,
    headers: &HeaderMap,
    req: NativeConfigRequest,
) -> Response {
    let kind = match req.kind.as_deref() {
        Some(kind) => kind,
        None => {
            return reply_msg(
                StatusCode::BAD_REQUEST,
                "Native configuration kind required",
            )
        }
    };
    let workspace = req.workspace.is_some();
    let base = match native_config_fs::required_base(kind, workspace) {
        Ok(base) => base,
        Err(e) => return reply_msg(StatusCode::BAD_REQUEST, e.to_string()),
    };
    let needs_cache = req.operation == "readMcpCache";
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
            intent: json!({"scope":"agyNativeConfig","base":base.wire(),"workspace":req.workspace,
                "cache":needs_cache,"expectedRuntimeId":req.runtime_id,"expectedRuntimeStamp":before}),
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
            let scope = open_scope(
                &home,
                &leases,
                &profile,
                &req.runtime_id,
                &receipt,
                base,
                req.workspace.as_deref(),
                needs_cache,
            )?;
            let kind = req.kind.as_deref().ok_or_else(invalid)?;
            if let Some(expected) = req.expected_path.as_deref() {
                let name = if req.operation == "readMcpCache" {
                    None
                } else {
                    req.name.as_deref()
                };
                let plan = native_config_fs::GuestPlan::new(kind, name, workspace, false)?;
                let actual = scope
                    .volumes
                    .get(&plan.base)
                    .ok_or_else(invalid)?
                    .visible_root
                    .join(plan.relative);
                if actual != Path::new(expected) {
                    return Err(io::Error::new(
                        io::ErrorKind::WouldBlock,
                        "Native config path changed",
                    ));
                }
            }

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
                        native_config_fs::inspect(&scope.volumes, "MCP", None, workspace)?;
                    let mut proof =
                        serde_json::to_value(&before_config).map_err(io::Error::other)?;
                    proof["profile"] = json!(profile);
                    proof["sharedAgentMounts"] = json!(true);
                    super::native_cache::cache_config(&proof, &profile, fingerprint, server)?;
                    let volume = scope.volumes.get(&Base::Gemini).ok_or_else(invalid)?;
                    let cache = super::native_cache::read_bound_cache(&volume.directory, server)?;
                    let after = native_config_fs::inspect(&scope.volumes, "MCP", None, workspace)?;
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
                    workspace,
                )?)
                .map_err(io::Error::other)?,
                "save" => serde_json::to_value(native_config_fs::save(
                    &scope.volumes,
                    kind,
                    req.name.as_deref(),
                    workspace,
                    req.fingerprint.as_deref().ok_or_else(invalid)?,
                    req.text.as_deref().ok_or_else(invalid)?,
                )?)
                .map_err(io::Error::other)?,
                "listNames" if req.name.is_none() => {
                    json!({"names":native_config_fs::list_names(&scope.volumes,kind,workspace)?})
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
        let mut receipt = json!({"profile":"work","runtimeId":runtime,"scope":"agyNativeConfig",
            "installIdentity":identity(&File::open(install).unwrap()).unwrap(),
            "volumes":{"gemini":identity(&File::open(&volume).unwrap()).unwrap()}});
        let scope = open_scope(
            &home,
            &leases,
            "work",
            runtime,
            &receipt,
            Base::Gemini,
            None,
            false,
        )
        .unwrap();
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
        assert!(open_scope(
            &home,
            &leases,
            "work",
            runtime,
            &receipt,
            Base::Gemini,
            None,
            false
        )
        .is_err());
        drop(writer);
        assert!(open_scope(
            &home,
            &leases,
            "personal",
            runtime,
            &receipt,
            Base::Gemini,
            None,
            false
        )
        .is_err());
        receipt["volumes"]["gemini"] = json!("0:0");
        assert!(open_scope(
            &home,
            &leases,
            "work",
            runtime,
            &receipt,
            Base::Gemini,
            None,
            false
        )
        .is_err());
        assert_eq!(
            fs::read_to_string(volume.join("config/mcp_config.json")).unwrap(),
            "{}"
        );
    }
    #[test]
    fn each_native_volume_is_pinned_and_workspace_cannot_escape() {
        let temp = tempfile::tempdir().unwrap();
        let home = temp.path().join("files");
        let leases = temp.path().join("backup/linux-environment-leases-v1");
        let distro = "agclio-debian";
        let runtime = "app:linux:agclio-debian";
        let install = home.join("linux-runtimes").join(distro);
        let profile_root = home.join("agent-data/profiles/work");
        let project = home.join("home/projects/demo");
        fs::create_dir_all(leases.join(distro)).unwrap();
        fs::write(leases.join(distro).join("use.lock"), "").unwrap();
        let cases = [
            (
                Base::Home,
                install.join("rootfs/root"),
                "DSH_SHARED_AGENTS",
                "/root/.agents/AGENTS.md",
            ),
            (
                Base::Dsh,
                profile_root.join("dsh"),
                "DSH_HOME_AGENTS",
                "/opt/agclio/agent-data/profiles/work/dsh/AGENTS.md",
            ),
            (
                Base::Codex,
                profile_root.join("codex"),
                "CODEX_USER_AGENTS",
                "/opt/agclio/agent-data/profiles/work/codex/AGENTS.md",
            ),
            (
                Base::Claude,
                profile_root.join("claude"),
                "CLAUDE_USER_MD",
                "/opt/agclio/agent-data/profiles/work/claude/CLAUDE.md",
            ),
            (
                Base::OpenCodeConfig,
                profile_root.join("xdg/config"),
                "OPENCODE_USER_AGENTS",
                "/opt/agclio/agent-data/profiles/work/xdg/config/opencode/AGENTS.md",
            ),
            (
                Base::AgentSkills,
                profile_root.join("runtime-skills/agclio-debian/agents/skills"),
                "SHARED_AGENTS_SKILL",
                "/root/.agents/skills/example/SKILL.md",
            ),
            (
                Base::Workspace,
                project.clone(),
                "CLAUDE_PROJECT_MEMORY",
                "/opt/agclio/projects/demo/.claude/rules/agclio-project-memory.md",
            ),
        ];
        let gemini = profile_root.join("agy-home/.gemini");
        fs::create_dir_all(&gemini).unwrap();
        fs::create_dir_all(&install).unwrap();
        for (base, dir, kind, path) in cases {
            fs::create_dir_all(&dir).unwrap();
            let workspace = (base == Base::Workspace).then_some("/opt/agclio/projects/demo");
            assert_eq!(
                native_config_fs::required_base(kind, workspace.is_some()).unwrap(),
                base
            );
            let mut receipt = json!({"profile":"work","runtimeId":runtime,"scope":"agyNativeConfig",
                "installIdentity":identity(&File::open(&install).unwrap()).unwrap(),
                "workspace":workspace,"volumes":{}});
            receipt["volumes"][base.wire()] = json!(identity(&File::open(&dir).unwrap()).unwrap());
            receipt["volumes"]["gemini"] = json!(identity(&File::open(&gemini).unwrap()).unwrap());
            let scope = open_scope(
                &home,
                &leases,
                "work",
                runtime,
                &receipt,
                base,
                workspace,
                workspace.is_some(),
            )
            .unwrap();
            let name = (base == Base::AgentSkills).then_some("example");
            let saved = native_config_fs::save(
                &scope.volumes,
                kind,
                name,
                workspace.is_some(),
                "MISSING",
                "private\n",
            )
            .unwrap();
            assert_eq!(saved.path, Path::new(path));
            assert_eq!(
                native_config_fs::inspect(&scope.volumes, kind, name, workspace.is_some())
                    .unwrap()
                    .text,
                "private\n"
            );
            if base == Base::Workspace {
                assert!(scope.volumes.contains_key(&Base::Gemini));
                assert!(open_scope(
                    &home,
                    &leases,
                    "work",
                    runtime,
                    &receipt,
                    base,
                    Some("/opt/agclio/projects/../demo"),
                    false
                )
                .is_err());
                assert!(open_scope(
                    &home,
                    &leases,
                    "work",
                    runtime,
                    &receipt,
                    base,
                    Some("/opt/agclio/projects/other"),
                    false
                )
                .is_err());
                let moved = project.with_file_name("moved");
                fs::rename(&project, &moved).unwrap();
                std::os::unix::fs::symlink(&moved, &project).unwrap();
                assert!(open_scope(
                    &home, &leases, "work", runtime, &receipt, base, workspace, false
                )
                .is_err());
            }
        }
    }
}
