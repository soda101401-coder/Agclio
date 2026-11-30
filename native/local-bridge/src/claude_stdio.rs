//! Staged Claude Code stream-json transport in the existing authenticated host.
//! Runtime Core owns each process tree. The CLI owns tools, permissions and transcripts.
use axum::{
    extract::{DefaultBodyLimit, Path, Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, BTreeSet, VecDeque},
    io,
    path::{Path as FsPath, PathBuf},
    process::Stdio,
    sync::{Arc, atomic::{AtomicU64, Ordering}},
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    process::{Child, ChildStdin, Command},
    sync::{watch, Mutex},
    time::timeout,
};

const MAX_FRAME: usize = 8 * 1024 * 1024;
const MAX_REPLAY: usize = 16 * 1024 * 1024;
const MAX_SESSIONS: usize = 8;
const MAX_PENDING: usize = 256;
static NEXT: AtomicU64 = AtomicU64::new(0);

fn generation() -> u64 {
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default()
        .as_micros().min((i64::MAX - 1) as u128) as u64;
    let previous = NEXT.fetch_update(Ordering::Relaxed, Ordering::Relaxed,
        |v| Some(now.max(v.saturating_add(1)))).unwrap_or(0);
    now.max(previous.saturating_add(1))
}

fn invalid(message: &'static str) -> io::Error { io::Error::other(message) }

fn valid_session(id: &str) -> bool {
    id.len() == 36 && id.bytes().enumerate().all(|(i,b)|
        if matches!(i, 8 | 13 | 18 | 23) { b == b'-' } else { b.is_ascii_hexdigit() })
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Launch {
    // Trusted Android RuntimeEnvironment plan, including any Linux launcher prefix.
    argv_prefix: Vec<String>,
    cwd: PathBuf,
    env: BTreeMap<String, String>,
    resume: bool,
    model: Option<String>,
    permission_mode: Option<String>,
    effort: Option<String>,
}

impl Launch {
    fn frame(&self, id: &str) -> io::Result<Vec<u8>> {
        if !valid_session(id) || !self.cwd.is_absolute()
            || !self.argv_prefix.first().is_some_and(|p| FsPath::new(p).is_absolute())
            || self.argv_prefix.iter().any(|p| p.contains('\0'))
            || self.env.iter().any(|(k,v)| k.is_empty() || k.contains('=') || k.contains('\0') || v.contains('\0')) {
            return Err(invalid("Invalid Claude launch plan"));
        }
        let mut argv = self.argv_prefix.clone();
        argv.extend(["-p", "--input-format", "stream-json", "--output-format", "stream-json",
            "--verbose", "--permission-prompt-tool", "stdio", "--include-partial-messages",
            "--replay-user-messages", "--setting-sources=user,project,local"]
            .into_iter().map(str::to_owned));
        argv.push(if self.resume { "--resume" } else { "--session-id" }.into());
        argv.push(id.into());
        if let Some(model) = &self.model {
            if model.is_empty() || model.starts_with('-') || model.contains('\0') {
                return Err(invalid("Invalid Claude model"));
            }
            argv.extend(["--model".into(), model.clone()]);
        }
        if let Some(mode) = &self.permission_mode {
            if !matches!(mode.as_str(), "default" | "manual" | "acceptEdits" | "plan" | "auto" | "dontAsk") {
                return Err(invalid("Unsupported Claude permission mode"));
            }
            argv.extend(["--permission-mode".into(), mode.clone()]);
        }
        if let Some(effort) = &self.effort {
            if effort.is_empty() || effort.starts_with('-') || effort.contains('\0') {
                return Err(invalid("Invalid Claude effort"));
            }
            argv.extend(["--effort".into(), effort.clone()]);
        }
        let frame = serde_json::to_vec(&json!({"argv":argv,"env":self.env,"owned_tree":true}))?;
        if frame.len() > 256 * 1024 { return Err(invalid("Claude launch frame too large")); }
        Ok(frame)
    }
}

struct Stream {
    live: bool,
    next: u64,
    bytes: usize,
    replay: VecDeque<(u64, usize, Arc<Value>)>,
    pending: BTreeSet<String>,
    seen_requests: BTreeSet<String>,
    // IDs of outstanding client control requests, independent of CLI request IDs.
    outbound: BTreeSet<String>,
    initialized: bool,
    exit_code: Option<i32>,
    reason: Option<&'static str>,
}

impl Stream {
    fn new() -> Self {
        Self { live:true, next:0, bytes:0, replay:VecDeque::new(),
            pending:BTreeSet::new(), seen_requests:BTreeSet::new(), outbound:BTreeSet::new(), initialized:false,
            exit_code:None, reason:None }
    }
    fn first(&self) -> u64 { self.replay.front().map_or(self.next, |e| e.0) }
    fn receive(&mut self, value: Value, bytes: usize) -> io::Result<()> {
        let v = Arc::new(value);
        match v["type"].as_str() {
            Some("control_request") => {
                let id = request_id(&v["request_id"])?;
                if self.pending.len() >= MAX_PENDING || self.seen_requests.len() >= 16384 || !self.seen_requests.insert(id.to_owned()) {
                    return Err(invalid("Claude control request overflow or duplicate"));
                }
                self.pending.insert(id.to_owned());
            }
            Some("control_cancel_request") => {
                let id = request_id(&v["request_id"])?;
                self.pending.remove(id);
            }
            Some("control_response") => {
                let id = request_id(&v["response"]["request_id"])?;
                self.outbound.remove(id);
            }
            Some("system") if v["subtype"] == "init" => { self.initialized = true; }
            Some(_) => {}
            None => return Err(invalid("Missing Claude event type")),
        }
        self.replay.push_back((self.next, bytes, v));
        self.next += 1;
        self.bytes += bytes;
        while self.bytes > MAX_REPLAY || self.replay.len() > 4096 {
            if let Some((_, size, _)) = self.replay.pop_front() { self.bytes -= size; }
        }
        Ok(())
    }
    fn admit(&mut self, frame: &Value) -> io::Result<()> {
        if !self.live { return Err(invalid("Claude transport stopped")); }
        match frame["type"].as_str() {
            Some("user") => {
                if frame["message"]["role"] != "user" { return Err(invalid("Invalid Claude user frame")); }
            }
            Some("control_request") => {
                let id = request_id(&frame["request_id"])?;
                if frame["request"]["subtype"].as_str().is_none()
                    || self.outbound.len() >= MAX_PENDING || !self.outbound.insert(id.to_owned()) {
                    return Err(invalid("Invalid or duplicate Claude control request"));
                }
            }
            Some("control_response") => {
                let response = &frame["response"];
                let id = request_id(&response["request_id"])?;
                if !matches!(response["subtype"].as_str(), Some("success" | "error"))
                    || !self.pending.remove(id) {
                    return Err(invalid("Claude approval is absent, cancelled or already answered"));
                }
            }
            _ => return Err(invalid("Unsupported Claude input frame")),
        }
        Ok(())
    }
    fn snapshot(&self, gen: u64, reaped: bool) -> Value {
        json!({"generation":gen,"live":self.live,"nativeInitialized":self.initialized,
            "reaped":reaped,"exitCode":self.exit_code,"reason":self.reason,
            "bufferStartSeq":self.first(),"nextSeq":self.next})
    }
}

fn request_id(value: &Value) -> io::Result<&str> {
    value.as_str().filter(|id| !id.is_empty() && id.len() <= 512)
        .ok_or_else(|| invalid("Invalid Claude request id"))
}

#[derive(Clone)]
struct Instance {
    generation: u64,
    stream: Arc<Mutex<Stream>>,
    writer: Arc<Mutex<Option<ChildStdin>>>,
    stop: watch::Sender<bool>,
    reaped: watch::Receiver<bool>,
}

async fn terminate(child: &mut Child) -> io::Result<std::process::ExitStatus> {
    if let Some(status) = child.try_wait()? { return Ok(status); }
    if let Some(pid) = child.id() {
        // Ask Runtime Core to clean up its owned process tree, not just the CLI.
        unsafe { libc::kill(pid as libc::pid_t, libc::SIGTERM); }
    }
    child.wait().await
}

impl Instance {
    async fn start(core: &FsPath, id: &str, plan: Launch) -> io::Result<Self> {
        let frame = plan.frame(id)?;
        let parent = std::process::id();
        let nonce = format!("{parent:032x}");
        let mut child = Command::new(core)
            .args(["stdio-v1", &nonce, &parent.to_string()])
            .current_dir(&plan.cwd).env_clear()
            .stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::piped())
            .kill_on_drop(true).spawn()?;
        let mut input = child.stdin.take().expect("piped input");
        let mut reader = BufReader::new(child.stdout.take().expect("piped output"));
        let mut errors = child.stderr.take().expect("piped errors");
        let startup = timeout(Duration::from_secs(3), async {
            let expected = format!("AGCLIO/1 {nonce} {parent}\n");
            let mut received = vec![0; expected.len()];
            reader.read_exact(&mut received).await?;
            if received != expected.as_bytes() { return Err(invalid("Runtime handshake mismatch")); }
            input.write_all(&(frame.len() as u32).to_be_bytes()).await?;
            input.write_all(&frame).await?;
            Ok::<(),io::Error>(())
        }).await;
        if !matches!(startup, Ok(Ok(()))) {
            drop(input);
            let _ = terminate(&mut child).await;
            return Err(invalid("Claude Runtime startup failed"));
        }
        // Drain stderr without retaining credentials or private native output.
        let drain = tokio::spawn(async move {
            let mut buf = [0u8; 4096];
            while let Ok(n) = errors.read(&mut buf).await { if n == 0 { break; } }
        });
        let (stop, stopping) = watch::channel(false);
        let (done, reaped) = watch::channel(false);
        let instance = Self { generation:generation(), stream:Arc::new(Mutex::new(Stream::new())),
            writer:Arc::new(Mutex::new(Some(input))), stop, reaped };
        let owner = instance.clone();
        tokio::spawn(async move {
            let mut line = Vec::new();
            let reason = loop {
                line.clear();
                let mut bounded = (&mut reader).take(MAX_FRAME as u64 + 1);
                let result = tokio::select! {
                    _ = crate::wait_for_shutdown(stopping.clone()) => break "stopped",
                    result = bounded.read_until(b'\n', &mut line) => result,
                };
                match result {
                    Ok(0) => break "stdout_closed",
                    Ok(n) if n <= MAX_FRAME && line.last() == Some(&b'\n') => {
                        match serde_json::from_slice::<Value>(&line) {
                            Ok(v) if v.is_object() => {
                                if owner.stream.lock().await.receive(v,n).is_err() { break "invalid_control"; }
                            }
                            _ => break "invalid_stream_json",
                        }
                    }
                    Ok(_) => break "frame_limit_or_truncated",
                    Err(_) => break "stream_read_failed",
                }
            };
            {
                let mut s = owner.stream.lock().await;
                s.live = false;
                s.pending.clear();
                s.outbound.clear();
                s.reason = Some(reason);
            }
            owner.stop.send_replace(true);
            // Closing the output pipe is followed by explicit Runtime Core cleanup.
            drop(reader);
            let result = terminate(&mut child).await;
            drain.abort();
            owner.writer.lock().await.take();
            if let Ok(status) = result {
                owner.stream.lock().await.exit_code = status.code();
                done.send_replace(true);
            }
        });
        Ok(instance)
    }

    async fn send(&self, frame: Value) -> io::Result<()> {
        let mut bytes = serde_json::to_vec(&frame)?;
        bytes.push(b'\n');
        if bytes.len() > MAX_FRAME { return Err(invalid("Claude input frame too large")); }
        // Serialize admission and pipe writes; do not hold Stream while writing.
        let mut writer = timeout(Duration::from_secs(10), self.writer.lock()).await
            .map_err(|_| invalid("Claude writer busy"))?;
        if *self.stop.borrow() { return Err(invalid("Claude transport stopping")); }
        let pipe = writer.as_mut().ok_or_else(|| invalid("Claude input closed"))?;
        self.stream.lock().await.admit(&frame)?;
        match timeout(Duration::from_secs(10), pipe.write_all(&bytes)).await {
            Ok(Ok(())) => Ok(()),
            _ => {
                // An incomplete write has unknown outcome. Never retry a prompt or approval.
                self.stop.send_replace(true);
                Err(invalid("Claude write outcome unknown; generation stopping"))
            }
        }
    }

    async fn stop(&self) -> io::Result<()> {
        self.stop.send_replace(true);
        let mut reaped = self.reaped.clone();
        timeout(Duration::from_secs(5), reaped.wait_for(|v| *v)).await
            .map_err(|_| invalid("Claude process cleanup not confirmed"))?
            .map_err(|_| invalid("Claude supervisor lost"))?;
        Ok(())
    }
}

#[derive(Clone)]
struct Host {
    core: Arc<PathBuf>,
    sessions: Arc<Mutex<BTreeMap<String, Instance>>>,
    shutdown: watch::Receiver<bool>,
}

#[derive(Deserialize)]
struct SendFrame { generation:u64, frame:Value }
#[derive(Deserialize)]
struct Cursor { generation:u64, since:u64 }
#[derive(Deserialize)]
struct Generation { generation:u64 }

fn response(status: StatusCode, value: Value) -> Response {
    (status, [(header::CACHE_CONTROL,"no-store")], Json(value)).into_response()
}
fn fail(status: StatusCode, message: &str) -> Response {
    response(status,json!({"success":false,"error":message}))
}
impl Host {
    async fn instance(&self, id: &str, gen: u64) -> Option<Instance> {
        self.sessions.lock().await.get(id).filter(|i| i.generation == gen).cloned()
    }
    async fn bind(&self, id: String, plan: Launch) -> io::Result<Value> {
        let mut sessions = self.sessions.lock().await;
        if *self.shutdown.borrow() { return Err(invalid("Bridge stopping")); }
        if let Some(old) = sessions.get(&id) {
            if !*old.reaped.borrow() { return Err(invalid("Previous Claude generation not reaped")); }
        } else if sessions.len() >= MAX_SESSIONS {
            return Err(invalid("Claude preview session capacity reached"));
        }
        let instance = Instance::start(&self.core,&id,plan).await?;
        let snapshot = instance.stream.lock().await.snapshot(instance.generation,*instance.reaped.borrow());
        sessions.insert(id,instance);
        Ok(snapshot)
    }
}

async fn bind(State(host): State<Host>, Path(id): Path<String>, Json(plan): Json<Launch>) -> Response {
    // Do not cancel a process launch when the HTTP client disconnects.
    match tokio::spawn(async move { host.bind(id,plan).await }).await {
        Ok(Ok(state)) => response(StatusCode::OK,state),
        _ => fail(StatusCode::CONFLICT,"Claude bind failed; check session, runtime or prior cleanup"),
    }
}
async fn send(State(host): State<Host>, Path(id): Path<String>, Json(req): Json<SendFrame>) -> Response {
    let Some(instance) = host.instance(&id,req.generation).await else {
        return fail(StatusCode::CONFLICT,"Claude generation changed");
    };
    match tokio::spawn(async move { instance.send(req.frame).await }).await {
        Ok(Ok(())) => response(StatusCode::OK,json!({"success":true,"written":true})),
        Ok(Err(error)) => fail(StatusCode::CONFLICT,&error.to_string()),
        Err(_) => fail(StatusCode::CONFLICT,"Claude write outcome unknown"),
    }
}
async fn events(State(host): State<Host>, Path(id): Path<String>, Query(req): Query<Cursor>) -> Response {
    let Some(instance) = host.instance(&id,req.generation).await else {
        return fail(StatusCode::CONFLICT,"Claude generation changed");
    };
    let s = instance.stream.lock().await;
    let snapshot = s.snapshot(instance.generation,*instance.reaped.borrow());
    if req.since < s.first() || req.since > s.next {
        return response(StatusCode::CONFLICT,json!({"success":false,"replayGap":true,"state":snapshot}));
    }
    let mut bytes = 0;
    let mut next = req.since;
    let mut frames = Vec::new();
    for (seq,size,v) in s.replay.iter().filter(|e| e.0 >= req.since) {
        if !frames.is_empty() && (bytes + size > 4 * 1024 * 1024 || frames.len() >= 128) { break; }
        frames.push(json!({"seq":seq,"line":v.as_ref()}));
        bytes += size;
        next = seq + 1;
    }
    response(StatusCode::OK,json!({"success":true,"state":snapshot,"events":frames,"cursor":next}))
}
async fn stop(State(host): State<Host>, Path(id): Path<String>, Json(req): Json<Generation>) -> Response {
    let Some(instance) = host.instance(&id,req.generation).await else {
        return fail(StatusCode::CONFLICT,"Claude generation changed");
    };
    match instance.stop().await {
        Ok(()) => response(StatusCode::OK,json!({"success":true,"reaped":true})),
        Err(_) => fail(StatusCode::CONFLICT,"Claude cleanup not confirmed"),
    }
}
async fn forget(State(host): State<Host>, Path(id): Path<String>, Json(req): Json<Generation>) -> Response {
    let mut sessions = host.sessions.lock().await;
    if !sessions.get(&id).is_some_and(|i| i.generation == req.generation && *i.reaped.borrow()) {
        return fail(StatusCode::CONFLICT,"Claude generation not reaped");
    }
    sessions.remove(&id);
    response(StatusCode::OK,json!({"success":true}))
}

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(
    core: PathBuf, shutdown: watch::Receiver<bool>,
) -> io::Result<Router<S>> {
    if !core.is_absolute() || !core.is_file() { return Err(invalid("Invalid Runtime Core")); }
    let host = Host { core:Arc::new(core), sessions:Arc::new(Mutex::new(BTreeMap::new())), shutdown };
    let owner = host.clone();
    tokio::spawn(async move {
        crate::wait_for_shutdown(owner.shutdown.clone()).await;
        let sessions = owner.sessions.lock().await;
        for instance in sessions.values() { instance.stop.send_replace(true); }
    });
    Ok(Router::new()
        .route("/api/local/claude/{id}/bind",post(bind))
        .route("/api/local/claude/{id}/send",post(send))
        .route("/api/local/claude/{id}/events",get(events))
        .route("/api/local/claude/{id}/stop",post(stop))
        .route("/api/local/claude/{id}/forget",post(forget))
        .layer(DefaultBodyLimit::max(MAX_FRAME+256*1024))
        .with_state(host))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn approval_cannot_be_answered_twice_or_after_cancel() {
        let mut s = Stream::new();
        let req = json!({"type":"control_request","request_id":"a","request":{"subtype":"can_use_tool"}});
        let answer = json!({"type":"control_response","response":{"request_id":"a","subtype":"success","response":{"behavior":"deny"}}});
        assert!(s.admit(&answer).is_err());
        s.receive(req.clone(),100).unwrap();
        s.admit(&answer).unwrap();
        assert!(s.admit(&answer).is_err());
        assert!(s.receive(req,100).is_err());
        s.receive(json!({"type":"control_request","request_id":"b","request":{"subtype":"can_use_tool"}}),100).unwrap();
        s.receive(json!({"type":"control_cancel_request","request_id":"b"}),100).unwrap();
        let cancelled = json!({"type":"control_response","response":{"request_id":"b","subtype":"success"}});
        assert!(s.admit(&cancelled).is_err());
    }
    #[test]
    fn replay_window_does_not_reset_cursor() {
        let mut s=Stream::new();
        for _ in 0..3 { s.receive(json!({"type":"result"}),MAX_FRAME).unwrap(); }
        assert_eq!(s.first(),1);
        assert_eq!(s.next,3);
    }
}
