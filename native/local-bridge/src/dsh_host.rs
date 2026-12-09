//! Thin adapter supervising the official DeepSeek Harness (`dsh web`) foreground daemon
//! on top of the shared `daemon_host` lifecycle engine.
use crate::daemon_host::{
    BoundDaemon, DEFAULT_LOG_MAX_BYTES, DEFAULT_STARTUP_TIMEOUT, DaemonHost, DaemonMetadata,
    LaunchSpec, OutputLineProbe, ReusePolicy, strip_ansi,
};
use axum::{Json, Router, extract::State, http::StatusCode, response::IntoResponse, routing::post};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{collections::BTreeMap, io, path::PathBuf};
use tokio::sync::watch;

const DSH_UNSET_ENV: &[&str] = &["DEEPSEEK_API_KEY"];

#[derive(Clone)]
pub(crate) struct Host {
    inner: DaemonHost<LaunchEndpoint>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct LaunchEndpoint {
    port: u16,
    base_url: String,
    launch_url: String,
}

impl DaemonMetadata for LaunchEndpoint {
    fn port(&self) -> Option<u16> {
        Some(self.port)
    }
}

#[derive(Deserialize)]
struct BindRequest {
    runtime_id: String,
    execution_id: String,
    argv: Vec<String>,
    cwd: PathBuf,
    env: BTreeMap<String, String>,
    log: PathBuf,
    #[serde(default)]
    port: u16,
}

#[derive(Deserialize)]
struct StatusRequest {
    runtime_id: String,
}

#[derive(Deserialize)]
struct StopRequest {
    runtime_id: String,
    #[serde(default)]
    execution_id: Option<String>,
}

impl Host {
    pub(crate) fn new(core: PathBuf, shutdown: watch::Receiver<bool>) -> Self {
        Self { inner: DaemonHost::new(core, shutdown) }
    }

    pub(crate) fn routes<S: Clone + Send + Sync + 'static>(self) -> Router<S> {
        Router::new()
            .route("/api/local/dsh/bind", post(bind))
            .route("/api/local/dsh/status", post(status))
            .route("/api/local/dsh/stop", post(stop))
            .layer(axum::extract::DefaultBodyLimit::max(256 * 1024))
            .with_state(self)
    }

    async fn bind(&self, launch: BindRequest) -> io::Result<Value> {
        let spec = LaunchSpec {
            runtime_id: launch.runtime_id,
            execution_id: launch.execution_id,
            argv: launch.argv,
            cwd: launch.cwd,
            env: launch.env,
            log: launch.log,
            port: launch.port,
            startup_timeout: DEFAULT_STARTUP_TIMEOUT,
            log_max_bytes: DEFAULT_LOG_MAX_BYTES,
            unset_env: DSH_UNSET_ENV.iter().map(|key| (*key).to_owned()).collect(),
            reuse_policy: ReusePolicy::ReuseLive,
            service_label: "DSH",
            port_reservation: None,
        };
        let probe = OutputLineProbe::new(
            "DSH output stream closed before printing launch URL",
            extract_launch_endpoint,
        );
        let bound = self.inner.bind(spec, probe).await?;
        Ok(format_bind_response(&bound))
    }

    async fn status(&self, runtime_id: &str) -> Value {
        if let Some(bound) = self.inner.status(runtime_id).await {
            return format_status_response(&bound);
        }
        json!({
            "ok": true,
            "running": false,
            "runtime_id": runtime_id,
            "execution_id": Value::Null,
            "generation": Value::Null,
            "port": Value::Null,
            "base_url": Value::Null,
            "launch_url": Value::Null,
        })
    }

    async fn stop(&self, runtime_id: &str, execution_id: Option<&str>) -> io::Result<bool> {
        self.inner.stop(runtime_id, execution_id).await
    }

    pub(crate) async fn snapshot(&self) -> Value {
        self.inner.snapshot().await
    }

    pub(crate) async fn stop_all(&self) -> io::Result<()> {
        self.inner.stop_all().await
    }
}

fn resolve_base_url(bound: &BoundDaemon<LaunchEndpoint>) -> String {
    if bound.metadata.base_url.is_empty() && bound.port != 0 {
        format!("http://127.0.0.1:{}", bound.port)
    } else {
        bound.metadata.base_url.clone()
    }
}

fn format_bind_response(bound: &BoundDaemon<LaunchEndpoint>) -> Value {
    json!({
        "ok": true,
        "runtime_id": bound.runtime_id,
        "execution_id": bound.execution_id,
        "generation": bound.generation,
        "port": bound.port,
        "base_url": resolve_base_url(bound),
        "launch_url": bound.metadata.launch_url,
    })
}

fn format_status_response(bound: &BoundDaemon<LaunchEndpoint>) -> Value {
    json!({
        "ok": true,
        "running": true,
        "runtime_id": bound.runtime_id,
        "execution_id": bound.execution_id,
        "generation": bound.generation,
        "port": bound.port,
        "base_url": resolve_base_url(bound),
        "launch_url": bound.metadata.launch_url,
    })
}

fn extract_launch_endpoint(line: &str) -> Option<LaunchEndpoint> {
    let cleaned = strip_ansi(line);
    let mut rest = cleaned.as_str();
    while let Some(idx) = rest.find("http://") {
        let candidate = &rest[idx..];
        let end = candidate
            .find(|c: char| {
                c.is_whitespace() || matches!(c, '"' | '\'' | '<' | '>' | '`' | ')' | ']' | '}')
            })
            .unwrap_or(candidate.len());
        let raw = candidate[..end].trim_end_matches(|c: char| matches!(c, '.' | ',' | ';'));
        if let Ok(parsed) = url::Url::parse(raw) {
            let is_loopback = matches!(parsed.host_str(), Some("127.0.0.1" | "localhost"));
            let has_token = parsed.query_pairs().any(|(key, value)| key == "token" && !value.is_empty());
            if parsed.scheme() == "http" && is_loopback && has_token {
                if let Some(port) = parsed.port_or_known_default() {
                    return Some(LaunchEndpoint {
                        port,
                        base_url: format!("http://127.0.0.1:{port}"),
                        launch_url: raw.to_owned(),
                    });
                }
            }
        }
        rest = &candidate["http://".len()..];
    }
    None
}

fn response(result: io::Result<Value>) -> impl IntoResponse {
    match result {
        Ok(value) => (StatusCode::OK, Json(value)),
        Err(error) => {
            (StatusCode::SERVICE_UNAVAILABLE, Json(json!({"ok": false, "error": error.to_string()})))
        }
    }
}

async fn bind(State(host): State<Host>, Json(launch): Json<BindRequest>) -> impl IntoResponse {
    response(
        tokio::spawn(async move { host.bind(launch).await })
            .await
            .map_err(io::Error::other)
            .and_then(|result| result),
    )
}

async fn status(State(host): State<Host>, Json(request): Json<StatusRequest>) -> Json<Value> {
    Json(host.status(&request.runtime_id).await)
}

async fn stop(State(host): State<Host>, Json(request): Json<StopRequest>) -> impl IntoResponse {
    response(
        tokio::spawn(async move {
            let stopped = host.stop(&request.runtime_id, request.execution_id.as_deref()).await?;
            Ok(json!({"ok": true, "stopped": stopped}))
        })
        .await
        .map_err(io::Error::other)
        .and_then(|result| result),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::daemon_host::sanitize_env;
    use std::time::Duration;

    #[test]
    fn strips_ansi_escape_sequences() {
        let raw = "\x1b[1;32mReady:\x1b[0m \x1b[4;36mhttp://127.0.0.1:41234/?token=abc123\x1b[0m";
        assert_eq!(strip_ansi(raw), "Ready: http://127.0.0.1:41234/?token=abc123");

        let osc = "\x1b]8;;http://localhost:8080/?token=xyz\x07Open Link\x1b]8;;\x07";
        assert_eq!(strip_ansi(osc), "Open Link");
    }

    #[test]
    fn extracts_launch_url_base_url_and_port() {
        let loopback =
            extract_launch_endpoint("  Local: \x1b[36mhttp://127.0.0.1:43210/?token=tok_123-abc\x1b[0m  ")
                .unwrap();
        assert_eq!(loopback.port, 43210);
        assert_eq!(loopback.base_url, "http://127.0.0.1:43210");
        assert_eq!(loopback.launch_url, "http://127.0.0.1:43210/?token=tok_123-abc");

        let localhost =
            extract_launch_endpoint("Open (http://localhost:8765/?token=one-time).").unwrap();
        assert_eq!(localhost.port, 8765);
        assert_eq!(localhost.base_url, "http://127.0.0.1:8765");
        assert_eq!(localhost.launch_url, "http://localhost:8765/?token=one-time");

        assert!(extract_launch_endpoint("http://127.0.0.1:8765/").is_none());
        assert!(extract_launch_endpoint("http://127.0.0.1:8765/?token=").is_none());
        assert!(extract_launch_endpoint("http://example.com:8765/?token=secret").is_none());
    }

    #[test]
    fn removes_deepseek_api_key_from_env() {
        let mut env = BTreeMap::from([
            ("DEEPSEEK_API_KEY".to_owned(), "sk-secret".to_owned()),
            ("HOME".to_owned(), "/data/local/home".to_owned()),
            ("PATH".to_owned(), "/usr/bin".to_owned()),
        ]);
        sanitize_env(&mut env, DSH_UNSET_ENV);
        assert!(!env.contains_key("DEEPSEEK_API_KEY"));
        assert_eq!(env.get("HOME").map(String::as_str), Some("/data/local/home"));
        assert_eq!(env.get("PATH").map(String::as_str), Some("/usr/bin"));
    }

    #[tokio::test]
    async fn live_daemon_is_reused_and_status_and_stop_respect_state() {
        let (_shutdown, receiver) = watch::channel(false);
        let host = Host::new(PathBuf::from("runtime-core"), receiver);
        let (mut stopped, done) = host.inner.insert_for_test(
            "app:termux",
            "0123456789abcdef0123456789abcdef",
            "01234567-89ab-cdef-0123-456789abcdef",
            41234,
            LaunchEndpoint {
                port: 41234,
                base_url: "http://127.0.0.1:41234".into(),
                launch_url: "http://127.0.0.1:41234/?token=live-token".into(),
            },
            "DSH",
        );

        let bound = host
            .bind(BindRequest {
                runtime_id: "app:termux".into(),
                execution_id: "0123456789abcdef0123456789abcdef".into(),
                argv: Vec::new(),
                cwd: PathBuf::from("/tmp"),
                env: BTreeMap::new(),
                log: PathBuf::from("/tmp/dsh.log"),
                port: 41234,
            })
            .await
            .unwrap();
        assert_eq!(bound["ok"], true);
        assert_eq!(bound["port"], 41234);
        assert_eq!(bound["base_url"], "http://127.0.0.1:41234");
        assert_eq!(bound["launch_url"], "http://127.0.0.1:41234/?token=live-token");

        let running_status = host.status("app:termux").await;
        assert_eq!(running_status["ok"], true);
        assert_eq!(running_status["running"], true);
        assert_eq!(running_status["port"], 41234);

        let missing_status = host.status("app:missing").await;
        assert_eq!(missing_status["ok"], true);
        assert_eq!(missing_status["running"], false);
        assert!(missing_status["execution_id"].is_null());
        assert!(missing_status["port"].is_null());
        assert!(missing_status["base_url"].is_null());
        assert!(missing_status["launch_url"].is_null());

        assert!(!host.stop("app:termux", Some("other-exec")).await.unwrap());
        assert!(!*stopped.borrow());

        let stop_host = host.clone();
        let stop_task = tokio::spawn(async move { stop_host.stop("app:termux", None).await });
        tokio::time::timeout(Duration::from_secs(5), stopped.wait_for(|v| *v))
            .await
            .unwrap()
            .unwrap();
        done.send_replace(Some(true));
        assert!(stop_task.await.unwrap().unwrap());
        assert_eq!(host.status("app:termux").await["running"], false);
    }
}
