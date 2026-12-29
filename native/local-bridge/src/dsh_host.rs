//! Thin adapter supervising the official DeepSeek Harness (`dsh web`) foreground daemon
//! on top of the shared `daemon_host` lifecycle engine.
use crate::daemon_host::{
    BoundDaemon, DEFAULT_LOG_MAX_BYTES, DaemonHost, DaemonMetadata,
    LaunchSpec, OutputLineProbe, ReusePolicy, strip_ansi,
};
use axum::{Json, Router, extract::State, http::StatusCode, response::IntoResponse, routing::post};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{collections::BTreeMap, io, path::PathBuf, time::Duration};
use tokio::sync::watch;

const DSH_UNSET_ENV: &[&str] = &["DEEPSEEK_API_KEY"];

#[derive(Clone)]
pub(crate) struct Host {
    inner: DaemonHost<LaunchEndpoint>,
    active_mux: std::sync::Arc<std::sync::Mutex<std::collections::HashMap<(String, String), usize>>>,
}

pub(crate) struct MuxLease {
    host: Host,
    key: (String, String),
}

impl Drop for MuxLease {
    fn drop(&mut self) {
        {
            let mut map = self.host.active_mux.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(count) = map.get_mut(&self.key) {
                *count = count.saturating_sub(1);
                if *count == 0 {
                    map.remove(&self.key);
                }
            }
        }
        self.host.inner.touch_runtime(&self.key.0);
    }
}

#[derive(Clone, PartialEq, Eq)]
struct LaunchEndpoint {
    profile: String,
    port: u16,
    base_url: String,
    launch_url: String,
    team_token:Option<String>,
}
impl std::fmt::Debug for LaunchEndpoint {
    fn fmt(&self,f:&mut std::fmt::Formatter<'_>)->std::fmt::Result{f.debug_struct("LaunchEndpoint").field("profile",&self.profile).field("port",&self.port).field("base_url",&self.base_url).finish_non_exhaustive()}
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct ActiveEndpoint {
    pub(crate) runtime_id: String,
    pub(crate) generation: String,
    pub(crate) port: u16,
    pub(crate) base_url: String,
    pub(crate) launch_url: String,
}

impl DaemonMetadata for LaunchEndpoint {
    fn port(&self) -> Option<u16> {
        Some(self.port)
    }
    fn profile(&self) -> Option<&str> { Some(&self.profile) }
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
        Self {
            inner: DaemonHost::new(core, shutdown),
            active_mux: std::sync::Arc::default(),
        }
    }

    pub(crate) fn acquire_mux_lease(&self, runtime_id: &str, generation: &str) -> MuxLease {
        let key = (runtime_id.to_owned(), generation.to_owned());
        {
            let mut map = self.active_mux.lock().unwrap_or_else(|e| e.into_inner());
            *map.entry(key.clone()).or_insert(0) += 1;
        }
        self.inner.touch_runtime(runtime_id);
        MuxLease { host: self.clone(), key }
    }

    pub(crate) fn has_active_mux(&self, runtime_id: &str, generation: &str) -> bool {
        self.active_mux
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&(runtime_id.to_owned(), generation.to_owned()))
            .copied()
            .unwrap_or(0)
            > 0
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
        let profile = profile_from_dsh_home(launch.env.get("DSH_HOME").map(String::as_str))?;
        let wants_private_scope=launch.env.get("AGCLIO_DSH_TEAM_STDIN").is_some_and(|v|v=="1")||launch.argv.iter().any(|v|v=="AGCLIO_DSH_TEAM_STDIN=1");
        let token=if wants_private_scope{
            let mut secret=[0u8;32];std::io::Read::read_exact(&mut std::fs::File::open("/dev/urandom")?,&mut secret)?;Some(hex::encode(secret))
        }else{None};
        let spec = LaunchSpec {
            runtime_id: launch.runtime_id,
            execution_id: launch.execution_id,
            argv: launch.argv,
            cwd: launch.cwd,
            env: launch.env,
            log: launch.log,
            port: launch.port,
            startup_timeout: Duration::from_secs(75),
            log_max_bytes: DEFAULT_LOG_MAX_BYTES,
            unset_env: DSH_UNSET_ENV.iter().map(|key| (*key).to_owned()).collect(),
            reuse_policy: ReusePolicy::ReuseLive,
            service_label: "DSH",
            port_reservation: None,
            private_startup_frame:token.as_ref().map(|value|format!("AGCLIO_DSH_TEAM1 {value}\n").into_bytes()),
        };
        let launch_profile = profile.clone();
        let probe = OutputLineProbe::new(
            "DSH output stream closed before printing launch URL",
            move |line|extract_launch_endpoint(line,&launch_profile).map(|mut endpoint|{endpoint.team_token=token.clone();endpoint}),
        );
        let bound = self.inner.bind(spec, probe).await?;
        if bound.metadata.profile != profile {
            return Err(io::Error::other("This DSH runtime is already running for another storage profile"));
        }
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
            "profile": Value::Null,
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

    pub(crate) async fn active_endpoint(&self, profile: &str, runtime_id: Option<&str>) -> Option<ActiveEndpoint> {
        fn endpoint(bound: BoundDaemon<LaunchEndpoint>, profile: &str) -> Option<ActiveEndpoint> {
            if bound.metadata.profile != profile {
                return None;
            }
            Some(ActiveEndpoint {
                runtime_id: bound.runtime_id.clone(),
                generation: bound.generation.clone(),
                port: bound.port,
                base_url: resolve_base_url(&bound),
                launch_url: bound.metadata.launch_url,
            })
        }
        if let Some(id) = runtime_id {
            return endpoint(self.inner.status(id).await?, profile);
        }
        let snapshot = self.inner.snapshot().await;
        let mut matches = None;
        for row in snapshot["instances"].as_array()? {
            // The inventory reports a busy slot as running=false without a phase.
            // It is not evidence that no other runtime owns this profile.
            row["phase"].as_str()?;
            if row["running"].as_bool() != Some(true) {
                continue;
            }
            let Some(id) = row["runtimeId"].as_str() else { continue; };
            let Some(bound) = self.inner.status(id).await else { continue; };
            let Some(active) = endpoint(bound, profile) else { continue; };
            if matches.is_some() {
                return None;
            }
            matches = Some(active);
        }
        matches
    }

    #[cfg(test)]
    pub(crate) fn insert_for_test(&self, profile: &str, runtime_id: &str, generation: &str, port: u16)
        -> (watch::Receiver<bool>, watch::Sender<Option<bool>>)
    {
        self.inner.insert_for_test(runtime_id, "0123456789abcdef0123456789abcdef", generation, port, LaunchEndpoint {
            profile: profile.to_owned(),
            port,
            base_url: format!("http://127.0.0.1:{port}"),
            launch_url: format!("http://127.0.0.1:{port}"),
            team_token:None,
        }, "DSH")
    }

    pub(crate) fn is_generation_live(&self,runtime:&str,generation:&str)->bool{self.inner.is_generation_live(runtime,generation)}
    pub(crate) async fn team_scope_token(&self,profile:&str,runtime:&str,generation:&str)->Option<String>{
        self.inner.with_running(runtime,|bound|if bound.metadata.profile==profile&&bound.generation==generation{bound.metadata.team_token}else{None}).await.flatten()
    }
    pub(crate) fn active_count(&self) -> usize {
        self.inner.active_count()
    }

    pub(crate) fn occupied_count(&self) -> usize { self.inner.occupied_count() }

    pub(crate) fn residency_key(&self, profile: &str, runtime: &str) -> Option<crate::session_runtime::residency::Key> {
        Some(crate::session_runtime::residency::Key {
            provider: crate::session_runtime::types::ProviderId::Dsh,
            runtime: runtime.to_owned(),
            generation: self.inner.resident_generation(runtime, |meta| meta.profile == profile)?,
        })
    }

    pub(crate) async fn reap_resident(
        &self,
        profile: &str,
        runtime: &str,
        generation: &str,
        idle_after: Duration,
        store: Option<&crate::session_runtime::store::SessionStore>,
    ) -> bool {
        if self.has_active_mux(runtime, generation)
            || store.is_some_and(|s| s.runtime_has_active_work(crate::session_runtime::types::ProviderId::Dsh, runtime))
        {
            return false;
        }
        self.inner.retire_resident(runtime, generation, idle_after, |meta| meta.profile == profile).await
    }

    pub(crate) async fn reap_idle(
        &self,
        idle_after: Duration,
        store: Option<&crate::session_runtime::store::SessionStore>,
    ) -> usize {
        self.inner
            .reap_idle_checked(idle_after, |runtime, generation| {
                !self.has_active_mux(runtime, generation)
                    && !store.is_some_and(|s| s.runtime_has_active_work(crate::session_runtime::types::ProviderId::Dsh, runtime))
            })
            .await
    }

    pub(crate) async fn stop_all(&self) -> io::Result<()> {
        self.inner.stop_all().await
    }
}

/// Minimal zero-extra-dependency RFC 6455 WebSocket client over loopback TCP
/// (used by DSH `/api/remote.mux`).
pub(crate) mod ws_client {
    use base64::{Engine as _, engine::general_purpose::STANDARD as BASE64};
    use sha1::{Digest, Sha1};
    use std::io;
    use tokio::{
        io::{AsyncReadExt, AsyncWriteExt, ReadHalf, WriteHalf},
        net::TcpStream,
    };

    const WS_GUID: &str = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    const MAX_FRAME_LEN: usize = 32 * 1024 * 1024;

    #[derive(Debug, Clone, PartialEq, Eq)]
    pub(crate) enum WsMessage {
        Text(String),
        Binary(Vec<u8>),
        Ping(Vec<u8>),
    }

    pub(crate) struct WsWriter {
        inner: WriteHalf<TcpStream>,
        mask_seed: u32,
    }

    pub(crate) struct WsReader {
        inner: ReadHalf<TcpStream>,
        buf: Vec<u8>,
    }

    pub(crate) async fn connect(
        ws_url: &str,
        extra_headers: &[(&str, &str)],
    ) -> io::Result<(WsWriter, WsReader)> {
        let parsed = url::Url::parse(ws_url)
            .map_err(|e| io::Error::new(io::ErrorKind::InvalidInput, format!("Invalid ws URL: {e}")))?;
        if parsed.scheme() != "ws" {
            return Err(io::Error::new(
                io::ErrorKind::Unsupported,
                format!("Unsupported WebSocket scheme '{}' (expected ws://)", parsed.scheme()),
            ));
        }
        let host = parsed.host_str().ok_or_else(|| io::Error::other("Missing WebSocket host"))?;
        let port = parsed.port_or_known_default().unwrap_or(80);
        let authority = match parsed.port() {
            Some(p) => format!("{host}:{p}"),
            None => host.to_owned(),
        };
        let path_and_query = match parsed.query() {
            Some(q) => format!("{}?{q}", parsed.path()),
            None => parsed.path().to_owned(),
        };
        let mut stream = tokio::time::timeout(
            std::time::Duration::from_secs(10),
            TcpStream::connect((host, port)),
        )
        .await
        .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "WebSocket TCP connect timed out"))??;
        let _ = stream.set_nodelay(true);

        let now_ns = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let key_bytes = now_ns.to_le_bytes();
        let ws_key = BASE64.encode(key_bytes);

        let mut req = format!(
            "GET {path_and_query} HTTP/1.1\r\nHost: {authority}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: {ws_key}\r\nSec-WebSocket-Version: 13\r\n"
        );
        for (name, val) in extra_headers {
            req.push_str(name);
            req.push_str(": ");
            req.push_str(val);
            req.push_str("\r\n");
        }
        req.push_str("\r\n");
        stream.write_all(req.as_bytes()).await?;
        stream.flush().await?;

        let mut hdr_buf = Vec::with_capacity(1024);
        let mut tmp = [0u8; 1024];
        let hdr_end = tokio::time::timeout(std::time::Duration::from_secs(10), async {
            loop {
                if let Some(pos) = hdr_buf.windows(4).position(|w| w == b"\r\n\r\n") {
                    return Ok::<usize, io::Error>(pos + 4);
                }
                if hdr_buf.len() > 16_384 {
                    return Err(io::Error::other("WebSocket upgrade response headers too large"));
                }
                let n = stream.read(&mut tmp).await?;
                if n == 0 {
                    return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "EOF during WebSocket handshake"));
                }
                hdr_buf.extend_from_slice(&tmp[..n]);
            }
        })
        .await
        .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "WebSocket upgrade handshake timed out"))??;

        let header_str = String::from_utf8_lossy(&hdr_buf[..hdr_end]);
        let mut lines = header_str.split("\r\n");
        let status_line = lines.next().unwrap_or("");
        if !status_line.contains(" 101 ") {
            return Err(io::Error::other(format!("WebSocket upgrade rejected: {status_line}")));
        }
        let mut accept_digest = Sha1::new();
        accept_digest.update(ws_key.as_bytes());
        accept_digest.update(WS_GUID.as_bytes());
        let expected_accept = BASE64.encode(accept_digest.finalize());
        let accept_ok = lines.any(|line| {
            line.split_once(':')
                .is_some_and(|(k, v)| k.eq_ignore_ascii_case("sec-websocket-accept") && v.trim() == expected_accept)
        });
        if !accept_ok {
            return Err(io::Error::other("Invalid Sec-WebSocket-Accept header"));
        }

        let leftover = hdr_buf[hdr_end..].to_vec();
        let (read_half, write_half) = tokio::io::split(stream);
        let mask_seed = (now_ns as u32) ^ 0x9e37_79b9;
        Ok((
            WsWriter { inner: write_half, mask_seed },
            WsReader { inner: read_half, buf: leftover },
        ))
    }

    impl WsWriter {
        pub(crate) async fn send_text(&mut self, text: &str) -> io::Result<()> {
            self.send_frame(0x1, text.as_bytes()).await
        }

        pub(crate) async fn send_binary(&mut self, data: &[u8]) -> io::Result<()> {
            self.send_frame(0x2, data).await
        }

        pub(crate) async fn send_pong(&mut self, data: &[u8]) -> io::Result<()> {
            self.send_frame(0xA, data).await
        }

        #[allow(dead_code)]
        pub(crate) async fn send_close(&mut self) -> io::Result<()> {
            self.send_frame(0x8, &[]).await
        }

        async fn send_frame(&mut self, opcode: u8, payload: &[u8]) -> io::Result<()> {
            self.mask_seed = self.mask_seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            let mask = self.mask_seed.to_be_bytes();
            let mut frame = Vec::with_capacity(14 + payload.len());
            frame.push(0x80 | (opcode & 0x0f));
            let len = payload.len();
            if len < 126 {
                frame.push(0x80 | (len as u8));
            } else if len <= 65_535 {
                frame.push(0x80 | 126);
                frame.extend_from_slice(&(len as u16).to_be_bytes());
            } else {
                frame.push(0x80 | 127);
                frame.extend_from_slice(&(len as u64).to_be_bytes());
            }
            frame.extend_from_slice(&mask);
            for (i, &b) in payload.iter().enumerate() {
                frame.push(b ^ mask[i & 3]);
            }
            self.inner.write_all(&frame).await?;
            self.inner.flush().await
        }
    }

    impl WsReader {
        async fn read_exact_buffered(&mut self, n: usize) -> io::Result<Vec<u8>> {
            while self.buf.len() < n {
                let mut tmp = [0u8; 4096];
                let count = self.inner.read(&mut tmp).await?;
                if count == 0 {
                    return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "WebSocket closed"));
                }
                self.buf.extend_from_slice(&tmp[..count]);
            }
            Ok(self.buf.drain(..n).collect())
        }

        pub(crate) async fn next_message(&mut self) -> io::Result<Option<WsMessage>> {
            let mut frag_opcode: Option<u8> = None;
            let mut frag_buf: Vec<u8> = Vec::new();
            loop {
                let hdr = match self.read_exact_buffered(2).await {
                    Ok(h) => h,
                    Err(e) if e.kind() == io::ErrorKind::UnexpectedEof => return Ok(None),
                    Err(e) => return Err(e),
                };
                let fin = (hdr[0] & 0x80) != 0;
                let opcode = hdr[0] & 0x0f;
                let masked = (hdr[1] & 0x80) != 0;
                let len7 = (hdr[1] & 0x7f) as u64;
                let payload_len = match len7 {
                    126 => {
                        let b = self.read_exact_buffered(2).await?;
                        u16::from_be_bytes([b[0], b[1]]) as usize
                    }
                    127 => {
                        let b = self.read_exact_buffered(8).await?;
                        let len = u64::from_be_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]]);
                        if len > MAX_FRAME_LEN as u64 {
                            return Err(io::Error::other("WebSocket frame exceeds limit"));
                        }
                        len as usize
                    }
                    n => n as usize,
                };
                if payload_len > MAX_FRAME_LEN {
                    return Err(io::Error::other("WebSocket frame exceeds limit"));
                }
                let mask = if masked { Some(self.read_exact_buffered(4).await?) } else { None };
                let mut payload = if payload_len > 0 {
                    self.read_exact_buffered(payload_len).await?
                } else {
                    Vec::new()
                };
                if let Some(m) = mask {
                    for (i, b) in payload.iter_mut().enumerate() {
                        *b ^= m[i & 3];
                    }
                }
                match opcode {
                    0x8 => return Ok(None),
                    0x9 => return Ok(Some(WsMessage::Ping(payload))),
                    0xA => continue,
                    0x0 => {
                        if frag_buf.len().saturating_add(payload.len()) > MAX_FRAME_LEN {
                            return Err(io::Error::other("WebSocket fragmented message exceeds limit"));
                        }
                        frag_buf.extend_from_slice(&payload);
                        if fin {
                            let op = frag_opcode.take().unwrap_or(0x1);
                            let data = std::mem::take(&mut frag_buf);
                            return if op == 0x1 {
                                Ok(Some(WsMessage::Text(String::from_utf8_lossy(&data).into_owned())))
                            } else {
                                Ok(Some(WsMessage::Binary(data)))
                            };
                        }
                    }
                    0x1 | 0x2 => {
                        if fin {
                            return if opcode == 0x1 {
                                Ok(Some(WsMessage::Text(String::from_utf8_lossy(&payload).into_owned())))
                            } else {
                                Ok(Some(WsMessage::Binary(payload)))
                            };
                        }
                        frag_opcode = Some(opcode);
                        frag_buf = payload;
                    }
                    _ => {}
                }
            }
        }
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
        "profile": bound.metadata.profile,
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
        "profile": bound.metadata.profile,
        "port": bound.port,
        "base_url": resolve_base_url(bound),
        "launch_url": bound.metadata.launch_url,
    })
}

// Android's existing AgentPersistentStorage guest path is .../profiles/<profile>/dsh.
// Derive the scope from the actual launch environment (not the request's session header).
fn profile_from_dsh_home(home: Option<&str>) -> io::Result<String> {
    let Some(home) = home else { return Ok("default".to_owned()); };
    let path = std::path::Path::new(home);
    let profile = path.parent().and_then(|parent| {
        if path.file_name()?.to_str()? != "dsh" || parent.parent()?.file_name()?.to_str()? != "profiles" {
            return None;
        }
        let profile = parent.file_name()?.to_str()?;
        crate::services::storage::shared_profile(profile).then_some(profile)
    });
    profile.map(str::to_owned).ok_or_else(|| io::Error::new(io::ErrorKind::InvalidInput, "DSH_HOME is not scoped to an Agent storage profile"))
}

fn extract_launch_endpoint(line: &str, profile: &str) -> Option<LaunchEndpoint> {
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
                        profile: profile.to_owned(),
                        port,
                        base_url: format!("http://127.0.0.1:{port}"),
                        launch_url: raw.to_owned(),
                        team_token:None,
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
            extract_launch_endpoint("  Local: \x1b[36mhttp://127.0.0.1:43210/?token=tok_123-abc\x1b[0m  ", "default")
                .unwrap();
        assert_eq!(loopback.port, 43210);
        assert_eq!(loopback.base_url, "http://127.0.0.1:43210");
        assert_eq!(loopback.launch_url, "http://127.0.0.1:43210/?token=tok_123-abc");

        let localhost =
            extract_launch_endpoint("Open (http://localhost:8765/?token=one-time).", "default").unwrap();
        assert_eq!(localhost.port, 8765);
        assert_eq!(localhost.base_url, "http://127.0.0.1:8765");
        assert_eq!(localhost.launch_url, "http://localhost:8765/?token=one-time");

        assert!(extract_launch_endpoint("http://127.0.0.1:8765/", "default").is_none());
        assert!(extract_launch_endpoint("http://127.0.0.1:8765/?token=", "default").is_none());
        assert!(extract_launch_endpoint("http://example.com:8765/?token=secret", "default").is_none());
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
                profile: "default".into(),
                port: 41234,
                base_url: "http://127.0.0.1:41234".into(),
                launch_url: "http://127.0.0.1:41234/?token=live-token".into(),
                team_token:None,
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
        assert_eq!(bound["profile"], "default");
        assert_eq!(bound["base_url"], "http://127.0.0.1:41234");
        assert_eq!(bound["launch_url"], "http://127.0.0.1:41234/?token=live-token");

        let running_status = host.status("app:termux").await;
        assert_eq!(running_status["ok"], true);
        assert_eq!(running_status["running"], true);
        assert_eq!(running_status["port"], 41234);
        assert_eq!(running_status["profile"], bound["profile"]);
        assert_eq!(running_status["generation"], bound["generation"]);

        let missing_status = host.status("app:missing").await;
        assert_eq!(missing_status["ok"], true);
        assert_eq!(missing_status["running"], false);
        assert!(missing_status["execution_id"].is_null());
        assert!(missing_status["profile"].is_null());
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

#[cfg(test)]
mod reaper_guard_tests {
    use super::*;

    #[tokio::test]
    async fn active_mux_lease_blocks_reap_and_releases_on_drop() {
        let (_tx, rx) = watch::channel(false);
        let host = Host::new(std::env::current_exe().unwrap(), rx);
        assert!(!host.has_active_mux("app:termux", "gen-1"));
        let lease = host.acquire_mux_lease("app:termux", "gen-1");
        assert!(host.has_active_mux("app:termux", "gen-1"));
        assert!(!host.reap_resident("default", "app:termux", "gen-1", Duration::ZERO, None).await);
        drop(lease);
        assert!(!host.has_active_mux("app:termux", "gen-1"));
    }
}
