pub mod extract;
mod import;
pub mod sources;
pub mod store;
pub mod workspace;

use crate::components::{
    extract::{same_cli_payload, validate_cli_elf, write_tool_binary},
    sources::{
        adapt_ndk_build, android_build_releases, build_http_client, extract_cli, extract_ndk_part,
        extract_rust, extract_sdk, extract_standard_tool, github_source, google_sdk_release,
        latest_tool, ndk_releases, online_tool_versions, resolve_tool_version, rust_releases,
        sdk_package_spec, validate_ndk, versioned_tool, ToolRelease, ANDROID_BUILD_COMMANDS,
        MAX_NDK_ARCHIVE, MAX_TOOL_ARCHIVE, RUST_HOST,
    },
    store::{
        entrypoint_for, is_cli_tool, is_sdk_package, is_valid_segment, is_valid_sha1,
        is_valid_sha256, is_valid_sha512, require_component, require_executable, Key, Store,
        TOOL_TARGET,
    },
    workspace::{archive_digest, ToolWorkspace},
};
use axum::{
    extract::{rejection::JsonRejection, Path as AxumPath, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use reqwest::Client;
use serde::{Deserialize, Serialize};
use sha1::Sha1;
use sha2::{Digest, Sha256, Sha512};
use std::{
    collections::HashMap,
    fs::{self, File, OpenOptions},
    io::{self, BufRead, Read, Write},
    os::unix::fs::PermissionsExt,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

pub const ALL_SHARED_TOOLS: &[&str] = &[
    "node",
    "python",
    "bun",
    "go",
    "rust",
    "java",
    "git",
    "codex-acp",
    "rg",
    "jq",
    "fd",
    "uv",
    "cmake",
    "ninja",
    "gradle",
    "android-build-tools",
    "android-platform-36",
    "android-platform-37-1",
    "android-java-tools",
    "android-ndk-28",
];

pub const ALL_CLI_TOOLS: &[&str] = &["codex", "claude", "opencode", "agy"];

pub fn known_tool(name: &str) -> bool {
    name == "codex-acp"
        || is_cli_tool(name)
        || matches!(name, "node" | "go" | "rust" | "android-build-tools")
        || github_source(name).is_some()
        || is_sdk_package(name)
}

enum HasherKind {
    Sha256(Sha256),
    Sha1(Sha1),
    Sha512(Sha512),
}

impl HasherKind {
    fn from_spec(spec: &str) -> Result<(Self, &str), String> {
        let expected = archive_digest(spec);
        if let Some(s) = spec.strip_prefix("sha1:") {
            if is_valid_sha1(s) {
                return Ok((Self::Sha1(Sha1::new()), expected));
            }
        } else if let Some(s) = spec.strip_prefix("sha512:") {
            if is_valid_sha512(s) {
                return Ok((Self::Sha512(Sha512::new()), expected));
            }
        } else if is_valid_sha256(spec) {
            return Ok((Self::Sha256(Sha256::new()), expected));
        }
        Err("invalid publisher checksum".to_owned())
    }

    fn update(&mut self, data: &[u8]) {
        match self {
            Self::Sha256(h) => h.update(data),
            Self::Sha1(h) => h.update(data),
            Self::Sha512(h) => h.update(data),
        }
    }

    fn finalize_hex(self) -> String {
        match self {
            Self::Sha256(h) => hex::encode(h.finalize()),
            Self::Sha1(h) => hex::encode(h.finalize()),
            Self::Sha512(h) => hex::encode(h.finalize()),
        }
    }
}

fn verify_cached_archive(path: &Path, sha_spec: &str, limit: u64) -> Result<bool, String> {
    let (mut hasher, expected) = HasherKind::from_spec(sha_spec)?;
    let mut file = File::open(path).map_err(|e| e.to_string())?;
    let mut buf = [0u8; 65536];
    let mut total: u64 = 0;
    loop {
        let n = file.read(&mut buf).map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        total = total.saturating_add(n as u64);
        if total > limit {
            return Ok(false);
        }
        hasher.update(&buf[..n]);
    }
    Ok(hasher.finalize_hex() == expected)
}

async fn download_and_extract<F, L>(
    client: &Client,
    work: &ToolWorkspace,
    rel: &ToolRelease,
    log: &mut L,
    extract: F,
) -> Result<(), String>
where
    F: FnOnce(&Path) -> Result<(), String>,
    L: FnMut(&str),
{
    let (_, expected) = HasherKind::from_spec(&rel.sha)?;
    let limit = if rel.prefix == "ndk-arm64" || rel.prefix == "ndk-official" {
        MAX_NDK_ARCHIVE
    } else if is_cli_tool(&work.name) {
        1 << 30
    } else {
        MAX_TOOL_ARCHIVE
    };

    let cache = work.dir.join(format!("archive-{expected}"));
    match fs::symlink_metadata(&cache) {
        Ok(meta) => {
            if !meta.file_type().is_file() {
                return Err("invalid cached archive".to_owned());
            }
            if verify_cached_archive(&cache, &rel.sha, limit)? {
                log("Reusing verified download; extracting");
                return extract(&cache);
            }
            fs::remove_file(&cache).map_err(|e| e.to_string())?;
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => return Err(e.to_string()),
    }

    let partial = work.dir.join(format!(
        ".partial-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0)
    ));
    let download_result = async {
        let mut file = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&partial)
            .map_err(|e| e.to_string())?;
        let _ = fs::set_permissions(&partial, fs::Permissions::from_mode(0o600));
        log(&format!("Downloading {}", rel.url));

        let mut resp = client
            .get(&rel.url)
            .send()
            .await
            .map_err(|e| format!("download failed: {e}"))?;
        if !resp.status().is_success() {
            return Err(format!("HTTP {}: {}", resp.status().as_u16(), rel.url));
        }
        let (mut hasher, expected) = HasherKind::from_spec(&rel.sha)?;
        let mut downloaded: u64 = 0;
        let mut last_report = Instant::now() - Duration::from_secs(2);

        while let Some(chunk) = resp
            .chunk()
            .await
            .map_err(|e| format!("download stream error: {e}"))?
        {
            downloaded = downloaded.saturating_add(chunk.len() as u64);
            if downloaded > limit {
                return Err("download exceeds limit".to_owned());
            }
            file.write_all(&chunk).map_err(|e| e.to_string())?;
            hasher.update(&chunk);
            if last_report.elapsed() >= Duration::from_secs(1) {
                log(&format!("AGCLIO_DOWNLOAD_BYTES {downloaded}"));
                last_report = Instant::now();
            }
        }
        file.flush().map_err(|e| e.to_string())?;
        drop(file);

        if hasher.finalize_hex() != expected {
            return Err("publisher archive checksum mismatch".to_owned());
        }
        fs::rename(&partial, &cache).map_err(|e| e.to_string())?;
        log(&format!("AGCLIO_DOWNLOAD_BYTES {downloaded}"));
        log("Verified; extracting");
        Ok(())
    }
    .await;

    if let Err(err) = download_result {
        let _ = fs::remove_file(&partial);
        return Err(err);
    }
    extract(&cache)
}

pub async fn install_tool_version<L>(
    store: &Store,
    name: &str,
    requested: &str,
    log: L,
) -> Result<String, String>
where
    L: FnMut(&str),
{
    let work = ToolWorkspace::open(store, name).map_err(|e| e.to_string())?;
    install_with_workspace(store, name, requested, &work, log).await
}

async fn prepare_cli_release<L>(
    store: &Store, tool: &str, work: &ToolWorkspace, mut query: store::CliReleaseQuery, reuse: bool, mut log: L,
) -> Result<store::CliRelease, String>
where L: FnMut(&str),
{
    if reuse {
        if let Some(release) = store.resolve_cli_release(tool, &query).map_err(|e| e.to_string())? {
            log(&format!("Reusing {tool} {}", release.version));
            return Ok(release);
        }
    }
    query.version = Some(install_with_workspace(store, tool, "", work, log).await?);
    store.resolve_cli_release(tool, &query).map_err(|e| e.to_string())?
        .ok_or_else(|| "Downloaded CLI is incompatible with the requesting environment".to_owned())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct DeployCli {
    query: store::CliReleaseQuery,
    home: PathBuf,
    preparation_lock: Option<PathBuf>,
    termux: Option<import::TermuxLauncher>,
    existing: Option<import::ExistingCli>,
    action: DeployAction,
    verification: Option<CliVerification>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct CliVerification {
    core: PathBuf,
    runtime_home: PathBuf,
}

#[derive(Deserialize)]
struct VerificationLaunch {
    cwd: PathBuf,
    argv: Vec<String>,
    env: std::collections::BTreeMap<String, String>,
}

#[derive(Clone, Copy, Deserialize)]
#[serde(rename_all = "snake_case")]
enum DeployAction {
    Install,
    Update,
    Select,
    Import,
}

#[derive(Serialize)]
#[serde(untagged)]
enum Deployment {
    Imported(import::ImportedCli),
    Existing { existing: bool, version: Option<String>, executable: String },
    Missing { missing: bool },
}

async fn deploy_cli<L>(store: &Store, tool: &str, request: DeployCli, mut log: L)
    -> Result<Deployment, String>
where L: FnMut(&str) {
    if matches!(request.action, DeployAction::Import) {
        let loader_available = if let Some(platform) = request.termux.as_ref() {
            let _preparation = ToolWorkspace::lock_termux_preparation(store, tool).map_err(|error| error.to_string())?;
            platform.available()
        } else { false };
        if let Some(existing) = request.existing.filter(|existing| existing.compatible(tool, &request.query, loader_available)) {
            return Ok(Deployment::Existing { existing: true, version: existing.version, executable: existing.executable });
        }
    }
    // Published releases are immutable. Keep the repository lock only while
    // choosing or publishing one; environment deployment owns its own lock.
    let release = {
        let work = ToolWorkspace::open_wait(store, tool).map_err(|e| e.to_string())?;
        if request.query.version.is_some()
            || matches!(request.action, DeployAction::Select | DeployAction::Import) {
            let Some(release) = store.resolve_cli_release(tool, &request.query).map_err(|e| e.to_string())? else {
                return Ok(Deployment::Missing { missing: true });
            };
            release
        } else {
            prepare_cli_release(store, tool, &work, request.query,
                matches!(request.action, DeployAction::Install), &mut log).await?
        }
    };
    log(&format!("AGCLIO_CLI_VERSION {}", release.version));
    let platform = request.termux.filter(|_| release.requires_glibc);
    if let Some(platform) = platform.as_ref() {
        let _preparation = ToolWorkspace::lock_termux_preparation(store, tool).map_err(|error| error.to_string())?;
        if !platform.available() {
            log("AGCLIO_CLI_PREPARE_TERMUX_GLIBC");
            let ready: bool = read_deployment_reply(io::stdin().lock(), 128).map_err(|error| error.to_string())?;
            if !ready || !platform.available() {
                return Err("Termux glibc environment is unavailable".into());
            }
        }
    }
    let mut import = import::ImportRequest::from_release(request.home, release)
        .map_err(|e| e.to_string())?;
    import.termux = platform;
    // Cooperate with the existing Android FileChannel preparation lock only
    // for the import. Downloading never blocks other environment operations.
    let _gate = request.preparation_lock.as_deref().map(import::preparation_lock)
        .transpose().map_err(|e| e.to_string())?;
    import::import_cli(store, tool, import).map(Deployment::Imported).map_err(|e| e.to_string())
}

async fn verify_deployment(verification: CliVerification, executable: &Path) -> i32 {
    let launch = read_verification_launch(io::stdin().lock(), executable);
    let result = match launch {
        Ok(launch) => run_verification(&verification.core, launch).await,
        Err(error) => Err(error),
    };
    result.unwrap_or_else(|error| {
        eprintln!("CLI execution verification failed: {error}");
        1
    })
}

fn read_verification_launch(input: impl BufRead, executable: &Path) -> io::Result<VerificationLaunch> {
    let launch: VerificationLaunch = read_deployment_reply(input, 256 * 1024)?;
    if !launch.cwd.is_absolute() ||
        !launch.argv.first().is_some_and(|arg| Path::new(arg).is_absolute()) ||
        !launch.argv.windows(2).any(|args| Path::new(&args[0]) == executable && args[1] == "--version") {
        return Err(io::Error::other("Verification plan does not target the deployed CLI"));
    }
    Ok(launch)
}

fn read_deployment_reply<T: serde::de::DeserializeOwned>(input: impl BufRead, limit: usize) -> io::Result<T> {
    let mut encoded = Vec::new();
    input.take((limit + 1) as u64).read_until(b'\n', &mut encoded)?;
    if encoded.len() > limit || encoded.last() != Some(&b'\n') {
        return Err(io::Error::other("Missing or oversized component worker reply"));
    }
    serde_json::from_slice(&encoded).map_err(io::Error::other)
}

async fn run_verification(core: &Path, launch: VerificationLaunch) -> io::Result<i32> {
    use std::os::unix::process::ExitStatusExt;
    let frame = serde_json::to_vec(&serde_json::json!({
        "argv": launch.argv, "env": launch.env, "owned_tree": true
    })).map_err(io::Error::other)?;
    let (mut child, input, stdout, stderr) =
        crate::runtime_stdio::launch_runtime(core, &launch.cwd, &frame, None).await?;
    drop(input);
    let result = tokio::time::timeout(Duration::from_secs(30), async {
        tokio::try_join!(child.wait(), verification_output(stdout), verification_output(stderr))
    }).await;
    let (status, stdout, stderr) = match result {
        Ok(Ok(output)) => output,
        Ok(Err(error)) => {
            crate::runtime_stdio::terminate(&mut child).await?;
            return Err(error);
        }
        Err(_) => {
            crate::runtime_stdio::terminate(&mut child).await?;
            eprintln!("CLI execution verification timed out after 30 seconds");
            return Ok(124);
        }
    };
    let code = status.code().unwrap_or_else(|| 128 + status.signal().unwrap_or_default());
    if code == 0 {
        println!("AGCLIO_CLI_VERIFIED");
    } else {
        eprintln!("CLI execution verification failed (exit {code}): stdout={:?}, stderr={:?}",
            String::from_utf8_lossy(&stdout), String::from_utf8_lossy(&stderr));
    }
    Ok(code)
}

async fn verification_output(mut input: impl tokio::io::AsyncRead + Unpin) -> io::Result<Vec<u8>> {
    use tokio::io::AsyncReadExt;
    let mut tail = Vec::new();
    let mut buffer = [0; 1024];
    loop {
        let count = input.read(&mut buffer).await?;
        if count == 0 { return Ok(tail); }
        tail.extend_from_slice(&buffer[..count]);
        if tail.len() > buffer.len() {
            let start = tail.len() - buffer.len();
            tail.drain(..start);
        }
    }
}

async fn install_with_workspace<L>(
    store: &Store,
    name: &str,
    requested: &str,
    work: &ToolWorkspace,
    mut log: L,
) -> Result<String, String>
where
    L: FnMut(&str),
{
    if !requested.is_empty() {
        let key = Key {
            name: name.to_owned(),
            target: store.target_for(name).to_owned(),
            version: requested.to_owned(),
        };
        let release = store.release_dir(&key).map_err(|e| e.to_string())?;
        match fs::symlink_metadata(&release) {
            Ok(_) => {
                if is_cli_tool(name) {
                    let entry = store.path(&key).map_err(|e| e.to_string())?;
                    validate_cli_elf(&entry, &key.target).map_err(|e| e.to_string())?;
                }
                store.activate(&key).map_err(|e| e.to_string())?;
                log(&format!("Reusing {name} {requested}"));
                return Ok(key.version);
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(error.to_string()),
        }
    }
    let client = build_http_client()?;

    let releases = if !requested.is_empty() {
        vec![resolve_tool_version(&client, name, requested).await?]
    } else if name == "rust" {
        rust_releases(&client).await?
    } else if name == "android-build-tools" {
        android_build_releases(&client).await?
    } else if name == "android-ndk-28" {
        ndk_releases(&client).await?
    } else if is_sdk_package(name) {
        vec![google_sdk_release(&client, name).await?]
    } else {
        vec![latest_tool(&client, name, store.target_for(name)).await?]
    };
    if releases.is_empty() {
        return Err("empty release".to_owned());
    }
    work.keep_archives(&releases).map_err(|e| e.to_string())?;

    let mut source_hash = releases[0].sha.clone();
    if releases.len() > 1
        || source_hash.starts_with("sha1:")
        || source_hash.starts_with("sha512:")
    {
        let mut h = Sha256::new();
        for rel in &releases {
            h.update(rel.sha.as_bytes());
            h.update(b"\n");
        }
        source_hash = hex::encode(h.finalize());
    }

    let key = Key {
        name: name.to_owned(),
        target: store.target_for(name).to_owned(),
        version: releases[0].version.clone(),
    };
    let dir = store.release_dir(&key).map_err(|e| e.to_string())?;
    let bin = store.path(&key).map_err(|e| e.to_string())?;

    if let Ok(marker) = fs::read_to_string(dir.join(".agclio-source-sha256")) {
        if marker.trim() == source_hash
            && require_component(name, &bin).is_ok()
            && (!is_cli_tool(name) || validate_cli_elf(&bin, &key.target).is_ok())
        {
            log(&format!("Reusing {name} {}", key.version));
            store.activate(&key).map_err(|e| e.to_string())?;
            if let Err(e) = work.clear_archives() {
                log(&format!("Cache cleanup: {e}"));
            }
            return Ok(key.version);
        }
    }

    let mut legacy_opencode = false;
    match fs::symlink_metadata(&dir) {
        Ok(_) => {
            if name == "opencode" && validate_cli_elf(&bin, &key.target).is_ok() {
                legacy_opencode = true;
            } else {
                return Err("existing unverified release; refusing overwrite".to_owned());
            }
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => return Err(e.to_string()),
    }

    let stage = work.create_stage_dir().map_err(|e| e.to_string())?;
    let stage_result = async {
        for rel in &releases {
            download_and_extract(&client, &work, rel, &mut log, |archive| {
                let res = if is_cli_tool(name) {
                    extract_cli(name, rel, archive, &stage, &key.target)
                } else if name == "rust" {
                    extract_rust(rel, archive, &stage)
                } else if name == "android-build-tools" {
                    File::open(archive)
                        .and_then(|mut f| write_tool_binary(&mut f, &stage, &rel.prefix))
                } else if name == "android-ndk-28" {
                    extract_ndk_part(rel, archive, &stage)
                } else if let Some(spec) = sdk_package_spec(name) {
                    extract_sdk(spec, archive, &stage)
                } else {
                    extract_standard_tool(name, rel, archive, &stage)
                };
                res.map_err(|e| e.to_string())
            })
            .await?;
        }

        if name == "rust" {
            require_executable(&stage.join("bin/cargo")).map_err(|e| e.to_string())?;
            let stdlib = stage.join("lib/rustlib").join(RUST_HOST).join("lib");
            if !stdlib.is_dir() {
                return Err("missing Rust standard library".to_owned());
            }
        }
        if name == "android-build-tools" {
            for &cmd in ANDROID_BUILD_COMMANDS {
                require_executable(&stage.join("bin").join(cmd)).map_err(|e| e.to_string())?;
            }
        }
        if name == "android-ndk-28" {
            adapt_ndk_build(&stage).map_err(|e| e.to_string())?;
            validate_ndk(&stage).map_err(|e| e.to_string())?;
        }

        let marker_path = stage.join(".agclio-source-sha256");
        fs::write(&marker_path, format!("{source_hash}\n")).map_err(|e| e.to_string())?;
        let _ = fs::set_permissions(&marker_path, fs::Permissions::from_mode(0o600));

        if legacy_opencode {
            let staged_bin = stage.join(entrypoint_for(name));
            if !same_cli_payload(&bin, &staged_bin).map_err(|e| e.to_string())? {
                return Err(
                    "existing OpenCode differs from the verified release; refusing overwrite"
                        .to_owned(),
                );
            }
            let dir_marker = dir.join(".agclio-source-sha256");
            fs::write(&dir_marker, format!("{source_hash}\n")).map_err(|e| e.to_string())?;
            let _ = fs::set_permissions(&dir_marker, fs::Permissions::from_mode(0o600));
            store.activate(&key).map_err(|e| e.to_string())?;
            let _ = fs::remove_dir_all(&stage);
        } else {
            store.publish(&key, &stage).map_err(|e| e.to_string())?;
        }
        Ok(())
    }
    .await;

    if let Err(err) = stage_result {
        let _ = fs::remove_dir_all(&stage);
        return Err(err);
    }

    log(&format!("Installed {name} {}", key.version));
    if let Err(e) = work.clear_archives() {
        log(&format!("Cache cleanup: {e}"));
    }
    Ok(key.version)
}

fn select_release(
    store: &Store,
    tool: &str,
    version: Option<&str>,
    target: Option<&str>,
) -> io::Result<()> {
    let _lock = ToolWorkspace::open(store, tool)?;
    let resolved_target = target.unwrap_or_else(|| store.target_for(tool));
    if !is_valid_segment(resolved_target) {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid component target"));
    }
    match version {
        Some(version) => store.activate(&Key {
            name: tool.to_owned(),
            target: resolved_target.to_owned(),
            version: version.to_owned(),
        }),
        None => store.deactivate(tool, resolved_target),
    }
}

fn inventory_payload<'a>(store: &Store, tools: impl IntoIterator<Item = &'a str>) -> serde_json::Value {
    let components: Vec<_> = tools.into_iter().map(|tool| store.inventory_tool(tool)).collect();
    serde_json::json!({
        "success": true,
        "storeRoot": store.root.to_string_lossy(),
        "target": TOOL_TARGET,
        "cliTarget": store.target_for("codex"),
        "components": components,
    })
}

/// App-owned one-shot component operations; no daemon, guest or Agent required.
/// Existing Go-compatible install flags retain their behavior.
pub async fn tool_main(args: &[String]) -> i32 {
    let server_managed = args.first().is_some_and(|v| v == "--server-managed");
    let args = if server_managed { &args[1..] } else { args };
    let make_store = |root: &str| {
        if server_managed { Store::for_server(root) } else { Store::new(root) }
    };
    if args.len() == 2 && Path::new(&args[0]).is_absolute() {
        let store = make_store(&args[0]);
        let inventory = match args[1].as_str() {
            "--inventory" => Some(inventory_payload(&store, ALL_SHARED_TOOLS.iter().chain(ALL_CLI_TOOLS.iter()).copied())),
            "--inventory-cli" => Some(inventory_payload(&store, ALL_CLI_TOOLS.iter().copied())),
            "--inventory-shared" => Some(inventory_payload(&store, ALL_SHARED_TOOLS.iter().copied())),
            _ => None,
        };
        if let Some(payload) = inventory {
            println!("{payload}");
            return 0;
        }
    }
    if !server_managed && args.len() == 3 && args[1] == "paseo" && Path::new(&args[0]).is_absolute()
        && let Some(body) = args[2].strip_prefix("--service-package-json=")
    {
        let request = match serde_json::from_str::<import::ServicePackage>(body) {
            Ok(request) => request,
            Err(error) => { eprintln!("{error}"); return 2; }
        };
        return match import::service_package(&make_store(&args[0]), request) {
            Ok(true) => 0,
            Ok(false) => 3,
            Err(error) => { eprintln!("{error}"); 1 }
        };
    }
    if args.len() < 2 || args.len() > 3 || !known_tool(&args[1]) || !Path::new(&args[0]).is_absolute() {
        eprintln!(
            "usage: component-tool [--server-managed] <absolute-store> <tool> [--inventory|--active-path|--accept-android-sdk-license|--clear-cache|--latest-version|--list-versions|--version=VERSION|--select=VERSION|--deactivate|--target=linux-arm64-musl|--deploy-cli-json=JSON|--capture-json=JSON] or component-tool [--server-managed] <absolute-store> --inventory|--inventory-cli|--inventory-shared"
        );
        return 2;
    }
    let tool = &args[1];
    if args.get(2).is_some_and(|flag| flag == "--inventory") {
        println!("{}", inventory_payload(&make_store(&args[0]), [tool.as_str()]));
        return 0;
    }
    if let Some(body) = args.get(2).and_then(|flag| flag.strip_prefix("--deploy-cli-json=")) {
        if server_managed || !is_cli_tool(tool) { return 2; }
        let mut request: DeployCli = match serde_json::from_str(body) {
            Ok(request) => request,
            Err(error) => { eprintln!("{error}"); return 2; }
        };
        let store = if request.query.abi == "arm64-v8a" && request.query.libc == "musl" {
            Store::for_arm64_musl(args[0].as_str())
        } else { make_store(&args[0]) };
        let _deployment = match ToolWorkspace::lock_deployment(&store, tool, &request.home) {
            Ok(lock) => lock,
            Err(error) => {
                eprintln!("Cannot start {tool} deployment: {error}");
                return if error.kind() == io::ErrorKind::WouldBlock { 75 } else { 1 };
            }
        };
        let verification = request.verification.take();
        return match deploy_cli(&store, tool, request, |line| {
            println!("{line}");
            let _ = io::stdout().flush();
        }).await {
            Ok(imported) => {
                println!("AGCLIO_CLI_DEPLOYMENT {}", serde_json::json!(imported));
                if let (Some(verification), Deployment::Imported(imported)) = (verification, imported) {
                    let executable = verification.runtime_home.join(imported.payload);
                    if let Err(error) = io::stdout().flush() { eprintln!("{error}"); return 1; }
                    verify_deployment(verification, &executable).await
                } else { 0 }
            }
            Err(error) => { eprintln!("{error}"); 1 }
        };
    }
    if let Some(body) = args.get(2).and_then(|flag| flag.strip_prefix("--capture-json=")) {
        if server_managed || !is_cli_tool(tool) {
            return 2;
        }
        return match serde_json::from_str::<import::CaptureRequest>(body)
            .map_err(io::Error::other)
            .and_then(|request| import::capture_cli(&make_store(&args[0]), tool, request))
        {
            Ok(version) => {
                println!("{}", serde_json::json!({"version": version}));
                0
            }
            Err(error) => {
                eprintln!("{error}");
                1
            }
        };
    }
    let cli_flag = args.get(2).map(String::as_str);
    let musl = !server_managed && is_cli_tool(tool)
        && cli_flag == Some("--target=linux-arm64-musl");
    let store = if musl { Store::for_arm64_musl(args[0].as_str()) } else { make_store(&args[0]) };

    if args.get(2).is_some_and(|v| v == "--active-path") {
        if !is_cli_tool(tool) {
            eprintln!("active path is only supported for Agent CLI components");
            return 2;
        }
        let target = store.target_for(tool);
        let marker = store.root.join(tool).join(target).join("active");
        // Distinguish no selection from a broken or unverified installation.
        match fs::symlink_metadata(&marker) {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return 3,
            Err(e) => { eprintln!("{e}"); return 1; }
            Ok(_) => {}
        }
        return match store.active(tool, target).and_then(|path| {
            validate_cli_elf(&path, target)?;
            Ok(path)
        }) {
            Ok(path) => { println!("{}", path.display()); 0 }
            Err(e) => { eprintln!("{e}"); 1 }
        };
    }

    if let Some(flag) = args.get(2) {
        if flag == "--deactivate" || flag.starts_with("--select=") {
            let version = flag.strip_prefix("--select=");
            if version.is_some_and(|v| !is_valid_segment(v)) {
                eprintln!("invalid tool version");
                return 2;
            }
            return match select_release(&store, tool, version, None) {
                Ok(()) => 0,
                Err(e) => {
                    eprintln!("{e}");
                    1
                }
            };
        }
    }

    if args.len() == 3 && args[2] == "--clear-cache" {
        match ToolWorkspace::open(&store, tool).and_then(|ws| ws.clear_archives()) {
            Ok(()) => {
                println!("Download cache cleared");
                return 0;
            }
            Err(e) => {
                eprintln!("{e}");
                return 1;
            }
        }
    }

    // Query the same publisher metadata used by installation, without downloading or changing the store.
    if args.len() == 3 && args[2] == "--latest-version" {
        if !is_cli_tool(tool) {
            eprintln!("latest-version is only supported for Agent CLI components");
            return 2;
        }
        let client = match build_http_client() {
            Ok(client) => client,
            Err(error) => {
                eprintln!("{error}");
                return 1;
            }
        };
        return match latest_tool(&client, tool, store.target_for(tool)).await {
            Ok(release) => {
                println!("AGCLIO_TOOL_VERSION {}", release.version);
                0
            }
            Err(error) => {
                eprintln!("{error}");
                1
            }
        };
    }

    if args.len() == 3 && args[2] == "--list-versions" {
        let client = match build_http_client() {
            Ok(c) => c,
            Err(e) => {
                eprintln!("{e}");
                return 1;
            }
        };
        match online_tool_versions(&client, tool).await {
            Ok(choices) => {
                for choice in choices {
                    println!("AGCLIO_TOOL_VERSION {}", choice.version);
                }
                return 0;
            }
            Err(e) => {
                eprintln!("{e}");
                return 1;
            }
        }
    }

    if args.len() == 3 && args[2].starts_with("--version=") {
        let version = args[2].trim_start_matches("--version=");
        if !versioned_tool(tool) || !is_valid_segment(version) {
            eprintln!("invalid or unsupported tool version");
            return 2;
        }
        return match install_tool_version(&store, tool, version, |line| {
            println!("{line}");
            let _ = io::stdout().flush();
        })
        .await
        {
            Ok(_) => 0,
            Err(e) => {
                eprintln!("{e}");
                1
            }
        };
    }

    let sdk = is_sdk_package(tool);
    if (sdk && (args.len() != 3 || args[2] != "--accept-android-sdk-license"))
        || (!sdk && args.len() != 2 && !musl)
    {
        eprintln!("explicit Android SDK license acceptance required for Google packages");
        return 2;
    }

    let log = |line: &str| {
        println!("{line}");
        let _ = io::stdout().flush();
    };
    let result = if !server_managed && is_cli_tool(tool) {
        match ToolWorkspace::open_wait(&store, tool) {
            Ok(work) => install_with_workspace(&store, tool, "", &work, log).await,
            Err(error) => Err(error.to_string()),
        }
    } else {
        install_tool_version(&store, tool, "", log).await
    };
    match result {
        Ok(version) => {
            println!("AGCLIO_TOOL_VERSION {version}");
            0
        },
        Err(e) => {
            eprintln!("{e}");
            1
        }
    }
}

// ============================================================================
// HTTP API for Components, Version Repository, and CLI Install/Update Jobs
// ============================================================================

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ComponentJob {
    pub id: String,
    pub tool: String,
    pub action: String,
    pub running: bool,
    pub exit_code: Option<i32>,
    pub downloaded_bytes: Option<u64>,
    pub version: Option<String>,
    pub log: String,
}

#[derive(Clone)]
pub struct ComponentsState {
    pub store: Store,
    jobs: Arc<Mutex<HashMap<String, tokio::sync::watch::Sender<ComponentJob>>>>,
}

impl ComponentsState {
    pub fn new(root: PathBuf, server_managed: bool) -> Self {
        Self {
            store: if server_managed { Store::for_server(root) } else { Store::new(root) },
            jobs: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    pub fn routes<S>(self) -> Router<S>
    where
        S: Clone + Send + Sync + 'static,
    {
        Router::new()
            .route("/api/components/inventory", get(http_inventory))
            .route("/api/components/versions", get(http_versions))
            .route("/api/components/select", post(http_select))
            .route("/api/components/clear-cache", post(http_clear_cache))
            .route("/api/components/install", post(http_install))
            .route("/api/components/jobs", get(http_jobs))
            .route("/api/components/jobs/{tool}", get(http_job_by_tool))
            .with_state(self)
    }
}

async fn http_inventory(State(state): State<ComponentsState>) -> Json<serde_json::Value> {
    let store = state.store.clone();
    match tokio::task::spawn_blocking(move || inventory_payload(&store, ALL_SHARED_TOOLS.iter().chain(ALL_CLI_TOOLS.iter()).copied())).await {
        Ok(payload) => Json(payload),
        Err(error) => Json(serde_json::json!({
            "success": false,
            "error": error.to_string(),
        })),
    }
}

#[derive(Deserialize)]
struct VersionsQuery {
    tool: String,
}

async fn http_versions(Query(q): Query<VersionsQuery>) -> Response {
    if !versioned_tool(&q.tool) {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({
                "success": false,
                "error": format!("online version selection is not supported for {}", q.tool),
            })),
        )
            .into_response();
    }
    let client = match build_http_client() {
        Ok(c) => c,
        Err(e) => {
            return (
                StatusCode::INTERNAL_SERVER_ERROR,
                Json(serde_json::json!({"success": false, "error": e})),
            )
                .into_response()
        }
    };
    match online_tool_versions(&client, &q.tool).await {
        Ok(choices) => {
            let versions: Vec<String> = choices.into_iter().map(|c| c.version).collect();
            Json(serde_json::json!({
                "success": true,
                "tool": q.tool,
                "versions": versions,
            }))
            .into_response()
        }
        Err(e) => (
            StatusCode::BAD_GATEWAY,
            Json(serde_json::json!({"success": false, "error": e})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
struct SelectRequest {
    tool: String,
    version: serde_json::Value,
    #[serde(default)]
    target: Option<String>,
}

fn invalid_body(error: JsonRejection) -> Response {
    (
        error.status(),
        Json(serde_json::json!({"success": false, "error": error.body_text()})),
    )
        .into_response()
}

async fn http_select(
    State(state): State<ComponentsState>,
    body: Result<Json<SelectRequest>, JsonRejection>,
) -> Response {
    let Json(req) = match body {
        Ok(body) => body,
        Err(error) => return invalid_body(error),
    };
    if !known_tool(&req.tool) {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"success": false, "error": "unknown tool"})),
        )
            .into_response();
    }
    let res = match &req.version {
        serde_json::Value::Null => select_release(&state.store, &req.tool, None, req.target.as_deref()),
        serde_json::Value::String(v) => select_release(&state.store, &req.tool, Some(v.as_str()), req.target.as_deref()),
        _ => Err(io::Error::other("version must be a string or null")),
    };
    match res {
        Ok(()) => Json(serde_json::json!({
            "success": true,
            "inventory": state.store.inventory_tool(&req.tool),
        }))
        .into_response(),
        Err(e) => (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
struct ClearCacheRequest {
    tool: String,
}

async fn http_clear_cache(
    State(state): State<ComponentsState>,
    body: Result<Json<ClearCacheRequest>, JsonRejection>,
) -> Response {
    let Json(req) = match body {
        Ok(body) => body,
        Err(error) => return invalid_body(error),
    };
    if !known_tool(&req.tool) {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"success": false, "error": "unknown tool"})),
        )
            .into_response();
    }
    match ToolWorkspace::open(&state.store, &req.tool).and_then(|ws| ws.clear_archives()) {
        Ok(()) => Json(serde_json::json!({
            "success": true,
            "message": "Download cache cleared",
        }))
        .into_response(),
        Err(e) => (
            StatusCode::CONFLICT,
            Json(serde_json::json!({"success": false, "error": e.to_string()})),
        )
            .into_response(),
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct InstallRequest {
    tool: String,
    #[serde(default)]
    action: Option<String>,
    #[serde(default)]
    version: Option<String>,
    #[serde(default)]
    accept_sdk_license: bool,
}

async fn http_install(
    State(state): State<ComponentsState>,
    body: Result<Json<InstallRequest>, JsonRejection>,
) -> Response {
    let Json(req) = match body {
        Ok(body) => body,
        Err(error) => return invalid_body(error),
    };
    if !known_tool(&req.tool) {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"success": false, "error": "unknown tool"})),
        )
            .into_response();
    }
    let action = req.action.as_deref().unwrap_or("install");
    if !matches!(action, "install" | "update") {
        return (StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"success": false, "error": "invalid component action"}))).into_response();
    }
    if is_sdk_package(&req.tool) && !req.accept_sdk_license {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({
                "success": false,
                "error": "explicit Android SDK license acceptance required for Google packages",
            })),
        )
            .into_response();
    }
    if let Some(ref v) = req.version {
        if !versioned_tool(&req.tool) || !is_valid_segment(v) {
            return (
                StatusCode::BAD_REQUEST,
                Json(serde_json::json!({
                    "success": false,
                    "error": "invalid or unsupported tool version",
                })),
            )
                .into_response();
        }
    }

    let (initial, job_state) = {
        let mut jobs = state.jobs.lock().unwrap_or_else(|e| e.into_inner());
        if jobs.get(&req.tool).is_some_and(|j| j.borrow().running) {
            return (
                StatusCode::CONFLICT,
                Json(serde_json::json!({
                    "success": false,
                    "error": "component operation already running",
                })),
            )
                .into_response();
        }
        let job = ComponentJob {
            id: format!("{}-{}", std::process::id(), std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH).unwrap_or_default().as_nanos()),
            tool: req.tool.clone(),
            action: action.to_owned(),
            running: true,
            exit_code: None,
            downloaded_bytes: None,
            version: req.version.clone(),
            log: String::new(),
        };
        let (sender, _) = tokio::sync::watch::channel(job.clone());
        jobs.insert(req.tool.clone(), sender.clone());
        (job, sender)
    };

    let store = state.store.clone();
    let tool = req.tool.clone();
    let requested = req.version.unwrap_or_default();

    tokio::spawn(async move {
        let result = install_tool_version(&store, &tool, &requested, |line| {
            job_state.send_modify(|job| {
                if let Some(bytes_str) = line.strip_prefix("AGCLIO_DOWNLOAD_BYTES ") {
                    if let Ok(b) = bytes_str.trim().parse::<u64>() {
                        job.downloaded_bytes = Some(b);
                        return;
                    }
                }
                if !job.log.is_empty() {
                    job.log.push('\n');
                }
                job.log.push_str(line);
                if job.log.len() > 64 * 1024 {
                    let mut start = job.log.len() - 64 * 1024;
                    while !job.log.is_char_boundary(start) { start += 1; }
                    job.log = job.log[start..].to_owned();
                }
            });
        })
        .await;

        job_state.send_modify(|job| {
            job.running = false;
            match result {
                Ok(ver) => {
                    job.exit_code = Some(0);
                    job.version = Some(ver);
                }
                Err(err) => {
                    job.exit_code = Some(1);
                    if !job.log.is_empty() {
                        job.log.push('\n');
                    }
                    job.log.push_str(&err);
                }
            }
        });
    });

    Json(serde_json::json!({
        "success": true,
        "job": initial,
    }))
    .into_response()
}

async fn http_jobs(State(state): State<ComponentsState>) -> Json<serde_json::Value> {
    let jobs = state.jobs.lock().unwrap_or_else(|e| e.into_inner());
    let list: Vec<ComponentJob> = jobs.values().map(|job| job.borrow().clone()).collect();
    Json(serde_json::json!({
        "success": true,
        "jobs": list,
    }))
}

#[derive(Deserialize, Default)]
struct JobQuery {
    #[serde(default)]
    wait_ms: u64,
    id: Option<String>,
}

async fn http_job_by_tool(
    State(state): State<ComponentsState>,
    AxumPath(tool): AxumPath<String>,
    Query(query): Query<JobQuery>,
) -> Json<serde_json::Value> {
    let receiver = state.jobs.lock().unwrap_or_else(|e| e.into_inner())
        .get(&tool).map(|job| job.subscribe());
    let job = if let Some(mut receiver) = receiver {
        let initial = receiver.borrow_and_update().clone();
        if query.id.as_ref().is_some_and(|id| id != &initial.id) {
            None
        } else {
            if initial.running && query.wait_ms > 0 {
                let _ = tokio::time::timeout(Duration::from_millis(query.wait_ms.min(25_000)), receiver.changed()).await;
            }
            let snapshot = receiver.borrow().clone();
            Some(snapshot)
        }
    } else { None };
    Json(serde_json::json!({"success": true, "job": job}))
}


#[cfg(test)]
mod cli_worker_tests {
    use super::*;

    #[test]
    fn verification_plan_targets_the_imported_executable() {
        let target = Path::new("/root/.local/share/agclio/cli/opencode/generation/package/opencode");
        let line = format!("{}\n", serde_json::json!({
            "cwd": "/host/files", "argv": ["/host/proot", "-0", target.to_str().unwrap(), "--version"],
            "env": {"HOME": "/host/files"}
        }));
        assert!(read_verification_launch(line.as_bytes(), target).is_ok());
        assert!(read_verification_launch(line.as_bytes(), Path::new("/root/.local/bin/opencode")).is_err());
        assert!(read_verification_launch(line.trim_end().as_bytes(), target).is_err());
    }

    #[tokio::test]
    async fn verification_output_retains_only_the_diagnostic_tail() {
        let mut data = vec![b'a'; 4096];
        data[4095] = b'z';
        let tail = verification_output(data.as_slice()).await.unwrap();
        assert_eq!(tail.len(), 1024);
        assert_eq!(tail.last(), Some(&b'z'));
    }

    #[tokio::test]
    async fn offline_deployment_preserves_external_script_without_repository_release() {
        let temp = tempfile::tempdir().unwrap();
        let store = Store::new(temp.path().join("components"));
        let home = temp.path().join("home");
        fs::create_dir(&home).unwrap();
        let executable = home.join("opencode");
        fs::write(&executable, b"#!/bin/sh\nexit 0\n").unwrap();
        fs::set_permissions(&executable, fs::Permissions::from_mode(0o700)).unwrap();
        let request = |existing| DeployCli {
            home: home.clone(), preparation_lock: None, termux: None, existing,
            action: DeployAction::Import, verification: None,
            query: store::CliReleaseQuery {
                abi: "arm64-v8a".into(), libc: "glibc".into(), allow_glibc_loader: false, version: None,
            },
        };
        let existing = import::ExistingCli { path: executable.clone(), executable: "/root/opencode".into(), version: None };
        let result = deploy_cli(&store, "opencode", request(Some(existing)), |_| {}).await.unwrap();
        assert!(matches!(result, Deployment::Existing { existing: true, version: None, .. }));
        assert!(matches!(deploy_cli(&store, "opencode", request(None), |_| {}).await.unwrap(),
            Deployment::Missing { missing: true }));
        assert_eq!(fs::read(&executable).unwrap(), b"#!/bin/sh\nexit 0\n");
        assert!(!home.join(".local/bin/opencode").exists());
    }

    #[tokio::test]
    async fn deployment_selects_and_imports_without_downloading_or_changing_repository_selection() {
        let temp = tempfile::tempdir().unwrap();
        let store = Store::new(temp.path().join("components"));
        let home = temp.path().join("home");
        fs::create_dir(&home).unwrap();
        let directory = store.root.join("opencode/linux-arm64/1.2.3");
        fs::create_dir_all(&directory).unwrap();
        let mut elf = [0u8; 64];
        elf[..6].copy_from_slice(b"\x7fELF\x02\x01");
        elf[16..18].copy_from_slice(&3u16.to_le_bytes());
        elf[18..20].copy_from_slice(&183u16.to_le_bytes());
        elf[54..56].copy_from_slice(&56u16.to_le_bytes());
        fs::write(directory.join("opencode"), elf).unwrap();
        fs::set_permissions(directory.join("opencode"), fs::Permissions::from_mode(0o700)).unwrap();
        fs::write(directory.join(".agclio-source-sha256"), format!("{}\n", "a".repeat(64))).unwrap();
        let request = |version: &str| DeployCli {
            home: home.clone(),
            preparation_lock: Some(temp.path().join("preparation.lock")), termux: None, existing: None,
            action: DeployAction::Select, verification: None,
            query: store::CliReleaseQuery {
                abi: "arm64-v8a".into(), libc: "glibc".into(), allow_glibc_loader: false,
                version: Some(version.into()),
            },
        };
        assert!(matches!(deploy_cli(&store, "opencode", request("missing"), |_| {}).await.unwrap(),
            Deployment::Missing { .. }));
        let Deployment::Imported(selected) = deploy_cli(&store, "opencode", request("1.2.3"), |_| {}).await.unwrap()
            else { panic!("expected native import") };
        assert_eq!(selected.version, "1.2.3");
        assert_eq!(home.join(selected.payload), home.join(".local/bin/opencode").canonicalize().unwrap());
        assert!(store.active("opencode", TOOL_TARGET).is_err());
    }

    #[test]
    fn inventory_only_reads_requested_components() {
        let temp = tempfile::tempdir().unwrap();
        let store = Store::new(temp.path());
        let payload = inventory_payload(&store, ["opencode"]);
        let components = payload["components"].as_array().unwrap();
        assert_eq!(components.len(), 1);
        assert_eq!(components[0]["tool"], "opencode");
        let cli = inventory_payload(&store, ALL_CLI_TOOLS.iter().copied());
        assert_eq!(cli["components"].as_array().unwrap().len(), ALL_CLI_TOOLS.len());
        assert!(cli["components"].as_array().unwrap().iter().all(|item|
            item["tool"].as_str().is_some_and(is_cli_tool)));
    }

    #[tokio::test]
    async fn job_watch_returns_native_completion_and_never_follows_replacement() {
        let temp = tempfile::tempdir().unwrap();
        let state = ComponentsState::new(temp.path().to_path_buf(), true);
        let initial = ComponentJob {
            id: "original".into(), tool: "codex".into(), action: "install".into(),
            running: true, exit_code: None, downloaded_bytes: None,
            version: None, log: String::new(),
        };
        let (sender, _) = tokio::sync::watch::channel(initial.clone());
        state.jobs.lock().unwrap().insert("codex".into(), sender.clone());
        let follow = http_job_by_tool(State(state.clone()), AxumPath("codex".into()),
            Query(JobQuery { wait_ms: 1000, id: Some(initial.id.clone()) }));
        tokio::pin!(follow);
        tokio::select! {
            biased;
            _ = &mut follow => panic!("running job did not wait"),
            _ = tokio::task::yield_now() => {},
        }
        sender.send_modify(|job| {
            job.running = false;
            job.exit_code = Some(0);
            job.version = Some("1.2.3".into());
        });
        let mut replacement = initial;
        replacement.id = "replacement".into();
        let (next, _) = tokio::sync::watch::channel(replacement);
        state.jobs.lock().unwrap().insert("codex".into(), next);
        let completed = follow.await.0;
        assert_eq!(completed["job"]["id"], "original");
        assert_eq!(completed["job"]["exitCode"], 0);
        let missing = http_job_by_tool(State(state), AxumPath("codex".into()),
            Query(JobQuery { wait_ms: 1000, id: Some("original".into()) })).await.0;
        assert!(missing["job"].is_null());
    }

    #[tokio::test]
    async fn cli_worker_reuses_release_published_while_waiting() {
        let temp = tempfile::tempdir().unwrap();
        let store = Store::for_arm64_musl(temp.path());
        let key = Key {
            name: "opencode".into(),
            target: store.target_for("opencode").into(),
            version: "1.2.3".into(),
        };
        let work = ToolWorkspace::open(&store, "opencode").unwrap();
        let stage = work.create_stage_dir().unwrap();
        let mut elf = [0u8; 64];
        elf[..6].copy_from_slice(b"\x7fELF\x02\x01");
        elf[16..18].copy_from_slice(&3u16.to_le_bytes());
        elf[18..20].copy_from_slice(&183u16.to_le_bytes());
        elf[54..56].copy_from_slice(&56u16.to_le_bytes());
        let bin = stage.join("opencode");
        fs::write(&bin, elf).unwrap();
        fs::set_permissions(&bin, fs::Permissions::from_mode(0o700)).unwrap();
        fs::write(stage.join(".agclio-source-sha256"), format!("{}\n", "a".repeat(64))).unwrap();

        // Simulate another environment's worker publishing while it owns the lock.
        let publisher_store = store.clone();
        let publisher_key = key.clone();
        let publisher = std::thread::spawn(move || {
            publisher_store.publish(&publisher_key, &stage).unwrap();
            drop(work);
        });
        let mut log = Vec::new();
        let query = store::CliReleaseQuery {
            abi: "arm64-v8a".into(), libc: "musl".into(), allow_glibc_loader: false,
            version: None,
        };
        let work = ToolWorkspace::open_wait(&store, "opencode").unwrap();
        let release = prepare_cli_release(&store, "opencode", &work, query, true, |line| log.push(line.to_owned()))
            .await.unwrap();
        publisher.join().unwrap();

        assert_eq!(release.version, key.version);
        assert_eq!(release.directory.join(release.entry), store.active("opencode", &key.target).unwrap());
        assert_eq!(log, vec!["Reusing opencode 1.2.3".to_owned()]);
        assert!(store.active("opencode", &key.target).is_ok());
        assert!(store.active("opencode", TOOL_TARGET).is_err());
    }
}
