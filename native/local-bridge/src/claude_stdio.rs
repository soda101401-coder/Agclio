//! Staged Claude Code stream-json transport in the existing authenticated host.
//! Runtime Core owns each process tree. The CLI owns tools, permissions and transcripts.
#[path = "claude_control.rs"]
mod control;
#[path = "claude_runtime_stop.rs"]
mod runtime_stop;
#[path = "claude_history.rs"]
pub(crate) mod native_history;
#[path = "claude_feedback.rs"]
mod feedback;
#[path = "claude_usage_owner.rs"]
mod usage_owner;
#[path = "claude_storage.rs"]
mod native_storage;
#[path = "claude_socket_frame.rs"]
mod socket_frame;
#[path = "claude_stdio_phone.rs"]
mod phone;
use socket_frame::SocketFrame;
#[path = "claude_remote.rs"]
mod remote;
pub(crate) use control::{Plan as ControlPlan, supervised_status_payload};
pub(crate) use native_history as history;
pub(crate) use remote::{
    routes_with_handle as remote_routes_with_handle, RemoteHandle,
};
use crate::runtime_stdio::{launch_runtime, reset_protocol_read_buffer, terminate};
use axum::{
    extract::{ws::{Message, WebSocket, WebSocketUpgrade}, DefaultBodyLimit, Path, Query, State},
    http::{header, StatusCode},
    response::{IntoResponse, Response},
    routing::{get, post},
    Json, Router,
};
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::{BTreeMap, BTreeSet, VecDeque},
    io,
    path::{Path as FsPath, PathBuf},
    sync::{Arc, atomic::{AtomicBool, AtomicU64, Ordering}},
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt},
    process::ChildStdin,
    sync::{watch, Mutex},
    time::timeout,
};

const MAX_FRAME: usize = 64 * 1024 * 1024;
const ANDROID_MAX_FRAME: usize = 16 * 1024 * 1024;
const REPLAY_BUDGET: usize = 32 * 1024 * 1024;
const ANDROID_REPLAY_BUDGET: usize = 4 * 1024 * 1024;
const STDIN_WRITE_TIMEOUT: Duration = Duration::from_secs(30);
const WS_SEND_TIMEOUT: Duration = Duration::from_secs(30);
#[cfg(target_os = "android")]
const WS_PING_INTERVAL: Duration = Duration::from_secs(90);
#[cfg(not(target_os = "android"))]
const WS_PING_INTERVAL: Duration = Duration::from_secs(25);
const STOP_REAP_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_SESSIONS: usize = 8;
const ANDROID_MAX_SESSIONS: usize = 4;

#[inline]
fn max_frame() -> usize {
    if crate::bootstrap::android().is_some() { ANDROID_MAX_FRAME } else { MAX_FRAME }
}

#[inline]
fn replay_budget() -> usize {
    if crate::bootstrap::android().is_some() { ANDROID_REPLAY_BUDGET } else { REPLAY_BUDGET }
}

#[inline]
fn max_sessions() -> usize {
    if crate::bootstrap::android().is_some() { ANDROID_MAX_SESSIONS } else { MAX_SESSIONS }
}
const MAX_PENDING: usize = 256;
const MAX_PROMPTS: usize = 16384;
static NEXT: AtomicU64 = AtomicU64::new(0);

fn generation() -> u64 {
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default()
        .as_micros().min((i64::MAX - 1) as u128) as u64;
    let previous = NEXT.try_update(Ordering::Relaxed, Ordering::Relaxed,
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
    fork_from: Option<String>,
    resume_session_at: Option<String>,
    model: Option<String>,
    #[serde(alias="permissionMode")]
    permission_mode: Option<String>,
    effort: Option<String>,
    thinking: Option<String>,
    // Host mapping of the native project transcript directory, never inferred from guest cwd.
    transcript_dir: Option<PathBuf>,
    attachments: Option<feedback::AttachmentMapping>,
    #[serde(default)] shared_dirs: Vec<PathBuf>,
    execution_id: Option<String>,
    host_execution_id: Option<String>,
    provider_config: Option<native_storage::ProviderMapping>,
    #[serde(default)] mcp_config: Option<Value>,
    #[serde(default)] system_prompt: Option<String>,
    #[serde(default)] disallowed_tools: Vec<String>,
    #[serde(default)] disable_slash_commands: bool,
    #[serde(default)] setting_sources: Option<String>,
}

impl Launch {
    fn android_local(&self) -> bool {
        (self.execution_id.is_some() || self.host_execution_id.is_some())
            && !self.env.get("AGCLIO_LOCAL_CLI_SANDBOX").is_some_and(|v| v == "1")
    }

    fn frame(&self, id: &str, settings:Option<&str>) -> io::Result<Vec<u8>> {
        if !valid_session(id) || !self.cwd.is_absolute()
            || !self.argv_prefix.first().is_some_and(|p| FsPath::new(p).is_absolute())
            || self.argv_prefix.iter().any(|p| p.contains('\0'))
            || self.env.iter().any(|(k,v)| k.is_empty() || k.contains('=') || k.contains('\0') || v.contains('\0')) {
            return Err(invalid("Invalid Claude launch plan"));
        }
        let mut argv = self.argv_prefix.clone();
        let sources = match self.setting_sources.as_deref() {
            None => "user,project,local",
            Some("user") => "user",
            Some("user,project,local") => "user,project,local",
            Some(_) => return Err(invalid("Unsupported Claude setting_sources")),
        };
        argv.extend(["-p", "--input-format", "stream-json", "--output-format", "stream-json",
            "--verbose", "--permission-prompt-tool", "stdio", "--include-partial-messages",
            "--replay-user-messages", "--thinking-display", "summarized"]
            .into_iter().map(str::to_owned));
        argv.push(format!("--setting-sources={sources}"));
        if self.disable_slash_commands {
            argv.push("--disable-slash-commands".into());
        }
        for tool in &self.disallowed_tools {
            if tool.is_empty() || tool.len() > 128 || tool.contains('\0') {
                return Err(invalid("Invalid Claude disallowed tool"));
            }
            argv.extend(["--disallowedTools".into(), tool.clone()]);
        }
        if let Some(sp) = self.system_prompt.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            if sp.len() > 32768 || sp.contains('\0') {
                return Err(invalid("Invalid Claude system prompt"));
            }
            argv.extend(["--system-prompt".into(), sp.to_owned()]);
        }
        if let Some(source)=&self.fork_from {
            if self.resume || !valid_session(source) || source.eq_ignore_ascii_case(id) {
                return Err(invalid("Invalid Claude fork source"));
            }
            argv.extend(["--resume".into(),source.clone(),"--fork-session".into(),"--session-id".into(),id.into()]);
        } else {
            argv.push(if self.resume { "--resume" } else { "--session-id" }.into());
            argv.push(id.into());
        }
        if let Some(at)=&self.resume_session_at {
            if !(self.resume || self.fork_from.is_some()) || !valid_session(at) {
                return Err(invalid("Invalid Claude resume checkpoint"));
            }
            argv.extend(["--resume-session-at".into(),at.clone()]);
        }
        if let Some(mapping)=&self.attachments {
            argv.extend(["--add-dir".into(),mapping.guest_path(id)?]);
        }
        if self.shared_dirs.len()>8{return Err(invalid("Too many Claude shared directories"));}
        for dir in &self.shared_dirs {
            if !dir.is_absolute()||dir.components().any(|c|matches!(c,std::path::Component::ParentDir))|| (self.execution_id.is_none()&&!dir.is_dir()){return Err(invalid("Invalid Claude shared directory mapping"));}
            argv.extend(["--add-dir".into(),dir.to_str().ok_or_else(||invalid("Invalid Claude shared directory"))?.to_owned()]);
        }
        if let Some(settings)=settings {
            argv.extend(["--settings".into(),settings.into()]);
        } else if self.android_local() {
            argv.extend(["--settings".into(),r#"{"sandbox":{"enabled":false}}"#.into()]);
        }
        if let Some(model) = &self.model {
            if model.is_empty() || model.starts_with('-') || model.contains('\0') {
                return Err(invalid("Invalid Claude model"));
            }
            argv.extend(["--model".into(), model.clone()]);
        }
        if let Some(mode) = &self.permission_mode {
            let mode = crate::permissions::claude::native_mode(mode)
                .ok_or_else(|| invalid("Unsupported Claude permission mode"))?;
            argv.extend(["--permission-mode".into(), mode.to_owned()]);
        }
        if let Some(thinking)=self.thinking.as_deref() {
            match thinking {
                "off"=>argv.extend(["--thinking".into(),"disabled".into()]),
                "on"=>{},
                _=>return Err(invalid("Invalid Claude thinking setting")),
            }
        }
        if let Some(effort) = &self.effort {
            if effort.is_empty() || effort.starts_with('-') || effort.contains('\0') {
                return Err(invalid("Invalid Claude effort"));
            }
            argv.extend(["--effort".into(), effort.clone()]);
        }
        if let Some(mcp_config) = self.mcp_config.as_ref().filter(|v| !v.is_null()) {
            let serialized = serde_json::to_string(mcp_config)?;
            if serialized.contains('\0') {
                return Err(invalid("Invalid Claude MCP config"));
            }
            argv.extend(["--mcp-config".into(), serialized]);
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
    seen_outbound: BTreeSet<String>,
    feedback: feedback::Feedback,
    initialized: bool,
    session_id: Option<String>,
    open_prompts: VecDeque<String>,
    seen_prompts: BTreeSet<String>,
    anonymous: usize,
    saw_lifecycle: bool,
    result_prompt: Option<String>,
    ambiguous_result_prompt: bool,
    exit_code: Option<i32>,
    reason: Option<&'static str>,
    last_activity: std::time::Instant,
    usage: usage_owner::Meter,
    phone_activity: phone::Activity,
}

impl Stream {
    fn new() -> Self {
        Self { live:true, next:0, bytes:0, replay:VecDeque::new(),
            pending:BTreeSet::new(), seen_requests:BTreeSet::new(), outbound:BTreeSet::new(), seen_outbound:BTreeSet::new(), feedback:feedback::Feedback::default(), initialized:false, session_id:None, open_prompts:VecDeque::new(),
            seen_prompts:BTreeSet::new(), anonymous:0, saw_lifecycle:false, result_prompt:None, ambiguous_result_prompt:false,
            exit_code:None, reason:None, last_activity:std::time::Instant::now(), usage:usage_owner::Meter::default(), phone_activity: Default::default() }
    }
    fn first(&self) -> u64 { self.replay.front().map_or(self.next, |e| e.0) }
    fn receive(&mut self, mut value: Value, bytes: usize) -> io::Result<Option<usage_owner::Accepted>> {
        self.last_activity = std::time::Instant::now();
        // Only this trusted native stream may correlate terminal events with a prompt it admitted.
        if let Some(obj)=value.as_object_mut(){obj.remove("_agclioTeamReceipt");}
        let kind=value["type"].as_str();
        let lifecycle=kind==Some("command_lifecycle") || (kind==Some("system") && value["subtype"]=="command_lifecycle");
        let mut receipt=None;
        // An explicit native result list is complete. A stale/foreign result
        // must not consume the current prompt or advance the legacy FIFO.
        let result_candidate = if self.saw_lifecycle { self.result_prompt.as_deref() } else { self.open_prompts.front().map(String::as_str) };
        let explicit_result_match = (kind == Some("result")).then(|| {
            if let Some(ids) = value["user_message_uuids"].as_array().filter(|ids| !ids.is_empty()) {
                Some(result_candidate.is_some_and(|candidate| ids.iter().any(|id| id.as_str() == Some(candidate))))
            } else {
                value["user_message_uuid"].as_str().filter(|id| !id.is_empty()).map(|id| result_candidate == Some(id))
            }
        }).flatten();
        if lifecycle {
            if let Some(id)=value["command_uuid"].as_str().filter(|id|self.open_prompts.iter().any(|open|open==*id)) {
                match value["state"].as_str(){
                    Some("started")=>{
                        if self.result_prompt.as_deref().is_some_and(|old|old!=id){self.ambiguous_result_prompt=true;}
                        self.result_prompt=Some(id.to_owned());
                    },
                    Some("cancelled")=>{
                        self.usage.fence();
                        receipt=Some(json!({"turnId":id,"status":"CANCELLED"}));
                        if self.result_prompt.as_deref()==Some(id){self.result_prompt=None;self.ambiguous_result_prompt=false;}
                    },
                    _=>{}
                }
            }
        }else if kind==Some("result") && self.anonymous==0 && explicit_result_match != Some(false) {
            let prompt=if self.saw_lifecycle {
                let id=self.result_prompt.take();
                let ambiguous=std::mem::replace(&mut self.ambiguous_result_prompt,false);
                // Native identity resolves ambiguity only for the selected
                // admitted prompt. It never invents receipts for other UUIDs.
                id.filter(|_| !ambiguous || explicit_result_match == Some(true))
            } else {self.open_prompts.front().cloned()};
            let terminal=if value["is_error"].as_bool()==Some(true)||value["subtype"].as_str().is_some_and(|s|s.starts_with("error")){Some("FAILED")}else if value["is_error"].as_bool()==Some(false)||value["subtype"]=="success"{Some("COMPLETED")}else{None};
            if let (Some(id),Some(status))=(prompt,terminal){let summary=value["result"].as_str().map(|s|s.chars().take(4000).collect::<String>());receipt=Some(json!({"turnId":id,"status":status,"summary":summary}));}
        }
        if kind==Some("assistant"){self.usage.observe_assistant_model(&value);}
        let usage=self.usage.result(&value,receipt.as_ref().and_then(|r|r["turnId"].as_str()));
        if let Some(receipt)=receipt{value["_agclioTeamReceipt"]=receipt;}
        let v = Arc::new(value);
        match v["type"].as_str() {
            Some("control_request") => {
                let id = request_id(&v["request_id"])?;
                if self.pending.len() >= MAX_PENDING || self.seen_requests.len() >= 16384 || !self.seen_requests.insert(id.to_owned()) {
                    return Err(invalid("Claude control request overflow or duplicate"));
                }
                self.feedback.pending_insert(id,&v)?;
                self.pending.insert(id.to_owned());
            }
            Some("control_cancel_request") => {
                let id = request_id(&v["request_id"])?;
                self.pending.remove(id);
                self.feedback.pending_remove(id);
            }
            Some("control_response") => {
                let id = request_id(&v["response"]["request_id"])?;
                self.outbound.remove(id);
            }
            Some("system") if v["subtype"] == "init" => {
                if let Some(expected) = &self.session_id {
                    if v["session_id"].as_str() != Some(expected.as_str()) {
                        return Err(invalid("Claude native session identity mismatch"));
                    }
                }
                self.initialized = true;
            }
            Some("command_lifecycle") => self.lifecycle(&v),
            Some("system") if v["subtype"] == "command_lifecycle" => self.lifecycle(&v),
            Some("result") => {
                if explicit_result_match != Some(false) {
                    if self.anonymous > 0 {
                        if explicit_result_match.is_none() { self.anonymous -= 1; }
                    } else if !self.saw_lifecycle { self.open_prompts.pop_front(); }
                }
            }
            Some(_) => {}
            None => return Err(invalid("Missing Claude event type")),
        }
        self.refresh_phone_activity(&v);
        self.replay.push_back((self.next, bytes, v));
        self.next += 1;
        self.bytes += bytes;
        // Keep the latest pair even when large; each frame is bounded by MAX_FRAME.
        let budget = replay_budget();
        while self.replay.len() > 4096 || (self.bytes > budget && self.replay.len() > 2) {
            if let Some((_, size, _)) = self.replay.pop_front() { self.bytes -= size; }
        }
        Ok(usage)
    }
    fn lifecycle(&mut self, value: &Value) {
        self.saw_lifecycle = true;
        if matches!(value["state"].as_str(), Some("completed" | "cancelled")) {
            if let Some(id) = value["command_uuid"].as_str() {
                self.open_prompts.retain(|p| p != id);
            }
        }
    }
    fn pending_turns(&self) -> usize { self.open_prompts.len() + self.anonymous }
    fn bridge_state(&self, history_offset:u64) -> Value {
        json!({"live":self.live,"busy":self.pending_turns()>0,
            "pending_turns":self.pending_turns(),"buffer_start_seq":self.first(),
            "next_seq":self.next,"history_offset":history_offset})
    }
    fn admit(&mut self, frame: &Value) -> io::Result<()> {
        if !self.live { return Err(invalid("Claude transport stopped")); }
        self.last_activity = std::time::Instant::now();
        match frame["type"].as_str() {
            Some("user") => {
                if frame["message"]["role"] != "user" || self.pending_turns() >= MAX_PENDING {
                    return Err(invalid("Invalid Claude user frame or queue full"));
                }
                if let Some(id) = frame["uuid"].as_str().filter(|id| !id.is_empty()) {
                    if id.len()>512 || self.seen_prompts.len()>=MAX_PROMPTS
                        || !self.seen_prompts.insert(id.to_owned()) {
                        return Err(invalid("Duplicate Claude prompt or prompt ID limit"));
                    }
                    self.open_prompts.push_back(id.to_owned());
                } else { self.anonymous += 1; }
            }
            Some("control_request") => {
                let id = request_id(&frame["request_id"])?;
                frame["request"]["subtype"].as_str().filter(|s|!s.is_empty()&&s.len()<=128)
                    .ok_or_else(||invalid("Invalid Claude control subtype"))?;
                if self.outbound.len()>=MAX_PENDING || self.seen_outbound.len()>=16384
                    || !self.seen_outbound.insert(id.to_owned()) {
                    return Err(invalid("Invalid or duplicate Claude control request"));
                }
                self.outbound.insert(id.to_owned());
            }
            Some("control_response") => {
                let response = &frame["response"];
                let id = request_id(&response["request_id"])?;
                if !matches!(response["subtype"].as_str(), Some("success" | "error"))
                    || !self.pending.remove(id) {
                    return Err(invalid("Claude approval is absent, cancelled or already answered"));
                }
                self.feedback.pending_remove(id);
            }
            _ => return Err(invalid("Unsupported Claude input frame")),
        }
        self.usage.admit(frame,self.initialized);
        Ok(())
    }
    fn snapshot(&self, generation: u64, reaped: bool) -> Value {
        json!({"generation":generation,"live":self.live,"nativeInitialized":self.initialized,
            "reaped":reaped,"exitCode":self.exit_code,"reason":self.reason,
            "busy":self.pending_turns()>0,"pendingTurns":self.pending_turns(),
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
    runtime_id: Option<String>,
    stream: Arc<Mutex<Stream>>,
    projector: crate::session_runtime::native_projection::NativeProjectionQueue<Arc<Value>>,
    writer: Arc<Mutex<Option<ChildStdin>>>,
    stop: watch::Sender<bool>,
    reaped: watch::Receiver<bool>,
    changed: watch::Sender<u64>,
    history: Option<Transcript>,
    phone: Arc<phone::State>,
}


fn execution_record(id:&str)->io::Result<PathBuf>{
    runtime_record(id,true)
}
fn runtime_record(id:&str,guest:bool)->io::Result<PathBuf>{
    use std::os::unix::fs::MetadataExt;
    if id.len()!=32||!id.bytes().all(|b|b.is_ascii_digit()||(b'a'..=b'f').contains(&b)){
        return Err(invalid("Invalid Claude Runtime record identity"));
    }
    let leases=crate::bootstrap::persistence_lease_root().ok_or_else(||invalid("Linux lease root unavailable"))?;
    let app=leases.parent().and_then(FsPath::parent).ok_or_else(||invalid("Invalid Linux lease root"))?;
    let path=app.join("files/runtime-stdio").join(id);
    let meta=std::fs::symlink_metadata(&path)?;
    if !meta.is_dir()||meta.uid()!=unsafe{libc::geteuid()}||meta.mode()&0o077!=0||path.canonicalize()?!=path{
        return Err(invalid("Invalid Claude Runtime record"));
    }
    let marker=path.join("environment-use");
    // Existing host records may be unbound; newly owned Termux records use
    // the same Runtime Core marker as guests without changing guest semantics.
    if !guest && !marker.try_exists()? {
        if std::fs::read_dir(&path)?.next().is_some(){return Err(invalid("Claude host Runtime record not fresh"));}
        return Ok(path);
    }
    if !std::fs::symlink_metadata(&marker)?.is_file()||std::fs::read_dir(&path)?.any(|e|e.map_or(true,|e|e.file_name()!="environment-use")){
        return Err(invalid("Claude Runtime record not fresh or lease not armed"));
    }
    let lock=PathBuf::from(std::fs::read_to_string(marker)?);
    if lock.file_name().and_then(|v|v.to_str())!=Some("use.lock")||lock.parent().and_then(FsPath::parent)!=Some(leases.as_path())||
        lock.canonicalize()?!=lock||!lock.is_file(){return Err(invalid("Invalid Claude environment lock mapping"));}
    if !guest && lock.parent().and_then(FsPath::file_name).and_then(|v|v.to_str())!=Some("termux"){
        return Err(invalid("Invalid Claude Termux environment lock"));
    }
    Ok(path)
}
// Only callers with an already validated Runtime record may use this.
fn record_runtime_id(record: Option<&FsPath>) -> Option<String> {
    record.and_then(|r| std::fs::read_to_string(r.join("environment-use")).ok())
        .and_then(|lock| FsPath::new(&lock).parent()?.file_name()?.to_str().map(str::to_owned))
        .map(|name| if name == "termux" { "app:termux".to_owned() } else { format!("app:linux:{name}") })
}
impl Instance {
    fn storage_profile(&self) -> Option<&str> {
        let config = self.history.as_ref()?.dir.parent()?.parent()?;
        let relative = config.strip_prefix(crate::bootstrap::android()?.files_dir.join("agent-data/profiles")).ok()?;
        let profile = relative.parent()?.to_str()?;
        (relative.file_name()?.to_str()? == "claude" && crate::session_runtime::types::valid_profile(profile)).then_some(profile)
    }
    async fn start(core: &FsPath, id: &str, mut plan: Launch) -> Result<Self, (io::Error, bool)> {
        if plan.execution_id.is_some()&&plan.host_execution_id.is_some(){return Err((invalid("Conflicting Claude execution records"), false));}
        let record=if let Some(id)=plan.host_execution_id.as_deref(){Some(runtime_record(id,false).map_err(|e|(e,false))?)}else{plan.execution_id.as_deref().map(execution_record).transpose().map_err(|e|(e,false))?};
        if record.is_some() && plan.permission_mode.is_none() {
            if let Some(dir) = plan.provider_config.as_ref().map(|mapping| mapping.host_config_path().to_owned()) {
                let default_mode = tokio::task::spawn_blocking(move || control::default_permission_mode(&dir)).await
                    .map_err(|_| (invalid("Claude settings read stopped"), false))?.map_err(|e|(e,false))?;
                plan.permission_mode = Some(default_mode);
            }
        }
        let official_config=if !plan.model.as_deref().is_some_and(|m|m.starts_with('@')) {plan.provider_config.as_ref().map(|p|p.host_config_path().to_owned())}else{None};
        let overlay=if let Some(model)=plan.model.as_deref().filter(|m|m.starts_with('@')) {
            let mapping=plan.provider_config.as_ref().ok_or_else(||(invalid("Claude custom provider mapping missing"), false))?;
            let (raw,overlay,env)=mapping.prepare(model,id,plan.android_local()).map_err(|e|(e,false))?;
            plan.model=Some(raw);
            if plan.execution_id.is_none(){plan.env.extend(env);}
            Some(overlay)
        } else {None};
        let pending=native_history::pending_launch(&mut plan,id).map_err(|e|(e,false))?;
        let frame = plan.frame(id,overlay.as_ref().map(|v|v.guest.as_str())).map_err(|e|(e,false))?;
        if plan.fork_from.is_some() || plan.resume_session_at.is_some() {
            native_history::validate_resume(&plan,id).map_err(|e|(e,false))?;
        }
        if let Some((marker,at))=&pending {
            if at.is_empty(){native_history::backup_first_prompt(&plan,id,marker).map_err(|e|(e,false))?;}
        }
        let mut history = plan.transcript_dir.as_deref().map(|dir| Transcript::bind(dir,id,plan.resume)).transpose().map_err(|e|(e,false))?;
        if let (Some(h),Some((marker,at)))=(&mut history,pending){h.cut=Some(at);h.rewind_marker=Some(marker);}
        // Runtime record has already been validated by runtime_record; only its
        // actual environment-use lease, not HTTP route intent, identifies the owner.
        let runtime_id = record_runtime_id(record.as_deref());
        // Privacy and storage ownership are scoped to this actual launch, never
        // to the currently selected UI profile or its model.
        let meter=(||{
            let android=crate::bootstrap::android()?;
            usage_owner::Binding::prove(&android.files_dir,crate::bootstrap::usage_statistics_no_backup()?,
                plan.provider_config.as_ref()?.host_config_path(),plan.env.get("CLAUDE_CONFIG_DIR")?,
                plan.transcript_dir.as_deref()?,runtime_id.as_deref()?,id)
        })();
        let mut instance=Self::spawn(core, plan.cwd, frame, Some(id.to_owned()), history,overlay,record.as_deref(),meter).await.map_err(|e|(e,false))?;
        instance.runtime_id = runtime_id;
        instance.phone.set_launch_mcp(plan.mcp_config.as_ref(), &plan.disallowed_tools);
        if let Some(config)=official_config {
            if let Err(error)=native_storage::set_session_model(&config,id,"") {
                let cleanup_uncertain = instance.stop().await.is_err();
                return Err((error, cleanup_uncertain));
            }
        }
        Ok(instance)
    }

    async fn spawn(core:&FsPath, cwd:PathBuf, frame:Vec<u8>, session_id:Option<String>, history:Option<Transcript>, overlay:Option<native_storage::ProviderOverlay>, record:Option<&FsPath>, usage:Option<usage_owner::Binding>) -> io::Result<Self> {
        let (mut child,input,mut reader,mut errors)=launch_runtime(core,&cwd,&frame,record).await?;
        let stderr_tail = Arc::new(Mutex::new(Vec::<u8>::new()));
        let drain_tail = stderr_tail.clone();
        let drain = tokio::spawn(async move {
            let mut buf = [0u8; 4096];
            while let Ok(n) = errors.read(&mut buf).await {
                if n == 0 { break; }
                let mut tail = drain_tail.lock().await;
                tail.extend_from_slice(&buf[..n]);
                let excess = tail.len().saturating_sub(4096);
                if excess > 0 { drop(tail.drain(..excess)); }
            }
        });
        let (stop, stopping) = watch::channel(false);
        let (done, reaped) = watch::channel(false);
        let (changed, _) = watch::channel(0);
        let mut stream = Stream::new();
        stream.session_id = session_id;
        let generation=generation();
        stream.usage=usage_owner::Meter::new(usage,generation);
        let instance = Self { generation, stream:Arc::new(Mutex::new(stream)),
            projector:Default::default(),
            writer:Arc::new(Mutex::new(Some(input))), stop, reaped, changed, history, runtime_id:None, phone: Arc::new(phone::State::default()) };
        let owner = instance.clone();
        let (usage_tx, mut usage_rx) = tokio::sync::mpsc::unbounded_channel::<usage_owner::Accepted>();
        let usage_task = tokio::spawn(async move {
            while let Some(usage) = usage_rx.recv().await {
                let _ = tokio::task::spawn_blocking(move || usage.persist()).await;
            }
        });
        tokio::spawn(async move {
            // Own the private provider settings for exactly this process lifetime.
            let _overlay=overlay;
            let mut line = Vec::new();
            let reason = loop {
                reset_protocol_read_buffer(&mut line);
                let limit = max_frame();
                let mut bounded = (&mut reader).take(limit as u64 + 1);
                let result = tokio::select! {
                    _ = crate::wait_for_shutdown(stopping.clone()) => break "stopped",
                    result = bounded.read_until(b'\n', &mut line) => result,
                };
                match result {
                    Ok(n) if n > 0 && n <= limit && line.iter().all(u8::is_ascii_whitespace) => continue,
                    Ok(0) => break "stdout_closed",
                    Ok(n) if n <= limit && line.last() == Some(&b'\n') => {
                        match serde_json::from_slice::<Value>(&line) {
                            Ok(v) if v.is_object() => {
                                if owner.intercept_phone_control(&v).await { continue; }
                                let (received, sender, frame) = {
                                    let mut stream=owner.stream.lock().await;
                                    let result=stream.receive(v,n);
                                    let sender=owner.projector.sender();
                                    let frame=result.as_ref().ok().and_then(|_|stream.replay.back()).map(|(_,_,v)|v.clone());
                                    (result,sender,frame)
                                };
                                let usage = match received {
                                    Ok(usage)=>usage,
                                    Err(_)=>break "invalid_control_or_session",
                                };
                                owner.notify();
                                if let Some(frame)=frame {
                                    crate::session_runtime::native_projection::NativeProjectionQueue::send(sender,frame).await;
                                }
                                if let Some(usage) = usage {
                                    // Persist usage in FIFO order off the live stdout reader loop;
                                    // `usage_task` is drained before `done` signals reap/rebind.
                                    let _ = usage_tx.send(usage);
                                }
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
                s.feedback.close();
                s.outbound.clear();
                s.open_prompts.clear();
                s.phone_activity.clear();
                s.usage.fence();
                s.anonymous = 0;
                s.reason = Some(reason);
            }
            owner.notify();
            owner.projector.finish(format!("Claude native protocol ended ({reason})"));
            owner.stop.send_replace(true);
            drop((reader, line));
            let result = terminate(&mut child).await;
            drain.abort();
            if reason != "stopped" {
                let raw_tail = stderr_tail.lock().await;
                if !raw_tail.is_empty() {
                    let redacted = crate::daemon_host::redact_secrets(&String::from_utf8_lossy(&raw_tail));
                    let snippet = redacted.trim();
                    if !snippet.is_empty() {
                        eprintln!("[claude_stdio] exited ({reason}); stderr tail:\n{snippet}");
                    }
                }
            }
            owner.writer.lock().await.take();
            drop(_overlay);
            // Reap/rebind cannot complete ahead of this original
            // generation's accepted native terminal receipt.
            drop(usage_tx);
            let _ = usage_task.await;
            if let Ok(status) = result {
                let mut stream=owner.stream.lock().await;
                stream.exit_code=status.code();
                if status.code().is_some_and(|code|code!=125) { done.send_replace(true); }
                else { stream.reason=Some("cleanup_unconfirmed"); }
            } else {
                owner.stream.lock().await.reason = Some("cleanup_unconfirmed");
            }
            drop(done);
            owner.notify();
        });
        Ok(instance)
    }

    fn notify(&self) { self.changed.send_modify(|n| *n = n.wrapping_add(1)); }
    fn history_offset(&self) -> u64 { self.history.as_ref().map_or(0, |h| h.offset) }

    async fn send(&self, frame: Value) -> io::Result<()> {
        let mut bytes = serde_json::to_vec(&frame)?;
        bytes.push(b'\n');
        if bytes.len() > max_frame() { return Err(invalid("Claude input frame too large")); }
        // Serialize admission and pipe writes; do not hold Stream while writing.
        let mut writer = timeout(STDIN_WRITE_TIMEOUT, self.writer.lock()).await
            .map_err(|_| invalid("Claude writer busy"))?;
        if *self.stop.borrow() { return Err(invalid("Claude transport stopping")); }
        let pipe = writer.as_mut().ok_or_else(|| invalid("Claude input closed"))?;
        {
            let mut stream = self.stream.lock().await;
            stream.admit(&frame)?;
            if frame["type"] == "control_request" && frame["request"]["subtype"] == "interrupt" {
                stream.interrupt_phone_activity();
            }
        }
        self.notify();
        match timeout(STDIN_WRITE_TIMEOUT, pipe.write_all(&bytes)).await {
            Ok(Ok(())) => {
                if frame["type"]=="user" {
                    self.stream.lock().await.phone_written(&frame);
                    if let Some(path)=self.history.as_ref().and_then(|h|h.rewind_marker.as_ref()) {
                        match std::fs::remove_file(path) {
                            Ok(())=>{},Err(e) if e.kind()==io::ErrorKind::NotFound=>{},Err(_)=>{
                                self.stop.send_replace(true);
                                return Err(invalid("Claude prompt written but rewind marker cleanup failed; do not retry automatically"));
                            }
                        }
                    }
                }
                Ok(())
            },
            _ => {
                // An incomplete write has unknown outcome. Never retry a prompt or approval.
                self.stop.send_replace(true);
                Err(invalid("Claude write outcome unknown; generation stopping"))
            }
        }
    }

    // Existing frontend's bridge_config model reference is metadata only.
    // The real model change is the preceding native set_model control.
    fn remember_model(&self,frame:&Value)->io::Result<()> {
        if frame.as_object().is_none_or(|o|o.keys().any(|k|k!="type"&&k!="model")){
            return Err(invalid("Rebind required to change Claude launch options"));
        }
        let requested=frame["model"].as_str().ok_or_else(||invalid("Missing Claude model reference"))?;
        let Some((provider,model))=requested.strip_prefix('@').and_then(|v|v.split_once('/')) else {
            return Err(invalid("Custom Claude model reference required"));
        };
        if provider.is_empty()||model.is_empty()||model.len()>512||model.chars().any(|c|c.is_whitespace()||c.is_control()){
            return Err(invalid("Invalid Claude model reference"));
        }
        let h=self.history.as_ref().ok_or_else(||invalid("Claude transcript mapping missing"))?;
        let root=h.dir.parent().and_then(FsPath::parent).ok_or_else(||invalid("Claude configuration mapping missing"))?;
        let current=native_storage::session_model(root,&h.id)?;
        if current.strip_prefix('@').and_then(|v|v.split_once('/')).map(|(p,_)|p)!=Some(provider){
            return Err(invalid("Rebind required to switch Claude provider"));
        }
        native_storage::set_session_model(root,&h.id,requested)
    }

    async fn restart_idle(&self) -> io::Result<()> {
        // Writer lock prevents a new prompt from being admitted between the idle check and stop.
        {
            let _writer = timeout(STDIN_WRITE_TIMEOUT, self.writer.lock()).await
                .map_err(|_| invalid("Claude writer busy"))?;
            let stream = self.stream.lock().await;
            if stream.pending_turns() != 0 || !stream.pending.is_empty() {
                return Err(invalid("Claude is busy; restart when idle"));
            }
            self.stop.send_replace(true);
        }
        self.stop().await
    }

    async fn stop_if_idle_for(&self, idle_after: Duration) -> io::Result<bool> {
        {
            let Ok(_writer) = self.writer.try_lock() else {
                return Ok(false);
            };
            let stream = self.stream.lock().await;
            if !stream.live
                || stream.pending_turns() != 0
                || !stream.pending.is_empty()
                || !stream.outbound.is_empty()
                || stream.last_activity.elapsed() < idle_after
            {
                return Ok(false);
            }
            self.stop.send_replace(true);
        }
        self.stop().await?;
        Ok(true)
    }

    async fn stop(&self) -> io::Result<()> {
        self.stop.send_replace(true);
        let mut reaped = self.reaped.clone();
        timeout(STOP_REAP_TIMEOUT, reaped.wait_for(|v| *v)).await
            .map_err(|_| invalid("Claude process cleanup not confirmed"))?
            .map_err(|_| invalid("Claude supervisor lost"))?;
        Ok(())
    }
}

#[derive(Clone)]
pub(crate) struct Host {
    core: Arc<PathBuf>,
    control: control::ControlHost,
    sessions: Arc<Mutex<BTreeMap<String, Instance>>>,
    starting: Arc<Mutex<std::collections::BTreeSet<String>>>,
    sealed: Arc<AtomicBool>,
    cleanup_unknown: Arc<AtomicBool>,
    shutdown: watch::Receiver<bool>,
    phone_broker: Arc<std::sync::OnceLock<crate::session_runtime::host_requests::HostRequests>>,
}

#[derive(Deserialize)]
struct SessionControl { generation:u64, request:Value, timeout_ms:Option<u64> }
#[derive(Deserialize)]
struct Generation { generation:u64 }
#[derive(Deserialize)]
struct HistoryQuery { generation:u64, #[serde(default)] full:bool }
#[derive(Deserialize)]
struct SocketQuery { generation:u64, since:u64 }

fn response(status: StatusCode, value: impl serde::Serialize) -> Response {
    (status, [(header::CACHE_CONTROL,"no-store")], Json(value)).into_response()
}
fn fail(status: StatusCode, message: &str) -> Response {
    response(status,json!({"success":false,"error":message}))
}
impl Host {
    fn new(core: PathBuf, shutdown: watch::Receiver<bool>) -> Self {
        let control = control::ControlHost::new(core.clone(), shutdown.clone());
        Self {
            core: Arc::new(core),
            control,
            sessions: Arc::new(Mutex::new(BTreeMap::new())),
            starting: Arc::new(Mutex::new(std::collections::BTreeSet::new())),
            sealed: Arc::new(AtomicBool::new(false)),
            cleanup_unknown: Arc::new(AtomicBool::new(false)),
            shutdown, phone_broker: Arc::default(),
        }
    }

    pub(crate) fn control(&self) -> &control::ControlHost {
        &self.control
    }

    pub(crate) async fn session_control(&self, id: &str, request: Value, duration: Duration) -> io::Result<Value> {
        let generation = self.live_session_identity(id).await.map(|(_, generation)| generation);
        self.session_control_at(id, generation, request, duration).await
    }
    pub(crate) async fn session_control_at(&self, id: &str, expected: Option<u64>, request: Value, duration: Duration) -> io::Result<Value> {
        let expected = expected.ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "Claude session is not active"))?;
        let instance = self
            .sessions
            .lock()
            .await
            .get(id)
            .cloned()
            .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "Claude session is not active"))?;
        if instance.generation != expected { return Err(io::Error::new(io::ErrorKind::InvalidInput, "Claude native owner changed")); }
        control::session_request(&instance, request, duration).await
    }

    pub(crate) async fn session_config_dir(&self, id: &str) -> Option<PathBuf> {
        self.sessions
            .lock()
            .await
            .get(id)
            .and_then(|inst| inst.history.as_ref())
            .and_then(|h| h.dir.parent().and_then(FsPath::parent).map(PathBuf::from))
    }

    pub(crate) async fn live_session_identity(&self, id: &str) -> Option<(Option<String>,u64)> {
        let instance = self.sessions.lock().await.get(id).cloned()?;
        let live = instance.stream.lock().await.live;
        if !live || *instance.reaped.borrow() { return None; }
        Some((instance.runtime_id.clone(), instance.generation))
    }
    pub(crate) async fn has_live_session(&self, id: &str) -> bool {
        let Some(instance) = self.sessions.lock().await.get(id).cloned() else {
            return false;
        };
        let live = instance.stream.lock().await.live;
        live && !*instance.reaped.borrow()
    }

    #[cfg(test)]
    pub(crate) fn new_for_test(shutdown: watch::Receiver<bool>) -> Self {
        Self::new(PathBuf::from("/bin/true"), shutdown)
    }

    #[cfg(test)]
    pub(crate) async fn insert_test_session(
        &self,
        id: &str,
    ) -> io::Result<(tokio::sync::mpsc::Receiver<Value>, tokio::sync::mpsc::Sender<Value>)> {
        use std::process::Stdio;
        let mut child = tokio::process::Command::new("/bin/cat")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()?;
        let stdin = child.stdin.take().ok_or_else(|| invalid("missing test stdin"))?;
        let stdout = child.stdout.take().ok_or_else(|| invalid("missing test stdout"))?;
        let (stop, _) = watch::channel(false);
        let (_done, reaped) = watch::channel(false);
        let (changed, _) = watch::channel(0);
        let mut stream = Stream::new();
        stream.session_id = Some(id.to_owned());
        let instance = Instance {
            generation: generation(),
            runtime_id: None,
            stream: Arc::new(Mutex::new(stream)),
            projector:Default::default(),
            writer: Arc::new(Mutex::new(Some(stdin))),
            stop,
            reaped,
            changed,
            history: None,
            phone: Arc::new(phone::State::default()),
        };
        let (written_tx, written_rx) = tokio::sync::mpsc::channel(64);
        tokio::spawn(async move {
            let mut reader = tokio::io::BufReader::new(stdout);
            let mut line = String::new();
            while let Ok(n) = reader.read_line(&mut line).await {
                if n == 0 { break; }
                if let Ok(v) = serde_json::from_str::<Value>(line.trim()) {
                    let _ = written_tx.send(v).await;
                }
                line.clear();
            }
            let _ = child.kill().await;
        });
        let (inject_tx, mut inject_rx) = tokio::sync::mpsc::channel::<Value>(64);
        let owner = instance.clone();
        tokio::spawn(async move {
            while let Some(ev) = inject_rx.recv().await {
                let len = ev.to_string().len();
                let (sender,frame)={
                    let mut stream=owner.stream.lock().await;
                    let result=stream.receive(ev,len);
                    let frame=result.ok().and_then(|_|stream.replay.back()).map(|(_,_,value)|value.clone());
                    (owner.projector.sender(),frame)
                };
                owner.notify();
                if let Some(frame)=frame {
                    crate::session_runtime::native_projection::NativeProjectionQueue::send(sender,frame).await;
                }
            }
        });
        self.sessions.lock().await.insert(id.to_owned(), instance);
        Ok((written_rx, inject_tx))
    }

    async fn instance(&self, id: &str, generation: u64) -> Option<Instance> {
        self.sessions.lock().await.get(id).filter(|i| i.generation == generation).cloned()
    }
    async fn bind(&self, id: String, plan: Launch) -> io::Result<Value> {
        // Reserve the session slot under short locks so Instance::start() (process spawn
        // + 3s handshake) never blocks other Claude sessions' send/events/history/inventory.
        {
            let mut sessions = self.sessions.lock().await;
            let mut starting = self.starting.lock().await;
            if *self.shutdown.borrow() || self.sealed.load(Ordering::Acquire) {
                return Err(invalid("Claude host stopping"));
            }
            if starting.contains(&id) {
                return Err(invalid("Claude session is already starting"));
            }
            if let Some(old) = sessions.get(&id) {
                if !*old.reaped.borrow() { return Err(invalid("Previous Claude generation not reaped")); }
            } else if sessions.len() + starting.len() >= max_sessions() {
                // Only evict completed generations whose native transcript is present.
                let candidate = sessions.iter()
                    .find(|(_, i)| *i.reaped.borrow() && i.history.as_ref().is_some_and(|h| h.open().is_ok()))
                    .map(|(id, _)| id.clone());
                if let Some(evict_id) = candidate {
                    sessions.remove(&evict_id);
                } else {
                    return Err(invalid("Claude active session capacity reached"));
                }
            }
            if let Some(source) = plan.fork_from.as_ref() {
                if starting.contains(source) || sessions.get(source).is_some_and(|i| !*i.reaped.borrow()) {
                    return Err(invalid("Stop the source Claude session before forking"));
                }
            }
            starting.insert(id.clone());
        }
        let started = Instance::start(&self.core, &id, plan).await;
        let instance = match started {
            Ok(instance) => instance,
            Err((error, cleanup_uncertain)) => {
                self.starting.lock().await.remove(&id);
                if cleanup_uncertain {
                    self.cleanup_unknown.store(true, Ordering::Release);
                }
                return Err(error);
            }
        };
        let mut snapshot = instance.stream.lock().await.snapshot(instance.generation, *instance.reaped.borrow());
        snapshot["success"] = json!(true);
        snapshot["historyOffset"] = json!(instance.history_offset());
        let stopped_mid_bind = {
            let mut sessions = self.sessions.lock().await;
            let mut starting = self.starting.lock().await;
            starting.remove(&id);
            if *self.shutdown.borrow() || self.sealed.load(Ordering::Acquire) {
                true
            } else {
                sessions.insert(id, instance.clone());
                false
            }
        };
        if stopped_mid_bind {
            instance.stop.send_replace(true);
            if instance.stop().await.is_err() {
                self.cleanup_unknown.store(true, Ordering::Release);
            }
            return Err(invalid("Claude host stopping"));
        }
        Ok(snapshot)
    }
}

impl Host {
    /// Seal the owner before draining so a concurrent bind cannot invalidate the receipt.
    pub(crate) async fn session_ids(&self) -> Vec<String> {
        self.sessions.lock().await.keys().cloned().collect()
    }

    pub(crate) async fn send_frame(&self, id: &str, frame: Value) -> io::Result<()> {
        let generation = self.live_session_identity(id).await.map(|(_, generation)| generation);
        self.send_frame_at(id, generation, frame).await
    }
    pub(crate) async fn send_frame_at(&self, id: &str, expected: Option<u64>, frame: Value) -> io::Result<()> {
        let expected = expected.ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "Claude session is not active"))?;
        let instance = self
            .sessions
            .lock()
            .await
            .get(id)
            .cloned()
            .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "Claude session is not active"))?;
        if instance.generation != expected { return Err(io::Error::new(io::ErrorKind::InvalidInput, "Claude native owner changed")); }
        instance.send(frame).await
    }

    pub(crate) async fn snapshot_events(&self, id: &str) -> io::Result<Vec<Value>> {
        let instance = self
            .sessions
            .lock()
            .await
            .get(id)
            .cloned()
            .ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "Claude session is not active"))?;
        let stream = instance.stream.lock().await;
        Ok(stream.replay.iter().map(|(_, _, v)| (**v).clone()).collect())
    }

    pub(crate) async fn watch_events(
        &self,
        id: &str,
    ) -> io::Result<(u64, Option<String>, Vec<Arc<Value>>, bool,
        tokio::sync::mpsc::Receiver<crate::session_runtime::native_projection::NativeProjectionEvent<Arc<Value>>>)> {
        let instance=self.sessions.lock().await.get(id).cloned()
            .ok_or_else(||io::Error::new(io::ErrorKind::NotFound,"Claude session is not active"))?;
        let (initial,gap,receiver,exit)={
            let stream=instance.stream.lock().await;
            // Register and capture the initial retained frames atomically.
            // The reader captures the same queue sender under this lock.
            let receiver=instance.projector.subscribe(256,||true)
                .ok_or_else(||io::Error::new(io::ErrorKind::AlreadyExists,"Claude projector already attached"))?;
            let initial=stream.replay.iter().map(|(_,_,value)|value.clone()).collect();
            let gap=stream.first()>0;
            let exit=(!stream.live).then(||format!("Claude native protocol ended ({})",stream.reason.unwrap_or("unknown")));
            (initial,gap,receiver,exit)
        };
        if let Some(exit)=exit {instance.projector.finish(exit);}
        Ok((instance.generation,instance.runtime_id.clone(),initial,gap,receiver))
    }

    pub(crate) fn active_count(&self) -> usize {
        let Ok(sessions) = self.sessions.try_lock() else {
            return 0;
        };
        sessions
            .values()
            .filter(|inst| !*inst.reaped.borrow())
            .count()
    }

    /// Scope the scheduler's decisions to a real, installed Android runtime.
    pub(crate) fn residency_keys(&self, runtime: &str) -> Vec<crate::session_runtime::residency::Key> {
        let Ok(sessions) = self.sessions.try_lock() else { return Vec::new(); };
        sessions.values().filter(|instance| {
            instance.runtime_id.as_deref() == Some(runtime)
                && !*instance.reaped.borrow() && !*instance.stop.borrow()
        }).map(|instance| crate::session_runtime::residency::Key {
            provider: crate::session_runtime::types::ProviderId::Claude,
            runtime: runtime.to_owned(),
            generation: instance.generation.to_string(),
        }).collect()
    }

    pub(crate) async fn reap_resident(&self, runtime: &str, generation: &str, profile: Option<&str>, idle_after: Duration) -> bool {
        let Ok(generation) = generation.parse::<u64>() else { return false; };
        let (id, instance) = {
            let Ok(sessions) = self.sessions.try_lock() else { return false; };
            let Some((id, instance)) = sessions.iter().find(|(_, instance)| {
                instance.generation == generation && instance.runtime_id.as_deref() == Some(runtime)
                    && (crate::bootstrap::android().is_none() || profile.is_some_and(|p| instance.storage_profile() == Some(p)))
            }) else { return false; };
            (id.clone(), instance.clone())
        };
        if !instance.stop_if_idle_for(idle_after).await.unwrap_or(false) {
            return false;
        }
        let mut sessions = self.sessions.lock().await;
        if sessions.get(&id).is_some_and(|current| current.generation == generation) {
            sessions.remove(&id);
        }
        true
    }

    pub(crate) async fn reap_idle(&self, idle_after: Duration) -> usize {
        let snapshot: Vec<(String, Instance)> = {
            let Ok(sessions) = self.sessions.try_lock() else {
                return 0;
            };
            sessions.iter().map(|(id, inst)| (id.clone(), inst.clone())).collect()
        };
        let mut stopped = 0usize;
        for (id, instance) in snapshot {
            if instance.stop_if_idle_for(idle_after).await.unwrap_or(false) {
                let mut sessions = self.sessions.lock().await;
                if sessions.get(&id).is_some_and(|cur| cur.generation == instance.generation) {
                    sessions.remove(&id);
                }
                stopped += 1;
            }
        }
        stopped
    }

    pub(crate) async fn stop_all(&self) -> io::Result<()> {
        let sessions = {
            let sessions = self.sessions.lock().await;
            self.sealed.store(true, Ordering::Release);
            sessions.values().cloned().collect::<Vec<_>>()
        };
        for instance in &sessions { instance.stop.send_replace(true); }
        let stopped = futures_util::future::join_all(sessions.iter().map(Instance::stop)).await;
        if self.cleanup_unknown.load(Ordering::Acquire) {
            return Err(invalid("Claude supervisor cleanup not confirmed"));
        }
        stopped.into_iter().collect::<io::Result<Vec<_>>>().map(|_| ())
    }
}

impl Host {
    pub(crate) fn snapshot(&self) -> Result<Value, &'static str> {
        let Ok(sessions) = self.sessions.try_lock() else {
            return Err("Claude session inventory is changing");
        };
        let mut entries = Vec::with_capacity(sessions.len());
        for (id, instance) in sessions.iter() {
            let Ok(stream) = instance.stream.try_lock() else {
                return Err("Claude session state is changing");
            };
            let reaped = *instance.reaped.borrow();
            entries.push(json!({
                "id": id, "generation": instance.generation,
                "runtimeId": instance.runtime_id, "profile": instance.storage_profile(),
                "live": stream.live, "reaped": reaped,
                "stopping": *instance.stop.borrow(),
                "nativeInitialized": stream.initialized,
                "pendingTurns": stream.pending_turns(),
                "exitCode": stream.exit_code,
            }));
        }
        Ok(json!({"success":true,"sessions":entries}))
    }
}

// Read-only recovery after an ambiguous HTTP bind outcome. Never starts a CLI.
async fn binding(State(host): State<Host>, Path(id): Path<String>) -> Response {
    if !valid_session(&id) {return fail(StatusCode::BAD_REQUEST,"Invalid Claude session id");}
    let instance=host.sessions.lock().await.get(&id).cloned();
    let Some(instance)=instance else {return response(StatusCode::OK,json!({"success":true,"exists":false}));};
    let s=instance.stream.lock().await;
    let mut snapshot=s.snapshot(instance.generation,*instance.reaped.borrow());
    snapshot["success"]=json!(true);
    snapshot["historyOffset"]=json!(instance.history_offset());
    snapshot["exists"]=json!(true);
    response(StatusCode::OK,snapshot)
}

async fn bind(State(host): State<Host>, Path(id): Path<String>, Json(plan): Json<Launch>) -> Response {
    // Do not cancel a process launch when the HTTP client disconnects.
    match tokio::spawn(async move { host.bind(id,plan).await }).await {
        Ok(Ok(state)) => response(StatusCode::OK,state),
        _ => fail(StatusCode::CONFLICT,"Claude bind failed; check session, runtime or prior cleanup"),
    }
}
async fn session_control(State(host): State<Host>, Path(id): Path<String>, Json(req): Json<SessionControl>) -> Response {
    let Some(instance) = host.instance(&id,req.generation).await else {
        return fail(StatusCode::CONFLICT,"Claude generation changed");
    };
    let duration=Duration::from_millis(req.timeout_ms.unwrap_or(30_000).min(60_000));
    match control::session_request(&instance,req.request,duration).await {
        Ok(native)=>response(StatusCode::OK,json!({"success":true,"response":native})),
        Err(error)=>fail(StatusCode::CONFLICT,&error.to_string()),
    }
}
async fn restart(State(host): State<Host>, Path(id): Path<String>, Json(req): Json<Generation>) -> Response {
    let Some(instance) = host.instance(&id,req.generation).await else {
        return fail(StatusCode::CONFLICT,"Claude generation changed");
    };
    match tokio::spawn(async move { instance.restart_idle().await }).await {
        Ok(Ok(())) => response(StatusCode::OK,json!({"success":true,"restarted":true})),
        _ => fail(StatusCode::CONFLICT,"Claude restart not confirmed or session busy"),
    }
}

async fn socket(State(host): State<Host>, Path(id): Path<String>, Query(req): Query<SocketQuery>, ws: WebSocketUpgrade) -> Response {
    let Some(instance) = host.instance(&id,req.generation).await else {
        return fail(StatusCode::CONFLICT,"Claude generation changed");
    };
    let limit = max_frame();
    ws.max_message_size(limit).max_frame_size(limit)
        .on_upgrade(move |socket| serve_socket(socket,instance,req.since))
}

async fn serve_socket(socket: WebSocket, instance: Instance, mut cursor:u64) {
    let (mut output,mut input) = socket.split();
    let mut changed = instance.changed.subscribe();
    let initial = {
        let s=instance.stream.lock().await;
        json!({"type":"bridge_state","event":"attached","generation":instance.generation,
            "state":s.bridge_state(instance.history_offset())})
    };
    let write = async {
        timeout(WS_SEND_TIMEOUT, output.send(Message::Text(initial.to_string().into()))).await
            .ok().and_then(Result::ok)?;
        let mut ping = tokio::time::interval(WS_PING_INTERVAL);
        ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        ping.tick().await;
        loop {
            let (frame, finished) = {
                let s=instance.stream.lock().await;
                if cursor < s.first() || cursor > s.next {
                    (Some(SocketFrame::Control(json!({"type":"bridge_error","error":"Claude replay gap; reload native history"}))),true)
                } else if cursor < s.next {
                    let index=(cursor-s.first()) as usize;
                    let (_,_,v)=s.replay.get(index)?;
                    // Hold only the retained payload reference while inspecting the cursor.
                    (Some(SocketFrame::Replay { seq: cursor, data: Arc::clone(v) }),false)
                } else if !s.live && (*instance.reaped.borrow() || instance.reaped.has_changed().is_err()) {
                    let error = if s.reason==Some("stopped") || (s.reason==Some("stdout_closed") && s.exit_code==Some(0)) {
                        None
                    } else { s.reason };
                    (Some(SocketFrame::Control(json!({"type":"bridge_state","event":"exited","state":s.bridge_state(instance.history_offset()),
                        "exit_code":s.exit_code.unwrap_or(-1),"error":error.unwrap_or("")}))),true)
                } else { (None,false) }
            };
            if let Some(frame)=frame {
                timeout(WS_SEND_TIMEOUT,output.send(Message::Text(frame.encode().ok()?.into()))).await
                    .ok().and_then(Result::ok)?;
                if finished { return Some(()); }
                cursor+=1;
            } else {
                tokio::select! {
                    res = changed.changed() => {
                        if res.is_err() { return None; }
                    }
                    _ = ping.tick() => {
                        timeout(WS_SEND_TIMEOUT, output.send(Message::Ping(axum::body::Bytes::new()))).await
                            .ok().and_then(Result::ok)?;
                    }
                }
            }
        }
    };
    let reader = instance.clone();
    let read = async {
        while let Some(message)=input.next().await {
            let frame=match message {
                Ok(Message::Text(text))=>serde_json::from_str::<Value>(&text).ok(),
                Ok(Message::Close(_))|Err(_)=>break,
                Ok(Message::Ping(_)|Message::Pong(_))=>continue,
                _=>None,
            };
            let Some(frame)=frame else { return Some("Invalid Claude socket frame".to_owned()); };
            // Detaching the socket must not cancel an already admitted stdin write.
            let owner=reader.clone();
            let sent=tokio::spawn(async move {
                match frame["type"].as_str() {
                    Some("bridge_kill")=>owner.stop().await,
                    Some("bridge_restart")=>Err(invalid("Rebind required to change Claude launch options")),
                    Some("bridge_config")=>owner.remember_model(&frame),
                    _=>owner.send(frame).await,
                }
            }).await;
            match sent {
                Ok(Ok(()))=>{},
                Ok(Err(error))=>return Some(error.to_string()),
                Err(_)=>return Some("Claude write outcome unknown".to_owned()),
            }
        }
        None
    };
    let error = tokio::select! { _=write=>None, error=read=>error };
    if let Some(error)=error {
        let frame=json!({"type":"bridge_error","error":error});
        let _=timeout(WS_SEND_TIMEOUT,output.send(Message::Text(frame.to_string().into()))).await;
    }
    let _=timeout(Duration::from_secs(2),output.send(Message::Close(None))).await;
}

async fn history(State(host): State<Host>, Path(id): Path<String>, Query(req): Query<HistoryQuery>) -> Response {
    let Some(instance)=host.instance(&id,req.generation).await else {
        return fail(StatusCode::CONFLICT,"Claude generation changed");
    };
    let Some(history)=instance.history.clone() else {
        return fail(StatusCode::NOT_IMPLEMENTED,"Native transcript mapping not bound");
    };
    let (limit,state)={
        let s=instance.stream.lock().await;
        let live=s.live || !*instance.reaped.borrow();
        (if live && !req.full { Some(history.offset) } else { None },s.bridge_state(history.offset))
    };
    let model_ref=history.dir.parent().and_then(FsPath::parent).and_then(|root|native_storage::session_model(root,&id).ok()).unwrap_or_default();
    match tokio::task::spawn_blocking(move || history.read(limit)).await {
        Ok(Ok(entries))=>response(StatusCode::OK,json!({"success":true,"entries":entries,"state":state,"model_ref":model_ref})),
        _=>fail(StatusCode::CONFLICT,"Claude native transcript unreadable or exceeds preview limits"),
    }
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

pub(crate) fn routes<S: Clone + Send + Sync + 'static>(
    core: PathBuf, shutdown: watch::Receiver<bool>,
) -> io::Result<(Router<S>, Host)> {
    if !core.is_absolute() || !core.is_file() { return Err(invalid("Invalid Runtime Core")); }
    let host = Host::new(core, shutdown);
    let controls = control::routes_with_host(host.control().clone());
    let router = Router::new()
        .route("/api/local/claude/{id}/bind",post(bind))
        .route("/api/local/claude/{id}/binding",get(binding))
        .route("/api/local/claude/{id}/control",post(session_control))
        .route("/api/local/claude/{id}/stop",post(stop))
        .route("/api/local/claude/stop-runtime",post(runtime_stop::stop_route))
        .route("/api/local/claude/{id}/restart",post(restart))
        .route("/api/local/claude/{id}/socket",get(socket))
        .route("/api/local/claude/{id}/history",get(history))
        .layer(DefaultBodyLimit::max(max_frame()+256*1024))
        .merge(native_history::routes())
        .merge(native_storage::routes())
        .with_state(host.clone())
        .merge(controls);
    Ok((router, host))
}


const MAX_HISTORY: u64 = 64 * 1024 * 1024;
#[derive(Clone)]
struct Transcript { dir:PathBuf, id:String, offset:u64, cut:Option<String>, rewind_marker:Option<PathBuf> }
impl Transcript {
    fn bind(dir:&FsPath,id:&str,resume:bool)->io::Result<Self> {
        if !dir.is_absolute() || !valid_session(id) { return Err(invalid("Invalid transcript mapping")); }
        let dir=std::fs::canonicalize(dir)?;
        if !dir.is_dir() { return Err(invalid("Claude transcript directory missing")); }
        let mut h=Self{dir,id:id.into(),offset:0,cut:None,rewind_marker:None};
        match h.open() {
            Ok(file) if resume=>h.offset=file.metadata()?.len(),
            Ok(_)=>return Err(invalid("Claude session already has a transcript; resume required")),
            Err(e) if e.kind()==io::ErrorKind::NotFound && !resume=>{},
            Err(e)=>return Err(e),
        }
        Ok(h)
    }
    fn open(&self)->io::Result<std::fs::File> {
        // No symlink traversal for the transcript itself. The Android mapping is trusted;
        // retain a canonical directory, not a caller-selected filename.
        use std::os::unix::fs::OpenOptionsExt;
        let file=std::fs::OpenOptions::new().read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
            .open(self.dir.join(format!("{}.jsonl",self.id)))?;
        if !file.metadata()?.is_file() { return Err(invalid("Claude transcript is not a regular file")); }
        Ok(file)
    }
    fn read(&self,limit:Option<u64>)->io::Result<Vec<Value>> {
        if limit==Some(0) { return Ok(Vec::new()); }
        let file=match self.open() {
            Ok(file)=>file,
            Err(e) if e.kind()==io::ErrorKind::NotFound && self.offset==0=>return Ok(Vec::new()),
            Err(e)=>return Err(e),
        };
        let cut=if limit.is_some(){self.cut.as_deref()}else if self.rewind_marker.as_ref().is_some_and(|p|p.exists()){self.cut.as_deref()}else{None};
        read_transcript_cut(file,limit,false,cut)
    }
}

fn read_transcript_cut(file:std::fs::File,limit:Option<u64>,sidechain:bool,cut:Option<&str>)->io::Result<Vec<Value>> {
        let size=limit.unwrap_or(file.metadata()?.len());
        if size>MAX_HISTORY { return Err(invalid("Claude transcript exceeds preview limit")); }
        if file.metadata()?.len()<size { return Err(invalid("Claude transcript truncated")); }
        use std::io::Read;
        let mut bytes=Vec::new();
        file.take(size).read_to_end(&mut bytes)?;
        if bytes.len() as u64 != size { return Err(invalid("Claude transcript changed during read")); }
        // While the native CLI is appending, ignore only the final incomplete record.
        if bytes.last()!=Some(&b'\n') {
            bytes.truncate(bytes.iter().rposition(|b| *b==b'\n').map_or(0,|i|i+1));
        }
        transcript_chain_cut(&bytes,sidechain,cut)
}

#[cfg(test)]
fn transcript_chain(bytes:&[u8])->io::Result<Vec<Value>> { transcript_chain_mode(bytes,false) }

#[cfg(test)]
fn transcript_chain_mode(bytes:&[u8],sidechain:bool)->io::Result<Vec<Value>> {
    transcript_chain_cut(bytes,sidechain,None)
}
fn transcript_chain_cut(bytes:&[u8],sidechain:bool,cut:Option<&str>)->io::Result<Vec<Value>> {
    struct Entry { parent:Option<String>, raw:Option<Value>, tool_result:bool }
    let mut by_id=BTreeMap::<String,Entry>::new();
    let mut order=Vec::new();
    let mut leaf=None;
    for line in bytes.split(|b| *b==b'\n').filter(|l| !l.is_empty()) {
        if line.len()>max_frame() { return Err(invalid("Claude history line exceeds limit")); }
        let v:Value=serde_json::from_slice(line)?;
        if !sidechain && v["isSidechain"]==true { continue; }
        let Some(id)=v["uuid"].as_str().map(str::to_owned) else { continue };
        if id.len()>512 || by_id.len()>=100_000 { return Err(invalid("Claude history graph exceeds limit")); }
        let kind=v["type"].as_str().unwrap_or("");
        let wanted=matches!(kind,"user"|"assistant"|"system");
        if matches!(kind,"user"|"assistant") { leaf=Some(id.clone()); }
        let parent=v["parentUuid"].as_str().or_else(||v["logicalParentUuid"].as_str()).map(str::to_owned);
        let tool_result=kind=="user" && v["message"]["content"].as_array().is_some_and(|a|a.iter().any(|e|e["type"]=="tool_result"));
        if !by_id.contains_key(&id) { order.push(id.clone()); }
        by_id.insert(id,Entry{parent,raw:wanted.then_some(v),tool_result});
    }
    if let Some(cut)=cut {
        if cut.is_empty(){return Ok(Vec::new());}
        if !by_id.contains_key(cut){return Err(invalid("Claude rewind checkpoint missing"));}
        leaf=Some(cut.to_owned());
    }
    let mut ids=Vec::new();
    let mut visited=BTreeSet::new();
    while let Some(id)=leaf {
        if !visited.insert(id.clone()) { return Err(invalid("Claude transcript parent cycle")); }
        let Some(e)=by_id.get(&id) else { break };
        leaf=e.parent.clone();
        ids.push(id);
    }
    ids.reverse();
    let mut siblings=BTreeMap::<String,Vec<String>>::new();
    for id in order {
        let e=&by_id[&id];
        if !visited.contains(&id) && e.tool_result {
            if let Some(parent)=e.parent.as_ref().filter(|p|visited.contains(*p)) {
                siblings.entry(parent.clone()).or_default().push(id);
            }
        }
    }
    let mut result=Vec::new();
    for id in ids {
        if let Some(raw)=by_id.get_mut(&id).and_then(|e|e.raw.take()) { result.push(raw); }
        for sibling in siblings.remove(&id).unwrap_or_default() {
            if let Some(raw)=by_id.get_mut(&sibling).and_then(|e|e.raw.take()) { result.push(raw); }
        }
    }
    Ok(result)
}

#[cfg(test)]
#[path = "claude_stdio_tests.rs"]
mod tests;
