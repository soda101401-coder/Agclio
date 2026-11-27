mod auth;

use axum::{extract::State, middleware, routing::any, Json, Router};
use chrono::{SecondsFormat, Utc};
use serde::Serialize;
use std::{
    env,
    error::Error,
    io::{self, Write},
    net::{Ipv4Addr, SocketAddrV4},
    path::Path,
    time::Instant,
};
use tokio::{net::TcpListener, sync::oneshot};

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

#[derive(Serialize)]
struct Ready {
    protocol: &'static str,
    port: u16,
    pid: u32,
}

#[tokio::main(flavor = "current_thread")]
async fn main() -> Result<(), Box<dyn Error>> {
    let args: Vec<_> = env::args().skip(1).collect();
    let (port, auth) = match args.as_slice() {
        [flag, port] if flag == "--port" => (port, None),
        [flag, port, token_flag, token_file]
            if flag == "--port" && token_flag == "--token-file" =>
        {
            (port, Some(auth::Auth::from_file(Path::new(token_file))?))
        }
        _ => return Err("usage: agclio-local-bridge --port PORT [--token-file PATH]".into()),
    };

    let listener = TcpListener::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, port.parse()?)).await?;
    let mut app = Router::new().route("/api/health", any(health));
    if let Some(auth) = auth {
        let protected = Router::new()
            .route("/api/status", any(status))
            .route_layer(middleware::from_fn_with_state(auth, auth::require_auth));
        app = app.merge(protected);
    }
    let app = app.with_state(BridgeState {
        version: version(),
        started: Instant::now(),
    });
    let (parent_closed, shutdown) = oneshot::channel();
    std::thread::Builder::new()
        .name("parent-pipe".to_owned())
        .spawn(move || {
            let _ = io::copy(&mut io::stdin().lock(), &mut io::sink());
            let _ = parent_closed.send(());
        })?;
    let ready = Ready {
        protocol: "agclio-bridge-v1",
        port: listener.local_addr()?.port(),
        pid: std::process::id(),
    };
    {
        let mut stdout = io::stdout().lock();
        serde_json::to_writer(&mut stdout, &ready)?;
        writeln!(stdout)?;
        stdout.flush()?;
    }
    // Dropping the server on EOF also ends incomplete HTTP connections.
    tokio::select! {
        result = async { axum::serve(listener, app).await } => result?,
        _ = shutdown => {},
    }
    Ok(())
}
