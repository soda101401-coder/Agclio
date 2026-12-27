mod auth;
mod bootstrap;
mod auth_callback;
mod acp_host;
mod codex_attachment;
mod runtime_stdio;
mod codex_stdio;
mod codex_host;
mod claude_stdio;
mod agy_hub;
mod agy_hub_owner;
mod agy_hub_image;
mod agy_hub_feedback;
mod agy_native_feedback;
mod agy_hub_host;
mod agy_hub_accounts;
mod agy_hub_rpc;
mod codex_turn_meta;
mod components;
mod loopback_proxy;
mod opencode_proxy;
mod opencode_config;
mod opencode_host;
mod opencode_models;
mod paseo_host;
mod daemon_host;
mod dsh_host;
mod cli_controls;
mod permissions;
mod server_info;
pub(crate) mod protocols;
pub(crate) mod trajectory;
mod session_runtime;
mod idle_retirement;
mod voice_service;
mod services;
#[cfg(test)]
mod tests;

use axum::{extract::State, middleware, routing::{any, get}, Json, Router};
use chrono::{SecondsFormat, Utc};
use serde::Serialize;
use std::{
    env,
    error::Error,
    io::{self, Write},
    net::{Ipv4Addr, SocketAddrV4},
    path::PathBuf,
    sync::Arc,
    time::{Duration, Instant},
};
use tokio::{net::TcpListener, sync::watch};

#[derive(Serialize)]
struct Health {
    status: &'static str,
    timestamp: String,
    version: String,
    backend: &'static str,
}

fn version() -> String {
    let app: serde_json::Value =
        serde_json::from_str(include_str!("../../../version.json")).unwrap_or_default();
    // The value comes from the same source version file consumed by the Go build.
    app["version_name"]
        .as_str()
        .map(str::trim)
        .filter(|version| !version.is_empty())
        .unwrap_or("unknown")
        .to_owned()
}

#[derive(Clone)]
struct BridgeState {
    version: String,
    started: Instant,
    info: Arc<server_info::ServerInfo>,
    shutdown_requested: watch::Sender<bool>,
    capabilities: Vec<&'static str>,
}

pub(crate) fn timestamp() -> String {
    Utc::now().to_rfc3339_opts(SecondsFormat::Secs, true)
}

async fn health(State(state): State<BridgeState>) -> Json<Health> {
    Json(Health {
        status: "ok",
        timestamp: timestamp(),
        version: state.version,
        backend: "rust",
    })
}

async fn status(State(state): State<BridgeState>) -> Json<serde_json::Value> {
    Json(serde_json::json!({
        "status": "ok",
        "backend": "rust",
        "mode": "standalone",
        "uptime": state.started.elapsed().as_secs_f64(),
        "pid": std::process::id(),
        "timestamp": timestamp(),
        "version": state.version,
        "capabilities": state.capabilities,
        "hub": {
            "active": false,
            "status": "stopped",
            "port": "1235",
            "csrf_token": "",
            "address": "http://127.0.0.1:1235",
            "error": "",
            "logs": null
        },
        "pool": {"activeSessions": 0, "instances": []}
    }))
}

async fn request_shutdown(State(state): State<BridgeState>) -> Json<serde_json::Value> {
    state.shutdown_requested.send_replace(true);
    Json(serde_json::json!({
        "success": true,
        "message": "Agclio Rust local bridge is shutting down..."
    }))
}

#[derive(Serialize)]
struct Ready {
    protocol: &'static str,
    backend: &'static str,
    mode: &'static str,
    port: u16,
    pid: u32,
    #[serde(skip_serializing_if = "Option::is_none")]
    nonce: Option<String>,
    capabilities: Vec<&'static str>,
    #[serde(rename = "codexError", skip_serializing_if = "Option::is_none")]
    codex_error: Option<String>,
}

fn main() -> Result<(), Box<dyn Error>> {
    let mut args: Vec<_> = env::args().skip(1).collect();
    if args.first().is_some_and(|arg| arg == bootstrap::ARG) {
        if args.len() != 2 { return Err("Android bootstrap must be the only launch argument".into()); }
        bootstrap::install(std::path::Path::new(&args[1]))?;
        // Android never self-advertises a fixed port or server-managed mode.
        args = vec!["--port".to_owned(), "0".to_owned()];
    }
    if args.first().is_some_and(|mode| mode == "attachment-index-v1") {
        if args.len() != 2 { return Err("missing attachment index directory".into()); }
        services::attachment_resources::run(std::path::Path::new(&args[1]))?;
        return Ok(());
    }
    if args.as_slice() == ["team-roles-tool"] {
        services::team_control::run_roles_tool()?;
        return Ok(());
    }
    if args.as_slice() == ["team-group-files-tool"] {
        services::team_control::run_group_files_tool()?;
        return Ok(());
    }
    // The CLI invokes feedback hooks as one-shot commands, not a new host.
    // Dispatch before creating the asynchronous server runtime.
    if args.first().is_some_and(|mode| mode == "native-feedback-v1") {
        std::process::exit(match agy_native_feedback::run(&args[1..]) {
            Ok(code) => code,
            Err(error) => {
                eprintln!("AGY native feedback: {error}");
                125
            }
        });
    }
    run_bridge(args)
}

fn run_bridge(args: Vec<String>) -> Result<(), Box<dyn Error>> {
    let workers = std::thread::available_parallelism()
        .map(|n| n.get().clamp(4, 8))
        .unwrap_or(4);
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(workers)
        .enable_all()
        .build()?;
    runtime.block_on(run_bridge_async(args))
}

async fn run_bridge_async(args: Vec<String>) -> Result<(), Box<dyn Error>> {
    if args.as_slice() == ["voice-audio-v1"] {
        voice_service::run_audio_worker().await?;
        return Ok(());
    }
    if args.first().map(String::as_str) == Some("paseo-config") {
        match services::paseo_config::run(&args[1..]) {
            Ok(true) => return Ok(()),
            Ok(false) => std::process::exit(1),
            Err(error) => {
                eprintln!("Paseo config failed: {error}");
                std::process::exit(1);
            }
        }
    }



    // Standalone component downloader / CLI installer / version repository subcommand.
    // Compatible with the legacy Go `component-tool` CLI contract.
    if args.first().map(String::as_str) == Some("component-tool") {
        let code = components::tool_main(&args[1..]).await;
        std::process::exit(code);
    }

    if args.first().map(String::as_str) == Some("bootstrap-backup") {
        if let Err(error) = services::project_backup::run_bootstrap(&args[1..]) {
            eprintln!("Termux environment backup failed: {error}");
            std::process::exit(1);
        }
        return Ok(());
    }

    if matches!(args.first().map(String::as_str), Some("chat-backup" | "chat-restore")) {
        if let Err(error) = services::project_backup::run_chats(&args[1..], args[0] == "chat-restore") {
            eprintln!("AGY archive operation failed: {error}");
            std::process::exit(1);
        }
        return Ok(());
    }

    if args.first().map(String::as_str) == Some("project-restore") {
        if let Err(error) = services::project_backup::run_restore(&args[1..]) {
            eprintln!("Project restore failed: {error}");
            std::process::exit(1);
        }
        return Ok(());
    }

    if args.first().map(String::as_str) == Some("project-backup") {
        if let Err(error) = services::project_backup::run(&args[1..]) {
            eprintln!("Project backup failed: {error}");
            std::process::exit(1);
        }
        return Ok(());
    }

    let mut server_managed = false;
    let mut port_arg: Option<String> = None;
    let mut token_file: Option<PathBuf> = None;
    let mut opencode_endpoint_file: Option<PathBuf> = None;
    let mut opencode_port: Option<u16> = None;
    let mut opencode_password_file: Option<PathBuf> = None;
    let mut opencode_stdio_arg: Option<(String,String)> = None;
    let mut agy_hub_arg: Option<(String,String,u16)> = None;
    let mut codex_stdio_arg: Option<(String, String)> = None;
    let mut claude_stdio_arg: Option<(String, String)> = None;
    let mut codex_plan_arg: Option<(String, String)> = None;
    let mut components_dir_arg: Option<PathBuf> = None;
    let mut projects_dir_arg: Option<PathBuf> = None;
    let mut workspace_dir_arg: Option<PathBuf> = None;
    let mut home_dir_arg: Option<PathBuf> = None;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--server-managed" => {
                server_managed = true;
                i += 1;
            }
            "--port" if i + 1 < args.len() => {
                port_arg = Some(args[i + 1].clone());
                i += 2;
            }
            "--token-file" if i + 1 < args.len() => {
                token_file = Some(PathBuf::from(&args[i + 1]));
                i += 2;
            }
            "--opencode-endpoint-file" if i + 1 < args.len() => {
                opencode_endpoint_file = Some(PathBuf::from(&args[i + 1]));
                i += 2;
            }
            "--opencode-port" if i + 1 < args.len() => {
                opencode_port = Some(args[i + 1].parse()?);
                i += 2;
            }
            "--opencode-password-file" if i + 1 < args.len() => {
                opencode_password_file = Some(PathBuf::from(&args[i + 1]));
                i += 2;
            }
            "--agy-hub" if i + 3 < args.len() => {
                agy_hub_arg=Some((args[i+1].clone(),args[i+2].clone(),args[i+3].parse()?));
                i+=4;
            }
            "--opencode-stdio" if i + 2 < args.len() => {
                opencode_stdio_arg = Some((args[i+1].clone(),args[i+2].clone()));
                i += 3;
            }
            "--claude-stdio" if i + 2 < args.len() => {
                claude_stdio_arg = Some((args[i + 1].clone(), args[i + 2].clone()));
                i += 3;
            }
            "--codex-stdio" if i + 2 < args.len() => {
                codex_stdio_arg = Some((args[i + 1].clone(), args[i + 2].clone()));
                i += 3;
            }
            "--codex-launch-plan" if i + 2 < args.len() => {
                codex_plan_arg = Some((args[i + 1].clone(), args[i + 2].clone()));
                i += 3;
            }
            "--components-dir" if i + 1 < args.len() => {
                components_dir_arg = Some(PathBuf::from(&args[i + 1]));
                i += 2;
            }
            "--projects-dir" if i + 1 < args.len() => {
                projects_dir_arg = Some(PathBuf::from(&args[i + 1]));
                i += 2;
            }
            "--workspace-dir" if i + 1 < args.len() => {
                workspace_dir_arg = Some(PathBuf::from(&args[i + 1]));
                i += 2;
            }
            "--home-dir" if i + 1 < args.len() => {
                home_dir_arg = Some(PathBuf::from(&args[i + 1]));
                i += 2;
            }
            _ => {
                return Err(format!(
                    "usage: agclio-local-bridge (component-tool <store> <tool> [...] | --port PORT [--server-managed] [--token-file PATH] [--home-dir PATH] [--workspace-dir PATH] [--projects-dir PATH] [--components-dir PATH] [--opencode-endpoint-file PATH | --opencode-port PORT --opencode-password-file PATH | --opencode-stdio RUNTIME_CORE OPENCODE] [--codex-stdio RUNTIME_CORE CODEX | --codex-launch-plan RUNTIME_CORE FILE] [--claude-stdio RUNTIME_CORE CLAUDE] [--agy-hub RUNTIME_CORE AGY PORT]) (unexpected arg: {})",
                    args[i]
                )
                .into());
            }
        }
    }

    if let Some(config) = bootstrap::android() {
        token_file = Some(config.bridge_token_file.clone());
        home_dir_arg = Some(config.files_dir.clone());
        workspace_dir_arg = Some(config.projects_dir());
        projects_dir_arg = Some(config.projects_dir());
        components_dir_arg = Some(config.components_dir());
    }
    let Some(port) = port_arg else {
        return Err("missing required --port argument".into());
    };
    // An externally supervised server must never expose unauthenticated business routes.
    if server_managed && token_file.is_none() {
        return Err("--server-managed requires --token-file".into());
    }
    let auth = match token_file {
        Some(path) => Some(auth::Auth::from_file(&path)?),
        None => None,
    };
    let host_core = bootstrap::runtime_core();
    let mut opencode = match (opencode_endpoint_file, opencode_port, opencode_password_file) {
        (Some(file), None, None) => Some(opencode_proxy::OpenCodeProxy::published(file)?),
        (None, Some(p), Some(pw)) => Some(opencode_proxy::OpenCodeProxy::new(p, &pw)?),
        (None, None, None) if host_core.is_some() => Some(opencode_proxy::OpenCodeProxy::managed()?),
        (None, None, None) => None,
        _ => return Err("invalid OpenCode upstream arguments".into()),
    };
    let direct_codex = match (codex_stdio_arg, codex_plan_arg) {
        (Some((core, exe)), None) => Some((core, codex_stdio::LaunchPlan::direct(&exe))),
        (None, Some((core, plan))) => Some((core, codex_stdio::LaunchPlan::read(&plan))),
        (None, None) => None,
        _ => return Err("cannot combine --codex-stdio and --codex-launch-plan".into()),
    };

    if opencode_stdio_arg.is_some() && (!server_managed || auth.is_none() || host_core.is_some() || opencode.is_some()) {
        return Err("owned OpenCode requires exclusive authenticated server-managed mode".into());
    }
    if agy_hub_arg.is_some() && (!server_managed || auth.is_none() || host_core.is_some()) {
        return Err("fixed AGY Hub requires authenticated server-managed mode".into());
    }
    if claude_stdio_arg.is_some() && (!server_managed || auth.is_none() || host_core.is_some()) {
        return Err("fixed Claude requires authenticated server-managed mode, not Android host mode".into());
    }
    let claude_preview_flag = env::var_os("AGCLIO_CLAUDE_PREVIEW");
    if claude_preview_flag.as_deref() == Some(std::ffi::OsStr::new("1")) && host_core.is_none() {
        return Err("Claude preview requires the authenticated Rust host".into());
    }
    let claude_enabled = host_core.is_some()
        && (bootstrap::android().is_some() || claude_preview_flag.as_deref() != Some(std::ffi::OsStr::new("0")));
    let agy_hub_preview = bootstrap::agy_preview_dir();
    if agy_hub_preview.is_some() && host_core.is_none() {
        return Err("AGY Hub preview requires the authenticated Rust host".into());
    }
    if host_core.is_some() && (auth.is_none() || direct_codex.is_some()) {
        return Err("host mode requires authentication and cannot share direct sidecar routes".into());
    }
    if direct_codex.is_some() && auth.is_none() {
        return Err(
            "direct Codex requires bridge authentication"
                .into(),
        );
    }

    let listener = TcpListener::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, port.parse()?)).await?;
    let address = listener.local_addr()?;
    if let Some(upstream) = &mut opencode {
        upstream.bind_listener(address.port())?;
    }
    let nonce = bootstrap::android().map(|config| config.owner_generation.clone())
        .or_else(|| env::var("AGCLIO_BRIDGE_READY_NONCE").ok()
            .filter(|value| value.len() == 32 && value.bytes().all(|byte| byte.is_ascii_hexdigit())));
    let (shutdown_requested, shutdown) = watch::channel(false);
    let mut terminate = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())?;
    let mut interrupt = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::interrupt())?;
    // Android owns the stdin pipe. A Linux service manager instead owns the
    // foreground process and may provide /dev/null as stdin.
    if !server_managed {
        let parent_closed = shutdown_requested.clone();
        std::thread::Builder::new()
            .name("parent-pipe".to_owned())
            .spawn(move || {
                let _ = io::copy(&mut io::stdin().lock(), &mut io::sink());
                parent_closed.send_replace(true);
            })?;
    }
    let signals = shutdown_requested.clone();
    tokio::spawn(async move {
        tokio::select! {
            _ = terminate.recv() => {},
            _ = interrupt.recv() => {},
        }
        signals.send_replace(true);
    });

    let server_info_data = Arc::new(server_info::ServerInfo::new_with_overrides(
        address,
        home_dir_arg.as_deref(),
        workspace_dir_arg.as_deref(),
    ));
    let home_dir = PathBuf::from(&server_info_data.home);
    let workspace_dir = PathBuf::from(&server_info_data.workspace);
    let projects_dir = projects_dir_arg
        .or_else(|| env::var("AGCLIO_PROJECTS_DIR").ok().filter(|v| !v.is_empty()).map(PathBuf::from))
        .unwrap_or_else(|| home_dir.join("projects"));
    if server_managed { std::fs::create_dir_all(&projects_dir)?; }
    let components_dir = components_dir_arg
        .or_else(|| env::var("AGCLIO_COMPONENTS_DIR").ok().filter(|v| !v.is_empty()).map(PathBuf::from))
        .unwrap_or_else(|| home_dir.join("components"));

    let mut remote_opencode_cleanup = None;
    let mut remote_opencode_config=None;
    let owns_opencode = opencode_stdio_arg.is_some();
    if let Some((core,binary)) = opencode_stdio_arg {
        let config=opencode_config::RemoteConfig::prepare(&home_dir)?;
        let (mut proxy,cleanup) = opencode_proxy::start_owned(PathBuf::from(core).as_path(),PathBuf::from(binary).as_path(),&home_dir,config.clone(),shutdown.clone()).await?;
        remote_opencode_config=Some(config);
        proxy.bind_listener(address.port())?;
        opencode = Some(proxy);
        remote_opencode_cleanup = Some(cleanup);
    }
    // Expose the component HTTP API on both local Android hosts and remote/standalone servers
    // so SharedTools repository jobs and inventory always have a single Rust owner.
    let component_http = true;
    let mut capabilities = vec![
        "health",
        "status",
        "server-info",
        "shutdown",
        "component-tool",
        "version-repo",
    ];
    if component_http {
        capabilities.push("components");
    }
    if server_managed {
        capabilities.push("server-managed-v1");
    }
    if bootstrap::android().is_some() {
        capabilities.push(bootstrap::CAPABILITY);
        capabilities.push(bootstrap::OWNER_CAPABILITY);
    }
    capabilities.extend([
        "projects",
        "files",
        "fs-explorer",
        "git",
        "mcp-config",
        "memory-list",
        "checkpoint-settings-read",
        "agent-skills",
        "ws-hub",
        "ws-envelope-v1",
        "model-catalog-v1",
        "usage-ledger-v1",
        "conversation-catalog-v1",
        "protocols-v1",
        "trajectory-engine-v1",
    ]);
    if host_core.is_some() {
        capabilities.extend(["acp-stdio-host-v1", "acp-owned-connection-v1", "services-inventory-v1"]);
        if bootstrap::persistence_lease_root().is_some() { capabilities.extend(["memory-runtime-scope-v1","checkpoint-runtime-scope-v1","checkpoint-restore-idle-v1","termux-persistence-scope-v1","archive-restore-idle-v1"]); }
        capabilities.extend(["codex-stdio", "codex-dynamic-binding", "codex-instances-v1", "git-runtime-binding", "opencode-config-v1", "opencode-termux-config-v1", "opencode-termux-owner-v2"]);
        if bootstrap::shared_mcp_catalog().is_some() {
            capabilities.extend(["shared-mcp-catalog-v1", "shared-mcp-credentials-v1", "guest-skills-catalog-v1", "guest-skills-scope-v1"]);
        }
        if agy_hub_preview.is_some() { capabilities.push("agy-hub-preview"); }
        if claude_enabled { capabilities.push("claude-stream-preview"); }
    }
    if opencode.is_some() {
        capabilities.push("opencode-proxy");
        if opencode.as_ref().is_some_and(opencode_proxy::OpenCodeProxy::manages_instances) {
            capabilities.push("opencode-instances-v1");
        }
        if owns_opencode {capabilities.extend(["opencode-owned-v1","opencode-remote-config-v1"]);}
    }
    if auth.is_none() {
        capabilities.retain(|cap| *cap == "health");
    }

    let mut codex_error = None;
    let mut direct_codex_cleanup = None;
    let mut local_codex_cleanup = None;
    let mut local_claude_cleanup = None;
    let mut remote_claude_cleanup = None;
    let mut agy_hub_cleanup = None;
    let mut local_opencode_cleanup = None;
    let mut paseo_cleanup = None;
    let mut dsh_cleanup = None;
    let mut acp_cleanup = None;
    let mut team_control_cleanup = None;
    let mut team_control_plane = None;
    let mut session_store_cleanup = None;
    let mut runtime_lifecycle = None;
    let mut residency_host=None;
    let mut residency_runtime=None;
    let mut residency_inventory=None;
    let mut app = Router::new().route("/api/health", any(health));
    if let Some(auth) = auth {
        let mut protected = Router::new()
            .route("/api/shutdown", any(request_shutdown))
            .merge(permissions::routes())
            .merge(cli_controls::routes());
        if component_http {
            protected = protected.merge(components::ComponentsState::new(components_dir, server_managed).routes());
        }
        if let Some(core) = host_core.as_ref() {
            let config = opencode_config::ConfigState::local(home_dir.clone());
            if let Some(proxy) = opencode.as_ref().filter(|proxy| proxy.manages_instances()) {
                let host = opencode_host::Host::new(PathBuf::from(core), config.clone(), proxy.clone(), shutdown.clone());
                protected = protected.merge(host.clone().routes());
                local_opencode_cleanup = Some(host);
            }
            protected = protected.merge(opencode_config::routes(config, opencode.clone()));
        }
        let opencode_for_runtime = opencode.clone();
        if let Some(upstream) = opencode {
            protected = protected.merge(opencode_proxy::routes(upstream));
        }
        if let Some(config)=remote_opencode_config {protected=protected.merge(config.routes());}
        protected = protected
            .route("/api/server/info", any(server_info::info))
            .route("/api/status", any(status))
            .merge(auth_callback::routes());
        let mut services = services::PublicServices::new(home_dir.clone(), workspace_dir, projects_dir.clone());
        let mut native_mcp_work=None;
        let native_team = if host_core.is_some() && address.ip().is_loopback() && !server_managed {
            let (model_routes, app_routes, state) = services.team_routes();
            app = app.merge(model_routes);
            protected = protected.merge(app_routes);
            capabilities.push("mcp-team");
            let tc_plane = services::team_control::TeamControlPlane::new(home_dir.clone(), services.ws_hub.clone());
            if let Err(err) = tc_plane.load_and_recover() {
                eprintln!("[agclio:main] team control plane recovery warning: {err}");
            }
            let tc_handle = tc_plane.start_supervisor(shutdown_requested.subscribe());
            protected = protected.merge(tc_plane.routes());
            capabilities.push("team-control-v1");
            team_control_cleanup = Some(tc_handle);
            team_control_plane = Some(tc_plane);
            native_mcp_work=Some(state.clone());
            Some((state, address))
        } else { None };
        if let (Some(host),Some((state,addr)))=(&local_opencode_cleanup,&native_team){host.attach_team_state(state.clone(),*addr);}
        let managed_profiles = host_core.is_some() && address.ip().is_loopback() && !server_managed
            && bootstrap::persistence_lease_root().is_some();
        if let Some((core,binary,hub_port))=agy_hub_arg {
            if hub_port==address.port() {return Err("Hub port cannot be bridge port".into());}
            let (routes,cleanup)=agy_hub_host::remote_routes(PathBuf::from(core),PathBuf::from(binary),
                home_dir.clone(),projects_dir.clone(),hub_port,auth.hub_token().to_owned(),shutdown.clone()).await?;
            protected=protected.merge(routes);
            agy_hub_cleanup=Some(cleanup);
            capabilities.push("agy-hub-remote-v1");
        }
        let mut session_builder = session_runtime::SessionRuntime::builder_with_home(home_dir.clone()).with_workspace_root(projects_dir.clone())
            .with_shutdown(shutdown_requested.subscribe());
        if let Some(path)=bootstrap::host_control_file() {
            let secret=std::fs::read_to_string(&path)?;
            std::fs::remove_file(&path)?;
            let broker = match bootstrap::android() {
                Some(config) => session_runtime::host_requests::HostRequests::new_android(secret, config.owner_generation.clone())?,
                None => session_runtime::host_requests::HostRequests::new(secret)?,
            };
            if let Some(ref oc_proxy) = opencode_for_runtime {
                oc_proxy.attach_host_requests(broker.clone());
            }
            services.host_requests = Some(broker.clone());
            session_builder = session_builder.with_host_requests(broker);
            capabilities.push("session-host-requests-v1");
            if managed_profiles && bootstrap::usage_statistics_no_backup().is_some() {
                capabilities.push("device-token-usage-v1");
            }
        }
        services.git_work = session_builder.native_work_counter();
        let host_requests_for_codex = services.host_requests.clone();
        protected = protected.merge(services.routes(managed_profiles, session_builder.store()));
        if let Some((core, binary)) = claude_stdio_arg {
            let (routes, host, cleanup) = claude_stdio::remote_routes_with_handle(
                PathBuf::from(core), PathBuf::from(binary), home_dir.clone(), projects_dir.clone(), shutdown.clone(),
            )?;
            let driver = session_runtime::drivers::claude::ClaudeDriver::from_source(
                session_runtime::drivers::claude::ClaudeSource::Remote(host),
                session_builder.store(),
            );
            session_builder = session_builder.register_driver(Arc::new(driver));
            protected = protected.merge(routes);
            remote_claude_cleanup = Some(cleanup);
            capabilities.push("claude-remote-v1");
        }
        if let Some(opencode_proxy) = opencode_for_runtime {
            let oc_driver = Arc::new(session_runtime::drivers::opencode::OpenCodeDriver::new(
                opencode_proxy,
                session_builder.store(),
            ).with_native_team(native_team.as_ref().map(|(team,_)|team.clone())));
            session_builder = session_builder.register_driver(oc_driver);
            capabilities.push("opencode-native-directory-actions-v1");
        }
        let agy_driver = session_runtime::drivers::agy::AgyDriver::new(session_builder.store());
        session_builder = session_builder.register_driver(Arc::new(agy_driver));
        if host_core.is_none() {
            let acp_driver = session_runtime::drivers::acp::AcpDriver::new(session_builder.store());
            let dsh_driver = session_runtime::drivers::dsh::DshDriver::new(session_builder.store());
            session_builder = session_builder
                .register_driver(Arc::new(acp_driver))
                .register_driver(Arc::new(dsh_driver));
        }
        let mut paseo_local_host: Option<paseo_host::Host> = None;
        if let Some((core, plan)) = direct_codex {
            let (stop_codex, codex_exited) = watch::channel(false);
            let started = match plan {
                Ok(plan) => codex_stdio::Codex::start(&core, plan, stop_codex.clone()).await,
                Err(error) => Err(error),
            };
            match started {
                Ok(codex) => {
                    capabilities.push("codex-stdio");
                    direct_codex_cleanup = Some(codex.clone());
                    let codex_driver = Arc::new(session_runtime::drivers::codex::CodexDriver::new(
                        session_runtime::drivers::codex::CodexSource::Direct(codex.clone()),
                        session_builder.store(),
                    ));
                    session_builder = session_builder.register_driver(codex_driver);
                    protected = protected.merge(codex.routes());
                    let stop_bridge = shutdown_requested.clone();
                    let bridge_exited = shutdown.clone();
                    tokio::spawn(async move {
                        tokio::select! {
                            _ = wait_for_shutdown(bridge_exited) => { stop_codex.send_replace(true); }
                            _ = wait_for_shutdown(codex_exited) => { stop_bridge.send_replace(true); }
                        }
                    });
                }
                Err(error) => {
                    stop_codex.send_replace(true);
                    let message = format!("Codex startup failed: {error}");
                    eprintln!("{message}");
                    codex_error = Some(message);
                }
            }
        } else if let Some(core) = host_core {
            let core = PathBuf::from(core);
            let paseo = paseo_host::Host::new(core.clone(), shutdown_requested.subscribe());
            paseo_local_host = Some(paseo.clone());
            protected = protected.merge(paseo.clone().routes());
            paseo_cleanup = Some(paseo.clone());
            let dsh = dsh_host::Host::new(core.clone(), shutdown_requested.subscribe());
            protected = protected.merge(dsh.clone().routes());
            dsh_cleanup = Some(dsh.clone());
            let acp = acp_host::Host::new(core.clone(), shutdown_requested.subscribe());
            acp.attach_session_store(session_builder.store());
            acp.attach_auth_catalog(session_builder.auth_catalog());
            let acp_driver = session_runtime::drivers::acp::AcpDriver::with_host(
                acp.clone(), session_builder.store(),
            ).with_native_team(native_team.as_ref().map(|(state,_)|state.clone()));
            let dsh_driver = session_runtime::drivers::dsh::DshDriver::with_host(
                dsh.clone(), session_builder.store(),
            ).with_native_team(native_team.clone());
            session_builder = session_builder
                .register_driver(Arc::new(acp_driver))
                .register_driver(Arc::new(dsh_driver));
            protected = protected.merge(acp.routes());
            acp_cleanup = Some(acp.clone());
            let (codex_routes, codex_host) = codex_host::routes(core.clone(), shutdown_requested.subscribe())?;
            if let Some(ref broker) = host_requests_for_codex {
                codex_host.attach_host_requests(broker.clone());
            }
            let codex_driver = Arc::new(session_runtime::drivers::codex::CodexDriver::new(
                session_runtime::drivers::codex::CodexSource::Hosted(codex_host.clone()),
                session_builder.store(),
            ).with_native_team(native_team));
            session_builder = session_builder.register_driver(codex_driver);
            protected = protected.merge(codex_routes);
            local_codex_cleanup = Some(codex_host.clone());
            let claude_host = if claude_enabled {
                let (routes, host) = claude_stdio::routes(core.clone(), shutdown_requested.subscribe())?;
                protected = protected.merge(routes);
                local_claude_cleanup = Some(host.clone());
                let claude_driver = Arc::new(session_runtime::drivers::claude::ClaudeDriver::new(
                    host.clone(),
                    session_builder.store(),
                ));
                session_builder = session_builder.register_driver(claude_driver);
                Some(host)
            } else {
                None
            };
            let agy_hub_inventory = if let Some(directory) = agy_hub_preview {
                let (routes, inventory, cleanup) = agy_hub_host::routes(core, directory, shutdown_requested.subscribe())?;
                protected = protected.merge(routes);
                agy_hub_cleanup = Some(cleanup);
                Some(inventory)
            } else {
                None
            };
            let services_inventory = LocalServicesInventory {
                codex: codex_host,
                claude: claude_host,
                opencode: local_opencode_cleanup.clone(),
                agy_hub: agy_hub_inventory,
                paseo,
                dsh,
                acp,
                team_control: team_control_plane.clone(),
            };
            residency_inventory = Some(services_inventory.clone());
            protected = protected.merge(
                Router::new()
                    .route("/api/local/services/inventory", get(local_services_inventory))
                    .with_state(services_inventory),
            );
        }
        let paseo_manager = services::paseo_connection::PaseoConnectionManager::new(
            home_dir.clone(),
            paseo_local_host,
        );
        let paseo_driver = session_runtime::drivers::paseo::PaseoDriver::with_manager(
            paseo_manager.clone(),
            session_builder.store(),
        );
        session_builder = session_builder.register_driver(Arc::new(paseo_driver));
        protected = protected.merge(paseo_manager.routes());
        {
            let codex_status = local_codex_cleanup.clone();
            let claude_status = local_claude_cleanup.clone();
            let opencode_status = local_opencode_cleanup.clone();
            let dsh_status = dsh_cleanup.clone();
            session_builder = session_builder.with_runtime_status(Arc::new(move || {
                let row = |count: usize| {
                    serde_json::json!({
                        "activeCount": count,
                        "state": if count > 0 { "warm" } else { "sleeping" },
                    })
                };
                serde_json::json!({
                    "codex": row(codex_status.as_ref().map_or(0, |h| h.active_count())),
                    "claude": row(claude_status.as_ref().map_or(0, |h| h.active_count())),
                    "opencode": row(opencode_status.as_ref().map_or(0, |h| h.active_count())),
                    "dsh": row(dsh_status.as_ref().map_or(0, |h| h.active_count())),
                })
            }));
        }
        {
            let codex_park = local_codex_cleanup.clone();
            let claude_park = local_claude_cleanup.clone();
            let opencode_park = local_opencode_cleanup.clone();
            let dsh_park = dsh_cleanup.clone();
            session_builder = session_builder.with_park_provider(Arc::new(move |provider| {
                let codex = codex_park.clone();
                let claude = claude_park.clone();
                let opencode = opencode_park.clone();
                let dsh = dsh_park.clone();
                Box::pin(async move {
                    match provider {
                        session_runtime::types::ProviderId::Codex => {
                            if let Some(h) = codex { h.reap_idle(Duration::ZERO).await } else { 0 }
                        }
                        session_runtime::types::ProviderId::Claude => {
                            if let Some(h) = claude { h.reap_idle(Duration::ZERO).await } else { 0 }
                        }
                        session_runtime::types::ProviderId::Opencode => {
                            if let Some(h) = opencode { h.reap_idle(Duration::ZERO, None).await } else { 0 }
                        }
                        session_runtime::types::ProviderId::Dsh => {
                            if let Some(h) = dsh { h.reap_idle(Duration::ZERO, None).await } else { 0 }
                        }
                        _ => 0,
                    }
                })
            }));
        }
        if let Some(plane)=team_control_plane.as_ref(){session_builder=session_builder.with_team_workspace_leases(plane.workspace_lease_reader());}
        let team_work=team_control_plane.as_ref().map(|p|p.host_work_reader());
        session_builder=session_builder.with_host_work(Arc::new(move||team_work.as_ref().is_some_and(|f|f())||native_mcp_work.as_ref().is_some_and(|m|m.has_pending_tool_calls())));
        let session_rt = session_builder.build();
        session_store_cleanup = Some(session_rt.store().clone());
        runtime_lifecycle = Some(session_rt.lifecycle_handle());
        residency_host=session_rt.host_requests_handle();
        residency_runtime=Some(session_rt.clone());
        if let Some(ref tc_plane) = team_control_plane {
            tc_plane.attach_session_runtime(session_rt.clone());
        }
        protected = protected.merge(session_rt.routes());
        if agy_hub_cleanup.is_some() { capabilities.push("agy-native-auth-stream-v2"); }
        protected = protected.merge(session_runtime::cli_stop_idle::routes(
            session_runtime::cli_stop_idle::CliStopIdleState {
                runtime: Some(session_rt.clone()),
                store: session_store_cleanup.clone(),
                codex: local_codex_cleanup.clone(),
                claude: local_claude_cleanup.clone(),
                opencode: local_opencode_cleanup.clone(),
                dsh: dsh_cleanup.clone(),
                agy_hub: residency_inventory.as_ref().and_then(|inv| inv.agy_hub.clone()),
                paseo: residency_inventory.as_ref().map(|inv| inv.paseo.clone()),
            },
        ));
        capabilities.push("cli-stop-idle-v1");
        if bootstrap::android().is_some() {
            if let Some(broker)=session_rt.host_requests_handle() {
                protected = idle_retirement::IdleRetirement::new(session_rt.clone(),broker,shutdown_requested.clone()).mount(protected);
                capabilities.push("runtime-idle-retire-v1");
            }
        }
        capabilities.extend([session_runtime::CAPABILITY, "runtime-lifecycle-v1", "runtime-residency-v1", "preflight-v1", "voice-service-v1", "workspace-worktrees-v1", "workspace-comparisons-v1", "turn-receipt-query-v1"]);
        capabilities.push("github-ci-repair-v1");
        capabilities.push("github-ci-picker-v1");
        app = app
            .merge(protected.route_layer(middleware::from_fn_with_state(auth, auth::require_auth)));
    }
    let app = app.with_state(BridgeState {
        version: version(),
        started: Instant::now(),
        info: server_info_data,
        shutdown_requested: shutdown_requested.clone(),
        capabilities: capabilities.clone(),
    });
    let ready = Ready {
        protocol: "agclio-bridge-v1",
        backend: "rust",
        mode: "standalone",
        port: address.port(),
        pid: std::process::id(),
        nonce,
        capabilities,
        codex_error,
    };
    {
        let mut stdout = io::stdout().lock();
        serde_json::to_writer(&mut stdout, &ready)?;
        writeln!(stdout)?;
        stdout.flush()?;
    }
    // Android owns its selected Linux environment and enabled CLI process
    // lifetime. No Rust focus/background/pressure reaper runs in that host.
    if let Some(lifecycle) = runtime_lifecycle.clone().filter(|_| bootstrap::android().is_none()) {
        let codex_reaper = local_codex_cleanup.clone();
        let claude_reaper = local_claude_cleanup.clone();
        let opencode_reaper = local_opencode_cleanup.clone();
        let dsh_reaper = dsh_cleanup.clone();
        let reaper_shutdown = shutdown.clone();
        let store=session_store_cleanup.clone();
        tokio::spawn(async move {
            use session_runtime::{residency::{Key,Candidate,Residency,Strategy},types::ProviderId};
            let mut residency=Residency::default();let origin=std::time::Instant::now();
            let mut ticker = tokio::time::interval(Duration::from_secs(if residency_host.is_some(){5}else{15}));
            ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
            ticker.tick().await;
            loop {
                tokio::select! {
                    _ = wait_for_shutdown(reaper_shutdown.clone()) => break,
                    _ = ticker.tick() => {
                        let policy = *lifecycle.read().unwrap_or_else(|e| e.into_inner());
                        if let Some(broker)=residency_host.as_ref(){
                            let Some(activity) = broker.observed_activity() else { continue; };
                            let now = origin.elapsed().as_millis().min(u64::MAX as u128) as u64;
                            let host_binding = broker.current_binding().filter(|binding| binding.profile == activity.profile && binding.installed);
                            let idle_floor = Duration::from_secs(policy.idle_reap_secs);
                            let native_idle_opt_in = policy.mode == session_runtime::RuntimeLifecycleMode::OnDemand
                                && policy.idle_reap_secs >= 30;
                            let mut keys: Vec<Key> = Vec::new();
                            if let Some(h) = &codex_reaper { keys.extend(h.residency_keys(&activity.profile)); }
                            if let Some(h) = &opencode_reaper { keys.extend(h.residency_keys()); }
                            if native_idle_opt_in {
                                if let Some(binding) = &host_binding {
                                    if let Some(h) = &claude_reaper { keys.extend(h.residency_keys(&binding.runtime_id)); }
                                    if let Some(h) = &dsh_reaper { keys.extend(h.residency_key(&activity.profile, &binding.runtime_id)); }
                                }
                            }
                            let reserved = match &residency_inventory {
                                Some(inventory) => inventory.residency_reservations(&keys).await,
                                None => 0,
                            };
                            let candidates = keys.into_iter().map(|key| Candidate {
                                focused: activity.focused(key.provider, &key.runtime),
                                protected: activity.external_work
                                    || residency_runtime.as_ref().is_some_and(|r| r.independent_host_work())
                                    || store.as_ref().is_some_and(|s| s.runtime_has_active_work(key.provider, &key.runtime)),
                                key,
                            }).collect();
                            let strategy = policy.strategy.unwrap_or(if policy.mode == session_runtime::RuntimeLifecycleMode::KeepWarm {
                                Strategy::Fast
                            } else { Strategy::Balanced });
                            let bg = (!activity.foreground).then(|| now.saturating_sub(activity.background_age_ms.unwrap_or(0)));
                            let startup = activity.startup_remaining_ms.map(|ms| now.saturating_add(ms));
                            for key in residency.recheck_budget(now, strategy, bg, activity.pressure, candidates, startup, reserved) {
                                let still = broker.observed_activity().is_some_and(|a| a.profile == activity.profile
                                    && !a.external_work && !a.focused(key.provider, &key.runtime));
                                if !still || residency_runtime.as_ref().is_some_and(|r| r.independent_host_work())
                                    || *lifecycle.read().unwrap_or_else(|e| e.into_inner()) != policy
                                    || store.as_ref().is_some_and(|s| s.runtime_has_active_work(key.provider, &key.runtime)) {
                                    residency.deferred(&key, now);
                                    continue;
                                }
                                if matches!(key.provider, ProviderId::Claude | ProviderId::Dsh)
                                    && broker.current_binding().as_ref() != host_binding.as_ref() {
                                    residency.deferred(&key, now);
                                    continue;
                                }
                                let released = match key.provider {
                                    ProviderId::Codex => if let Some(h) = &codex_reaper { h.reap_resident(&key.runtime, &key.generation).await } else { false },
                                    ProviderId::Opencode => if let Some(h) = &opencode_reaper { h.reap_resident(&key.runtime, &key.generation, store.as_ref()).await } else { false },
                                    ProviderId::Claude => if let Some(h) = &claude_reaper { h.reap_resident(&key.runtime, &key.generation, idle_floor).await } else { false },
                                    ProviderId::Dsh => if let Some(h) = &dsh_reaper { h.reap_resident(&activity.profile, &key.runtime, &key.generation, idle_floor, store.as_ref()).await } else { false },
                                    _ => false,
                                };
                                if !released { residency.deferred(&key, now); }
                            }
                            continue
                        }
                        if policy.mode != session_runtime::RuntimeLifecycleMode::OnDemand || policy.idle_reap_secs < 30 {
                            continue;
                        }
                        let idle_after = Duration::from_secs(policy.idle_reap_secs);
                        if let Some(ref host) = codex_reaper {
                            let _ = host.reap_idle(idle_after).await;
                        }
                        if let Some(ref host) = claude_reaper {
                            let _ = host.reap_idle(idle_after).await;
                        }
                        if let Some(ref host) = opencode_reaper {
                            let _ = host.reap_idle(idle_after, store.as_ref()).await;
                        }
                        if let Some(ref host) = dsh_reaper {
                            let _ = host.reap_idle(idle_after, store.as_ref()).await;
                        }
                    }
                }
            }
        });
    }
    let server = async {
        axum::serve(listener, app)
            .with_graceful_shutdown(wait_for_shutdown(shutdown.clone()))
            .await
    };
    let server_result = tokio::select! {
        result = server => result,
        _ = async {
            wait_for_shutdown(shutdown.clone()).await;
            // Long-lived HTTP/SSE connections cannot keep the process past App teardown.
            tokio::time::sleep(Duration::from_millis(750)).await;
        } => Ok(()),
    };
    // HTTP stream teardown is independent of an owned Hub tree's cleanup.
    // A fast server exit must not abort the supervisor's stop task.
    shutdown_requested.send_replace(true);
    // Every native owner finishes its existing cleanup concurrently. Wait for
    // all results even if one fails; exiting early drops other reapers.
    let (direct_codex, codex, claude, open_code, paseo, dsh, acp, team_control, remote_open_code,
        remote_claude, hub) = tokio::join!(
        async { if let Some(codex) = direct_codex_cleanup { codex.stop().await?; } Ok::<(), io::Error>(()) },
        async { if let Some(host) = local_codex_cleanup { host.stop_all().await?; } Ok::<(), io::Error>(()) },
        async { if let Some(host) = local_claude_cleanup { host.stop_all().await?; } Ok::<(), io::Error>(()) },
        async { if let Some(host) = local_opencode_cleanup { host.stop_all().await?; } Ok::<(), io::Error>(()) },
        async { if let Some(host) = paseo_cleanup { host.stop_all().await?; } Ok::<(), io::Error>(()) },
        async { if let Some(host) = dsh_cleanup { host.stop_all().await?; } Ok::<(), io::Error>(()) },
        async { if let Some(host) = acp_cleanup { host.wait_idle().await?; } Ok::<(), io::Error>(()) },
        async {
            if let Some(handle) = team_control_cleanup {
                match tokio::time::timeout(Duration::from_secs(15), handle.shutdown()).await {
                    Ok(Ok(())) => {},
                    Ok(Err(err)) => return Err(err),
                    Err(_) => return Err(io::Error::other("Team control plane shutdown timed out")),
                }
            }
            Ok::<(), io::Error>(())
        },
        async {
            if let Some(cleanup) = remote_opencode_cleanup {
                match tokio::time::timeout(Duration::from_secs(15), cleanup).await {
                    Ok(Ok(Ok(()))) => {},
                    _ => return Err(io::Error::other("Remote OpenCode cleanup not confirmed")),
                }
            }
            Ok(())
        },
        async {
            if let Some(cleanup) = remote_claude_cleanup {
                match tokio::time::timeout(Duration::from_secs(15), cleanup).await {
                    Ok(Ok(Ok(()))) => {},
                    _ => return Err(io::Error::other("Remote Claude cleanup not confirmed")),
                }
            }
            Ok(())
        },
        async {
            if let Some(cleanup) = agy_hub_cleanup {
                match tokio::time::timeout(Duration::from_secs(15), cleanup).await {
                    Ok(Ok(Ok(()))) => {},
                    _ => return Err(io::Error::other("AGY Hub cleanup not confirmed")),
                }
            }
            Ok(())
        },
    );
    if let Some(store) = session_store_cleanup {
        let _ = store.flush_dirty();
    }
    for result in [direct_codex, codex, claude, open_code, paseo, dsh, acp, team_control, remote_open_code, remote_claude, hub] {
        result?;
    }
    server_result?;
    Ok(())
}

#[derive(Clone)]
struct LocalServicesInventory {
    codex: codex_host::Host,
    claude: Option<claude_stdio::Host>,
    opencode: Option<opencode_host::Host>,
    agy_hub: Option<agy_hub_host::LocalInventory>,
    paseo: paseo_host::Host,
    dsh: dsh_host::Host,
    acp: acp_host::Host,
    team_control: Option<services::team_control::TeamControlPlane>,
}

impl LocalServicesInventory {
    // These real native owners occupy capacity even when their individual lease
    // cannot be retired safely (login, private MCP work, unknown/remote jobs).
    // A reservation never grants stop authority for that provider.
    async fn residency_reservations(&self, keys: &[session_runtime::residency::Key]) -> usize {
        use session_runtime::types::ProviderId;
        let eligible = |p| keys.iter().filter(|key| key.provider == p).count();
        let acp = self.acp.snapshot()["instances"].as_array().map_or(0, Vec::len);
        let agy = if let Some(h) = &self.agy_hub {
            h.snapshot().await.as_array().map_or(0, |rows| rows.iter()
                .filter(|row| row["bound"] == true || row["phase"] == "failed").count())
        } else { 0 };
        acp + agy + self.paseo.occupied_count()
            + self.dsh.occupied_count().saturating_sub(eligible(ProviderId::Dsh))
            + self.codex.active_count().saturating_sub(eligible(ProviderId::Codex))
            + self.claude.as_ref().map_or(0, |h| h.active_count()).saturating_sub(eligible(ProviderId::Claude))
            + self.opencode.as_ref().map_or(0, |h| h.active_count()).saturating_sub(eligible(ProviderId::Opencode))
    }
}

async fn local_services_inventory(State(services): State<LocalServicesInventory>) -> Json<serde_json::Value> {
    let claude = services.claude.as_ref().map(|host| {
        host.snapshot().unwrap_or_else(|error| serde_json::json!({"success": false, "error": error}))
    });
    let opencode = services.opencode.as_ref().map(opencode_host::Host::snapshot);
    let (codex, agy_hub, paseo, dsh) = tokio::join!(
        services.codex.snapshot(),
        async {
            match &services.agy_hub {
                Some(hub) => Some(hub.snapshot().await),
                None => None,
            }
        },
        services.paseo.snapshot(),
        services.dsh.snapshot(),
    );
    let recovery = native_recovery_targets(&codex, agy_hub.as_ref(), opencode.as_ref());
    Json(serde_json::json!({
        "success": true,
        "recovery": recovery,
        "codex": codex,
        "claude": claude,
        "opencode": opencode,
        "agyHub": agy_hub,
        "paseo": paseo,
        "dsh": dsh,
        "acp": services.acp.snapshot(),
        "teamControl": services.team_control.as_ref().map(|tc| tc.health_snapshot_json()),
    }))
}

// The native owner tables determine restart targets; an empty successful
// inventory is authoritative, and an unavailable inventory stays unknown.
fn native_recovery_targets(codex: &serde_json::Value, hub: Option<&serde_json::Value>,
    opencode: Option<&serde_json::Value>) -> serde_json::Value {
    use serde_json::{Value, json};
    fn ids(rows: Option<&Vec<Value>>, key: &str, recover: impl Fn(&Value) -> bool) -> Value {
        match rows {
            Some(rows) => json!(rows.iter().filter(|row| recover(row))
                .filter_map(|row| row[key].as_str().filter(|id| !id.is_empty()))
                .collect::<Vec<_>>()),
            None => Value::Null,
        }
    }
    json!({
        "codex": ids(codex["instances"].as_array(), "instanceId", |row| {
            row["bound"] == true && row["reaped"] != true && row["stopping"] != true
        }),
        "agy": ids(hub.and_then(Value::as_array), "runtimeId", |row| {
            row["bound"] == true && row["phase"] == "starting"
        }),
        "opencode": ids(opencode.and_then(|value| value["instances"].as_array()), "runtimeId", |row| {
            matches!(row["phase"].as_str(), Some("live" | "starting" | "unknown"))
        }),
    })
}

#[cfg(test)]
mod recovery_tests {
    use super::native_recovery_targets;
    use serde_json::json;

    #[test]
    fn native_recovery_uses_owner_inventory_not_android_projections() {
        let codex = json!({"instances":[
            {"instanceId":"ubuntu","bound":true,"running":true},
            {"instanceId":"debian","bound":true,"phase":"unknown"},
            {"instanceId":"termux","bound":true,"stopping":true},
            {"instanceId":"rocky","bound":true,"reaped":true}
        ]});
        let hub = json!([
            {"runtimeId":"termux","bound":false,"phase":"stopped"},
            {"runtimeId":"ubuntu","bound":true,"phase":"starting"},
            {"runtimeId":"fedora","bound":true,"phase":"failed"}
        ]);
        let opencode = json!({"instances":[
            {"runtimeId":"ubuntu","phase":"live"},
            {"runtimeId":"debian","phase":"unknown"},
            {"runtimeId":"termux","phase":"failed"}
        ]});
        assert_eq!(native_recovery_targets(&codex, Some(&hub), Some(&opencode)),
            json!({"codex":["ubuntu","debian"],"agy":["ubuntu"],"opencode":["ubuntu","debian"]}));
        assert_eq!(native_recovery_targets(&json!({"instances":[]}), Some(&json!([])), None),
            json!({"codex":[],"agy":[],"opencode":null}));
    }
}

async fn wait_for_shutdown(mut shutdown: watch::Receiver<bool>) {
    let _ = shutdown.wait_for(|requested| *requested).await;
}
