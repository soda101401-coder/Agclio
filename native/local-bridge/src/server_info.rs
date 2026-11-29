use crate::BridgeState;
use axum::{
    extract::State,
    http::{header::HOST, HeaderMap},
    Json,
};
use serde_json::{json, Value};
use std::{env, ffi::CStr, net::SocketAddr, path::Path};

pub(crate) struct ServerInfo {
    address: SocketAddr,
    hostname: String,
    pub(crate) home: String,
    pub(crate) workspace: String,
}

impl ServerInfo {
    pub(crate) fn new_with_overrides(
        address: SocketAddr,
        home_override: Option<&Path>,
        workspace_override: Option<&Path>,
    ) -> Self {
        let home = home_override
            .map(|p| p.to_string_lossy().into_owned())
            .or_else(|| nonempty_env("HOME"))
            .unwrap_or_else(|| ".".to_owned());
        let workspace = workspace_override
            .map(|p| p.to_string_lossy().into_owned())
            .or_else(|| nonempty_env("WORKSPACE_DIR"))
            .or_else(|| {
                ["extra", "projects/gemini", "projects"]
                    .into_iter()
                    .map(|item| Path::new(&home).join(item))
                    .find(|path| path.is_dir())
                    .map(|path| path.to_string_lossy().into_owned())
            })
            .or_else(|| {
                env::current_dir()
                    .ok()
                    .map(|path| path.to_string_lossy().into_owned())
            })
            .unwrap_or_default();

        Self {
            address,
            hostname: hostname(),
            home,
            workspace,
        }
    }
}

fn nonempty_env(name: &str) -> Option<String> {
    env::var(name).ok().filter(|value| !value.is_empty())
}

fn hostname() -> String {
    let mut buffer = [0 as libc::c_char; 256];
    // The buffer is writable for its declared length, and the final byte remains NUL.
    if unsafe { libc::gethostname(buffer.as_mut_ptr(), buffer.len() - 1) } != 0 {
        return String::new();
    }
    unsafe { CStr::from_ptr(buffer.as_ptr()) }
        .to_string_lossy()
        .into_owned()
}

fn header<'a>(headers: &'a HeaderMap, key: &str) -> &'a str {
    headers
        .get(key)
        .and_then(|value| value.to_str().ok())
        .unwrap_or_default()
}

fn first_forwarded(value: &str) -> String {
    value
        .split(',')
        .next()
        .unwrap_or_default()
        .trim()
        .to_ascii_lowercase()
}

pub(crate) fn request_address(headers: &HeaderMap, fallback: &str) -> (bool, String) {
    let proto = first_forwarded(header(headers, "x-forwarded-proto"));
    let scheme = if proto == "https" { "https" } else { "http" };
    let forwarded_host = first_forwarded(header(headers, "x-forwarded-host"));
    let host = if forwarded_host.is_empty() {
        headers
            .get(HOST)
            .and_then(|value| value.to_str().ok())
            .filter(|value| !value.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| fallback.to_owned())
    } else {
        forwarded_host
    };
    let via_proxy = !header(headers, "x-forwarded-for").is_empty()
        || !header(headers, "x-forwarded-proto").is_empty();
    (via_proxy, format!("{scheme}://{host}"))
}

pub(crate) async fn info(State(state): State<BridgeState>, headers: HeaderMap) -> Json<Value> {
    let info = &state.info;
    let (via_proxy, public_base) = request_address(&headers, &info.address.to_string());
    let arch = match env::consts::ARCH {
        "aarch64" => "arm64",
        "x86_64" => "amd64",
        "x86" => "386",
        arch => arch,
    };

    Json(json!({
        "version": state.version,
        "backend": "rust",
        "mode": "standalone",
        "capabilities": state.capabilities,
        "os": env::consts::OS,
        "arch": arch,
        "hostname": info.hostname,
        "pid": std::process::id(),
        "home": info.home,
        "workspaceDir": info.workspace,
        "bind": info.address.ip().to_string(),
        "port": info.address.port().to_string(),
        "hubPort": "",
        "uptime": state.started.elapsed().as_secs_f64(),
        "viaProxy": via_proxy,
        "publicBase": public_base
    }))
}
