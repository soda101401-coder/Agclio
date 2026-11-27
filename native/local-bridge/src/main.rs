use axum::{extract::State, routing::any, Json, Router};
use chrono::{SecondsFormat, Utc};
use serde::Serialize;
use std::{
    env,
    error::Error,
    io::{self, Write},
    net::{Ipv4Addr, SocketAddrV4},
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

async fn health(State(version): State<String>) -> Json<Health> {
    Json(Health {
        status: "ok",
        timestamp: Utc::now().to_rfc3339_opts(SecondsFormat::Secs, true),
        version,
    })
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
    let [flag, port] = args.as_slice() else {
        return Err("usage: agclio-local-bridge --port PORT".into());
    };
    if flag != "--port" {
        return Err("usage: agclio-local-bridge --port PORT".into());
    }

    let listener = TcpListener::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, port.parse()?)).await?;
    let app = Router::new()
        .route("/api/health", any(health))
        .with_state(version());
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
