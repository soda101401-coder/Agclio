mod download;
pub mod extract;
mod http;
mod import;
mod jobs;
mod environment;
pub mod sources;
pub mod store;
pub mod workspace;

pub(crate) use http::ComponentsState;
use download::download_and_extract;

use crate::components::{
    extract::{same_cli_payload, validate_cli_elf, write_tool_binary},
    sources::{
        adapt_ndk_build, android_build_releases, build_http_client, extract_cli, extract_ndk_part,
        extract_rust, extract_sdk, extract_standard_tool, github_source, google_sdk_release,
        latest_tool, ndk_releases, online_tool_versions, resolve_tool_version, rust_releases,
        sdk_package_spec, validate_ndk, versioned_tool, ToolRelease, ANDROID_BUILD_COMMANDS,
        RUST_HOST,
    },
    store::{
        entrypoint_for, is_cli_tool, is_sdk_package, is_valid_segment,
        require_component, require_executable, Key, Store,
        TOOL_TARGET,
    },
    workspace::ToolWorkspace,
};
use reqwest::Client;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    fs::{self, File},
    io::{self, BufRead, Read, Write},
    os::unix::fs::PermissionsExt,
    path::{Path, PathBuf},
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

pub const ALL_CLI_TOOLS: &[&str] = &["codex", "claude", "opencode", "agy", "dsh", "gh"];

pub fn known_tool(name: &str) -> bool {
    name == "codex-acp"
        || is_cli_tool(name)
        || matches!(name, "node" | "go" | "rust" | "android-build-tools")
        || github_source(name).is_some()
        || is_sdk_package(name)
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
    if tool == "dsh" {
        return Err("DSH CLI requires Node/npm installation before repository import".to_owned());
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
    #[serde(default)] job:Option<jobs::DeploymentScope>,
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

fn read_deployment_reply<T: serde::de::DeserializeOwned>(input: impl BufRead, limit: usize) -> io::Result<T> {
    let mut encoded = Vec::new();
    input.take((limit + 1) as u64).read_until(b'\n', &mut encoded)?;
    if encoded.len() > limit || encoded.last() != Some(&b'\n') {
        return Err(io::Error::other("Missing or oversized component worker reply"));
    }
    serde_json::from_slice(&encoded).map_err(io::Error::other)
}

// Version checks and installation must resolve the same publisher/target metadata.
async fn current_component_releases(client: &Client, store: &Store, name: &str) -> Result<Vec<ToolRelease>, String> {
    if name == "rust" {
        rust_releases(client).await
    } else if name == "android-build-tools" {
        android_build_releases(client).await
    } else if name == "android-ndk-28" {
        ndk_releases(client).await
    } else if is_sdk_package(name) {
        Ok(vec![google_sdk_release(client, name).await?])
    } else {
        Ok(vec![latest_tool(client, name, store.target_for(name)).await?])
    }
}

pub(crate) async fn latest_component_version(client: &Client, store: &Store, name: &str) -> Result<String, String> {
    match current_component_releases(client, store, name).await {
        Ok(releases) => releases
            .into_iter()
            .next()
            .map(|release| release.version)
            .ok_or_else(|| "empty release".to_owned()),
        Err(error) => {
            if (error.contains("HTTP 403:") || error.contains("HTTP 429:"))
                && let Some(repo) = sources::github_release_repo(name, store.target_for(name))
                && let Ok(tag) = sources::github_latest_tag_via_redirect(client, repo).await
            {
                return Ok(tag);
            }
            Err(error)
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
    if name == "dsh" {
        return Err("DSH CLI must be installed via npm and published to the component store".to_owned());
    }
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
    } else {
        current_component_releases(&client, store, name).await?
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
            if let Ok(removed) = store.prune_other_versions(&key) {
                if removed > 0 {
                    log(&format!("Cleaned {removed} older {name} release(s)"));
                }
            }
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
        for (index, rel) in releases.iter().enumerate() {
            if releases.len() > 1 {
                log(&format!("AGCLIO_DOWNLOAD_PART {} {}", index + 1, releases.len()));
            }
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
    if let Ok(removed) = store.prune_other_versions(&key) {
        if removed > 0 {
            log(&format!("Cleaned {removed} older {name} release(s)"));
        }
    }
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
    // Local supervised Android worker only. Filesystem paths are never accepted on public HTTP.
    if !server_managed && args.len()==2 && Path::new(&args[0]).is_absolute(){
        let result=if args[1]=="--deployment-jobs"{Some(Ok(jobs::deployment_list(&make_store(&args[0]))))}else if let Some(body)=args[1].strip_prefix("--deployment-attest-json="){Some(serde_json::from_str::<serde_json::Value>(body).map_err(io::Error::other).and_then(|v|jobs::deployment_attest(&make_store(&args[0]),&v)))}else if let Some(body)=args[1].strip_prefix("--environment-json="){Some(serde_json::from_str::<environment::Request>(body).map_err(io::Error::other).and_then(environment::inspect))}else if let Some(body)=args[1].strip_prefix("--acp-route-json="){Some(serde_json::from_str::<serde_json::Value>(body).map_err(io::Error::other).and_then(|v|environment::acp_route(&v)))}else{None};
        if let Some(result)=result{return match result{Ok(v)=>{println!("{v}");0},Err(e)=>{eprintln!("{e}");1}};}
    }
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
        let request: DeployCli = match serde_json::from_str(body) {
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
        let mut receipt=match request.job.as_ref(){Some(scope)=>match jobs::DeploymentReceipt::start(&store,tool,scope,request.home.clone(),match request.action{DeployAction::Install=>"install",DeployAction::Update=>"update",DeployAction::Select=>"select",DeployAction::Import=>"import"},request.query.version.clone()){Ok(r)=>Some(r),Err(e)=>{eprintln!("{e}");return 1;}},None=>None};
        let result=deploy_cli(&store,tool,request,|line|{if let Some(r)=receipt.as_mut(){r.output(line);}println!("{line}");let _=io::stdout().flush();}).await.map(|imported|serde_json::json!(imported));
        if let Some(r)=receipt.as_mut(){if let Err(e)=r.finish(&store,result.as_ref().map(Clone::clone).map_err(String::as_str)){eprintln!("Native deployment receipt error: {e}");return 1;}}
        return match result{Ok(imported)=>{println!("AGCLIO_CLI_DEPLOYMENT {imported}");0},Err(error)=>{eprintln!("{error}");1}};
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
        && matches!(cli_flag, Some("--target=linux-arm64-musl" | "--latest-version=linux-arm64-musl"));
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
            if tool != "dsh" {
                validate_cli_elf(&path, target)?;
            }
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
    if matches!(cli_flag, Some("--latest-version")) || (musl && cli_flag == Some("--latest-version=linux-arm64-musl")) {
        let client = match build_http_client() {
            Ok(client) => client,
            Err(error) => {
                eprintln!("{error}");
                return 1;
            }
        };
        return match latest_component_version(&client, &store, tool).await {
            Ok(version) => {
                println!("AGCLIO_TOOL_VERSION {version}");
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

#[cfg(test)]
mod cli_worker_tests;
