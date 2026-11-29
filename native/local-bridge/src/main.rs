mod auth;
mod codex_account;
mod codex_attachment;
mod codex_stdio;
mod codex_host;
mod codex_turn_meta;
mod component_workspace;
mod legacy_go;
mod legacy_ws;
mod loopback_proxy;
mod opencode_proxy;
mod server_info;

use axum::{extract::State, middleware, routing::any, Json, Router};
use chrono::{SecondsFormat, Utc};
use serde::Serialize;
use std::{
    env,
    error::Error,
    io::{self, Write},
    net::{Ipv4Addr, SocketAddrV4},
    path::Path,
    sync::Arc,
    time::{Duration, Instant},
};
use tokio::{net::TcpListener, sync::watch};

#[derive(Serialize)]
struct Health {
    status: &'static str,
    timestamp: String,
    version: String,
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
}

fn timestamp() -> String {
    Utc::now().to_rfc3339_opts(SecondsFormat::Secs, true)
}

async fn health(State(state): State<BridgeState>) -> Json<Health> {
    Json(Health {
        status: "ok",
        timestamp: timestamp(),
        version: state.version,
    })
}

async fn status(State(state): State<BridgeState>) -> Json<serde_json::Value> {
    Json(serde_json::json!({
        "status": "ok",
        "uptime": state.started.elapsed().as_secs_f64(),
        "timestamp": timestamp(),
        "version": state.version,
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
        "message": "antiGem Go server is shutting down..."
    }))
}

#[derive(Serialize)]
struct Ready {
    protocol: &'static str,
    port: u16,
    pid: u32,
    #[serde(skip_serializing_if = "Option::is_none")]
    nonce: Option<String>,
    #[serde(rename = "upstreamPid", skip_serializing_if = "Option::is_none")]
    upstream_pid: Option<u32>,
}

#[tokio::main(flavor = "current_thread")]
async fn main() -> Result<(), Box<dyn Error>> {
    let args: Vec<_> = env::args().skip(1).collect();
    if let [command, root, tool, action] = args.as_slice() {
        if command == "component-tool" && action == "--clear-cache" {
            component_workspace::clear_cache(Path::new(root), tool)?;
            return Ok(());
        }
    }
    let (base_args, direct_codex) = match args.as_slice() {
        [base @ .., flag, core, executable] if flag == "--codex-stdio" => (
            base,
            Some((core.as_str(), codex_stdio::LaunchPlan::direct(executable)?)),
        ),
        [base @ .., flag, core, plan] if flag == "--codex-launch-plan" => (
            base,
            Some((core.as_str(), codex_stdio::LaunchPlan::read(plan)?)),
        ),
        _ => (args.as_slice(), None),
    };
    let (port, auth, mut opencode, mut legacy_go) = match base_args {
        [flag, port] if flag == "--port" => (port, None, None, None),
        [flag, port, token_flag, token_file, rest @ ..]
            if flag == "--port" && token_flag == "--token-file" =>
        {
            let (legacy, rest) = match rest {
                [rest @ .., port_flag, go_port, token_flag, go_token]
                    if port_flag == "--legacy-go-port" && token_flag == "--legacy-go-token-file" =>
                {
                    (Some(legacy_go::LegacyGo::new(go_port.parse()?, Path::new(go_token))?), rest)
                }
                _ => (None, rest),
            };
            let upstream = match rest {
                [] => None,
                [flag, file] if flag == "--opencode-endpoint-file" => {
                    Some(opencode_proxy::OpenCodeProxy::published(file.into())?)
                }
                [port_flag, upstream_port, credential_flag, credential_file]
                    if port_flag == "--opencode-port" && credential_flag == "--opencode-password-file" =>
                {
                    Some(opencode_proxy::OpenCodeProxy::new(upstream_port.parse()?, Path::new(credential_file))?)
                }
                _ => return Err("invalid OpenCode upstream arguments".into()),
            };
            (port, Some(auth::Auth::from_file(Path::new(token_file))?), upstream, legacy)
        }
        _ => return Err("usage: agclio-local-bridge --port PORT [--token-file PATH [--opencode-endpoint-file PATH | --opencode-port PORT --opencode-password-file PATH] [--legacy-go-port PORT --legacy-go-token-file PATH] [--codex-stdio RUNTIME_CORE CODEX | --codex-launch-plan RUNTIME_CORE FILE]]".into()),
    };

    let host_mode = env::var_os("AGCLIO_RUNTIME_CORE").is_some();
    if host_mode && (auth.is_none() || legacy_go.is_some() || direct_codex.is_some()) {
        return Err("host mode requires authentication and cannot share legacy or sidecar routes".into());
    }
    if direct_codex.is_some() && (auth.is_none() || legacy_go.is_some()) {
        return Err(
            "direct Codex requires bridge authentication and cannot share its routes with Go"
                .into(),
        );
    }
    let listener = TcpListener::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, port.parse()?)).await?;
    let address = listener.local_addr()?;
    if let Some(upstream) = &mut opencode {
        upstream.bind_listener(address.port())?;
    }
    if legacy_go
        .as_ref()
        .is_some_and(|go| go.port() == address.port())
    {
        return Err("Go upstream cannot be the Rust bridge itself".into());
    }
    let upstream_pid = if let Some(go) = &mut legacy_go {
        Some(go.bind_owner().await?)
    } else {
        None
    };
    let nonce = env::var("AGCLIO_BRIDGE_READY_NONCE")
        .ok()
        .filter(|value| value.len() == 32 && value.bytes().all(|byte| byte.is_ascii_hexdigit()));
    let (shutdown_requested, shutdown) = watch::channel(false);
    let mut terminate = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())?;
    let mut interrupt = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::interrupt())?;
    let parent_closed = shutdown_requested.clone();
    std::thread::Builder::new()
        .name("parent-pipe".to_owned())
        .spawn(move || {
            let _ = io::copy(&mut io::stdin().lock(), &mut io::sink());
            parent_closed.send_replace(true);
        })?;
    let signals = shutdown_requested.clone();
    tokio::spawn(async move {
        tokio::select! {
            _ = terminate.recv() => {},
            _ = interrupt.recv() => {},
        }
        signals.send_replace(true);
    });
    let mut app = Router::new().route("/api/health", any(health));
    if let Some(auth) = auth {
        let mut protected = Router::new().route("/api/shutdown", any(request_shutdown));
        if let Some(upstream) = opencode {
            protected = protected.merge(opencode_proxy::routes(upstream));
        }
        if let Some(go) = legacy_go {
            protected = protected.merge(go.routes());
        } else {
            protected = protected
                .route("/api/server/info", any(server_info::info))
                .route("/api/status", any(status));
        }
        if let Some((core, plan)) = direct_codex {
            protected = protected.merge(
                codex_stdio::Codex::start(core, plan, shutdown_requested.clone())
                    .await?
                    .routes(),
            );
        } else if let Some(core) = env::var_os("AGCLIO_RUNTIME_CORE") {
            protected = protected.merge(codex_host::routes(core.into(), shutdown_requested.subscribe())?);
        }
        app = app
            .merge(protected.route_layer(middleware::from_fn_with_state(auth, auth::require_auth)));
    }
    let app = app.with_state(BridgeState {
        version: version(),
        started: Instant::now(),
        info: Arc::new(server_info::ServerInfo::new(address)),
        shutdown_requested: shutdown_requested.clone(),
    });
    let ready = Ready {
        protocol: "agclio-bridge-v1",
        port: address.port(),
        pid: std::process::id(),
        nonce,
        upstream_pid,
    };
    {
        let mut stdout = io::stdout().lock();
        serde_json::to_writer(&mut stdout, &ready)?;
        writeln!(stdout)?;
        stdout.flush()?;
    }
    let server = async {
        axum::serve(listener, app)
            .with_graceful_shutdown(wait_for_shutdown(shutdown.clone()))
            .await
    };
    tokio::select! {
        result = server => result?,
        _ = async {
            wait_for_shutdown(shutdown.clone()).await;
            // Long-lived HTTP/SSE connections cannot keep the process past App teardown.
            tokio::time::sleep(Duration::from_millis(750)).await;
        } => {},
    }
    Ok(())
}

async fn wait_for_shutdown(mut shutdown: watch::Receiver<bool>) {
    let _ = shutdown.wait_for(|requested| *requested).await;
}
