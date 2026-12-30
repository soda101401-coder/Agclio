//! Claude-only management commands. Reuse the session transport and Runtime
//! owned-tree handshake, without a persistent second service or model prompts.
use super::*;
#[path = "claude_config.rs"]
mod config;
pub(super) use config::default_permission_mode;
use tokio::sync::Semaphore;
use tokio::time::Instant;

const CONTROL_TIMEOUT: Duration=Duration::from_secs(45);
const LOGIN_TIMEOUT: Duration=Duration::from_secs(900);

#[derive(Clone,Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Plan {
    argv_prefix:Vec<String>,
    cwd:PathBuf,
    env:BTreeMap<String,String>,
    execution_id:Option<String>,
    #[serde(default)]
    config_dir: Option<PathBuf>,
}
impl Plan {
    pub(crate) fn from_value(value:&Value)->io::Result<Self> {
        serde_json::from_value(value.clone()).map_err(|_|invalid("Invalid Claude management plan"))
    }
    pub(crate) fn new(argv_prefix:Vec<String>,cwd:PathBuf,env:BTreeMap<String,String>)->Self {
        Self { argv_prefix, cwd, env, execution_id: None, config_dir: None }
    }
    fn record(&self)->io::Result<Option<PathBuf>>{self.execution_id.as_deref().map(execution_record).transpose()}
    fn frame(&self,args:&[&str])->io::Result<Vec<u8>> {
        if !self.cwd.is_absolute()
            || !self.argv_prefix.first().is_some_and(|p|FsPath::new(p).is_absolute())
            || self.argv_prefix.iter().any(|p|p.contains('\0'))
            || self.env.iter().any(|(k,v)|k.is_empty()||k.contains('=')||k.contains('\0')||v.contains('\0')) {
            return Err(invalid("Invalid Claude management plan"));
        }
        let mut argv=self.argv_prefix.clone();
        argv.extend(args.iter().map(|s|s.to_string()));
        let frame=serde_json::to_vec(&json!({"argv":argv,"env":self.env,"owned_tree":true}))?;
        if frame.len()>256*1024 { return Err(invalid("Claude management plan too large")); }
        Ok(frame)
    }
    async fn control(&self,core:&FsPath)->io::Result<Instance> {
        let frame=self.frame(&["-p","--input-format","stream-json","--output-format","stream-json",
            "--verbose","--no-session-persistence","--setting-sources=user,project,local"])?;
        let record=self.record()?;
        let runtime_id=record_runtime_id(record.as_deref());
        // Management has no persisted native conversation or metered model turn.
        let mut instance=Instance::spawn(core,self.cwd.clone(),frame,None,None,None,record.as_deref(),None).await?;
        instance.runtime_id=runtime_id;
        Ok(instance)
    }
}

// Both a running conversation and a management subprocess use the same native
// request/reply transport. Tool callbacks in a conversation remain normal events.
async fn native_response(proc:&Instance,body:Value,duration:Duration,management:bool)->io::Result<Value> {
    let id=format!("bridge_{}",generation());
    let mut changed=proc.changed.subscribe();
    let mut cursor=proc.stream.lock().await.next;
    proc.send(json!({"type":"control_request","request_id":id,"request":body})).await?;
    timeout(duration,async {
        loop {
            {
                let stream=proc.stream.lock().await;
                if cursor<stream.first() { return Err(invalid("Claude control response replay gap")); }
                for (_,_,value) in stream.replay.iter().filter(|e|e.0>=cursor) {
                    if value["type"]=="control_response" && value["response"]["request_id"]==id {
                        return Ok(value["response"].clone());
                    }
                    if management && value["type"]=="control_request" {
                        return Err(invalid("Unexpected Claude management control callback"));
                    }
                }
                cursor=stream.next;
                if !stream.live { return Err(invalid("Claude control process exited")); }
            }
            changed.changed().await.map_err(|_|invalid("Claude control process disconnected"))?;
        }
    }).await.map_err(|_|invalid("Claude control request timed out"))?
}

pub(super) async fn session_request(proc:&Instance,body:Value,duration:Duration)->io::Result<Value> {
    native_response(proc,body,duration,false).await
}

async fn request(proc:&Instance,body:Value,duration:Duration)->io::Result<Value> {
    match native_response(proc,body,duration,true).await {
        Ok(resp) if resp["subtype"]=="success"=>Ok(resp["response"].clone()),
        Ok(_)=>{proc.stop.send_replace(true);Err(invalid("Claude native control request rejected or unsupported"))},
        Err(e)=>{proc.stop.send_replace(true);Err(e)}
    }
}

async fn managed_request(proc:&Instance,shutdown:watch::Receiver<bool>,body:Value,duration:Duration)->io::Result<Value> {
    tokio::select! {
        result=request(proc,body,duration)=>result,
        _=crate::wait_for_shutdown(shutdown)=>{
            proc.stop.send_replace(true);
            Err(invalid("Bridge stopping"))
        }
    }
}

#[derive(Clone)]
pub(crate) struct ControlHost {
    core:Arc<PathBuf>,
    shutdown:watch::Receiver<bool>,
    // Account mutations (login/logout) serialize on `gate`.
    pub(super) gate:Arc<Semaphore>,
    // Read-only management queries (info/usage/mcp/status/config-read) use a separate gate
    // so a pending OAuth login (up to 15m) does not block read-only probes.
    pub(super) query_gate:Arc<Semaphore>,
    login:Arc<Mutex<Option<Login>>>,
}
impl ControlHost {
    pub(crate) fn new(core:PathBuf,shutdown:watch::Receiver<bool>)->Self {
        Self {
            core:Arc::new(core),
            shutdown,
            gate:Arc::new(Semaphore::new(1)),
            query_gate:Arc::new(Semaphore::new(2)),
            login:Arc::new(Mutex::new(None)),
        }
    }
    fn fail_closed(&self) {
        self.gate.close();
        self.query_gate.close();
    }
    pub(crate) async fn query_kind(&self,plan:Plan,kind:&str)->io::Result<Value> {
        query(self.clone(),plan,kind).await
    }
    pub(crate) async fn status(&self,plan:Plan,include_version:bool)->io::Result<Value> {
        status_query(self.clone(),plan,include_version).await
    }
    pub(crate) async fn logout(&self,plan:Plan)->io::Result<Value> {
        // ACP v2 / Codex pattern: logout preemptively cancels any pending login
        // rather than failing behind a 900s interactive OAuth semaphore.
        let _ = self.cancel_login_flow(None).await;
        let _permit = timeout(Duration::from_secs(5), self.gate.clone().acquire_owned())
            .await
            .map_err(|_| invalid("Claude management busy"))?
            .map_err(|_| invalid("Claude management closed"))?;
        if *self.shutdown.borrow(){return Err(invalid("Bridge stopping"));}
        let (code,_)=cli(self,&plan,&["auth","logout"],Duration::from_secs(30)).await?;
        if code!=0{return Err(invalid("Native Claude logout failed"));}
        Ok(json!({"success":true}))
    }
    pub(crate) async fn start_login_flow(&self,plan:Plan,method:String)->io::Result<Value> {
        start_login(self.clone(),LoginStart{plan,method}).await
    }
    pub(crate) async fn login_status(&self,id:Option<u64>)->io::Result<Value> {
        let state=self.login.lock().await;
        match state.as_ref().filter(|v|id.is_none_or(|wanted|v.id==wanted)) {
            Some(v)=>Ok(json!({"success":true,"login":v.value()})),
            None=>Err(invalid("Unknown Claude login")),
        }
    }
    pub(crate) async fn submit_login_code(&self,id:u64,code:String)->io::Result<Value> {
        submit_code(self.clone(),id,code).await
    }
    // Executor switching stops the actual pending login process in this
    // runtime, never logs out an account or cancels another runtime's login.
    pub(super) async fn stop_login_for_runtime(&self, runtime_id: &str) -> io::Result<bool> {
        let proc = {
            let mut login = self.login.lock().await;
            let Some(entry) = login.as_mut().filter(|v| {
                v.proc.as_ref().is_some_and(|p| p.runtime_id.as_deref() == Some(runtime_id))
            }) else { return Ok(false); };
            if entry.state == "pending" {
                entry.state = "cancelled";
                entry.manual.clear();
                entry.automatic.clear();
            }
            entry.proc.clone().ok_or_else(|| invalid("Claude login process missing"))?
        };
        proc.stop().await?;
        Ok(true)
    }
    pub(crate) async fn cancel_login_flow(&self,id:Option<u64>)->io::Result<Value> {
        let proc={
            let mut login=self.login.lock().await;
            let entry=login.as_mut().filter(|v|id.is_none_or(|wanted|v.id==wanted)&&v.state=="pending")
                .ok_or_else(||invalid("Claude login is not pending"))?;
            entry.state="cancelled";entry.manual.clear();entry.automatic.clear();
            entry.proc.clone().ok_or_else(||invalid("Claude login process missing"))?
        };
        proc.stop().await?;
        Ok(json!({"success":true}))
    }
}

struct Login {
    id:u64,
    method:String,
    proc:Option<Instance>,
    state:&'static str,
    error:Option<String>,
    manual:String,
    automatic:String,
    expected_state:Option<String>,
    started:Instant,
    code_sent:bool,
}

fn extract_oauth_state(manual: &str, automatic: &str) -> Option<String> {
    for raw in [manual, automatic] {
        if let Ok(parsed) = url::Url::parse(raw) {
            if let Some((_, val)) = parsed.query_pairs().find(|(k, _)| k == "state") {
                if !val.is_empty() {
                    return Some(val.into_owned());
                }
            }
        }
    }
    None
}

fn state_matches_constant_time(expected: &str, actual: &str) -> bool {
    let (a, b) = (expected.as_bytes(), actual.as_bytes());
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}
impl Login {
    fn value(&self)->Value {
        json!({"login_id":self.id.to_string(),"method":self.method,"state":self.state,"error":self.error,
            "manual_url":if self.state=="pending" {self.manual.as_str()} else {""},
            "automatic_url":if self.state=="pending" {self.automatic.as_str()} else {""}})
    }
}

// Native authorization URLs are returned only to the authenticated local caller.
fn oauth_url(v:&Value)->io::Result<String> {
    let s=v.as_str().unwrap_or("");
    if s.is_empty() { return Ok(String::new()); }
    if s.len()>16384 { return Err(invalid("Claude authorization URL too long")); }
    let parsed=url::Url::parse(s).map_err(|_|invalid("Invalid Claude authorization URL"))?;
    if parsed.scheme()!="https" || !parsed.username().is_empty() || parsed.password().is_some()
        || parsed.port().is_some_and(|p|p!=443)
        || !matches!(parsed.host_str(),Some("claude.ai"|"claude.com"|"console.anthropic.com"|"platform.claude.com"|"auth.claude.ai"|"auth.anthropic.com")) {
        return Err(invalid("Unexpected Claude authorization origin"));
    }
    Ok(s.to_owned())
}

fn native_usage_receipt(init: &Value, value: Value) -> io::Result<Value> {
    let mut usage=crate::session_runtime::drivers::claude_projection::usage_with_quota_groups(value)
        .ok_or_else(||invalid("Missing native usage response"))?;
    // The account belongs to the exact CLI process that answered get_usage.
    // Do not accept UI account selection or reuse an owner from another probe.
    let account = init["account"]["email"].as_str().filter(|id| !id.trim().is_empty());
    if account.is_none() && usage["quotaGroups"].as_array().is_some_and(|groups| !groups.is_empty()) {
        usage["quotaGroups"] = Value::Null;
    }
    let org = init["account"]["organization"].as_str().filter(|name| !name.trim().is_empty());
    Ok(json!({"success":true,"usage":usage,"quotaAccount":account,"quotaOrganization":org}))
}

async fn query(host:ControlHost,plan:Plan,kind:&str)->io::Result<Value> {
    let _permit=host.query_gate.clone().try_acquire_owned().map_err(|_|invalid("Claude management busy"))?;
    if *host.shutdown.borrow() { return Err(invalid("Bridge stopping")); }
    let proc=plan.control(&host.core).await?;
    let result=async {
        let init=managed_request(&proc,host.shutdown.clone(),json!({"subtype":"initialize"}),CONTROL_TIMEOUT).await?;
        if !init.is_object() { return Err(invalid("Missing native Claude initialization object")); }
        match kind {
            "info"=>{
                let mut result=json!({"success":true,"info":init});
                if let Some(dir)=plan.config_dir.clone() {
                    let mode=tokio::task::spawn_blocking(move || match default_permission_mode(&dir) {
                        Err(error) if error.kind()==io::ErrorKind::NotFound=>Ok("default".to_owned()),
                        other=>other,
                    }).await.map_err(|_|invalid("Claude settings read stopped"))??;
                    result["default_mode"]=json!(mode);
                }
                Ok(result)
            },
            "usage"=>{
                let value=managed_request(&proc,host.shutdown.clone(),json!({"subtype":"get_usage"}),CONTROL_TIMEOUT).await?;
                native_usage_receipt(&init, value)
            }
            "mcp"=>{
                let value=managed_request(&proc,host.shutdown.clone(),json!({"subtype":"mcp_status"}),CONTROL_TIMEOUT).await?;
                let servers=value["mcpServers"].as_array().ok_or_else(||invalid("Missing native MCP status"))?;
                Ok(json!({"success":true,"servers":servers}))
            }
            _=>Err(invalid("Unsupported Claude management query")),
        }
    }.await;
    if let Err(error)=proc.stop().await {host.fail_closed();return Err(error);}
    result
}

async fn query_route(State(host):State<ControlHost>,Path(kind):Path<String>,Json(plan):Json<Plan>)->Response {
    match tokio::spawn(async move {query(host,plan,&kind).await}).await {
        Ok(Ok(value))=>response(StatusCode::OK,value),
        Ok(Err(e))=>fail(StatusCode::CONFLICT,&e.to_string()),
        _=>fail(StatusCode::CONFLICT,"Claude management request stopped"),
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct LoginStart { plan:Plan, method:String }

async fn start_login(host:ControlHost,req:LoginStart)->io::Result<Value> {
    if !matches!(req.method.as_str(),"claudeai"|"console") { return Err(invalid("Invalid Claude login method")); }
    let permit=host.gate.clone().try_acquire_owned().map_err(|_|invalid("Claude management busy"))?;
    if *host.shutdown.borrow() { return Err(invalid("Bridge stopping")); }
    let proc=req.plan.control(&host.core).await?;
    let result=async {
        managed_request(&proc,host.shutdown.clone(),json!({"subtype":"initialize"}),CONTROL_TIMEOUT).await?;
        let auth=managed_request(&proc,host.shutdown.clone(),json!({"subtype":"claude_authenticate","loginWithClaudeAi":req.method!="console"}),CONTROL_TIMEOUT).await?;
        let manual=oauth_url(&auth["manualUrl"])?;
        let automatic=oauth_url(&auth["automaticUrl"])?;
        if manual.is_empty() && automatic.is_empty() { return Err(invalid("Claude did not return an authorization URL")); }
        Ok::<_,io::Error>((manual,automatic))
    }.await;
    let (manual,automatic)=match result {Ok(v)=>v,Err(e)=>{
        if proc.stop().await.is_err() {host.fail_closed();}
        return Err(e)
    }};
    let id=generation();
    let expected_state=extract_oauth_state(&manual,&automatic);
    let entry=Login{id,method:req.method,proc:Some(proc.clone()),state:"pending",error:None,manual,automatic,expected_state,started:Instant::now(),code_sent:false};
    let value=entry.value();
    *host.login.lock().await=Some(entry);
    tokio::spawn(async move {
        let result=managed_request(&proc,host.shutdown.clone(),json!({"subtype":"claude_oauth_wait_for_completion"}),LOGIN_TIMEOUT).await;
        let cleanup=proc.stop().await;
        if let Some(login)=host.login.lock().await.as_mut().filter(|v|v.id==id) {
            if login.state=="pending" {
                // Authentication and process cleanup are separate outcomes.
                login.state=if result.is_ok() {"success"} else {"error"};
                login.error=result.err().map(|e|e.to_string());
            }
            login.manual.clear();
            login.automatic.clear();
            login.proc.take();
        }
        if cleanup.is_err() { host.fail_closed(); }
        drop(permit);
    });
    Ok(json!({"success":true,"login":value}))
}

async fn login_start(State(host):State<ControlHost>,Json(req):Json<LoginStart>)->Response {
    match tokio::spawn(start_login(host,req)).await {
        Ok(Ok(value))=>response(StatusCode::OK,value),
        Ok(Err(e))=>fail(StatusCode::CONFLICT,&e.to_string()),
        _=>fail(StatusCode::CONFLICT,"Claude login startup stopped"),
    }
}

async fn login_state(State(host):State<ControlHost>,Path(id):Path<u64>)->Response {
    let state=host.login.lock().await;
    match state.as_ref().filter(|v|v.id==id) {
        Some(v)=>response(StatusCode::OK,json!({"success":true,"login":v.value()})),
        None=>fail(StatusCode::NOT_FOUND,"Unknown Claude login"),
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct LoginCode { code:String }

async fn submit_code(host:ControlHost,id:u64,code:String)->io::Result<Value> {
    let (code,state)=code.trim().split_once('#').unwrap_or((code.trim(),""));
    if code.is_empty() || code.len()>8192 || state.len()>8192 {return Err(invalid("Invalid Claude authorization code"));}
    let proc={
        let mut login=host.login.lock().await;
        let entry=login.as_mut().filter(|v|v.id==id && v.state=="pending" && !v.code_sent && v.started.elapsed()<LOGIN_TIMEOUT)
            .ok_or_else(||invalid("Claude login is expired, completed or already submitted"))?;
        if let Some(expected) = entry.expected_state.as_deref() {
            if state.is_empty() || !state_matches_constant_time(expected, state) {
                return Err(invalid("Claude OAuth state mismatch"));
            }
        }
        entry.code_sent=true;
        entry.proc.clone().ok_or_else(||invalid("Claude login process missing"))?
    };
    managed_request(&proc,host.shutdown.clone(),json!({"subtype":"claude_oauth_callback","authorizationCode":code,"state":state}),Duration::from_secs(60)).await?;
    let login=host.login.lock().await;
    let entry=login.as_ref().filter(|v|v.id==id).ok_or_else(||invalid("Claude login changed"))?;
    Ok(json!({"success":true,"login":entry.value()}))
}

async fn login_code(State(host):State<ControlHost>,Path(id):Path<u64>,Json(req):Json<LoginCode>)->Response {
    match tokio::spawn(submit_code(host,id,req.code)).await {
        Ok(Ok(v))=>response(StatusCode::OK,v),
        Ok(Err(e))=>fail(StatusCode::CONFLICT,&e.to_string()),
        _=>fail(StatusCode::CONFLICT,"Claude login callback stopped"),
    }
}

async fn login_cancel(State(host):State<ControlHost>,Path(id):Path<u64>)->Response {
    let proc={
        let mut login=host.login.lock().await;
        let Some(entry)=login.as_mut().filter(|v|v.id==id && v.state=="pending") else {
            return fail(StatusCode::CONFLICT,"Claude login is not pending");
        };
        entry.state="cancelled";entry.manual.clear();entry.automatic.clear();
        let Some(proc)=entry.proc.clone() else {return fail(StatusCode::CONFLICT,"Claude login process missing");};
        proc
    };
    match proc.stop().await {
        Ok(())=>response(StatusCode::OK,json!({"success":true})),
        Err(_)=>fail(StatusCode::CONFLICT,"Claude login cleanup unconfirmed"),
    }
}

// Official non-interactive CLI commands. Bounded stdout, discarded stderr,
// actual native exit status, no model call or shell interpolation.
async fn cli(host:&ControlHost,plan:&Plan,args:&[&str],deadline:Duration)->io::Result<(i32,Vec<u8>)> {
    cli_with_input(host,plan,args,None,deadline).await
}
async fn cli_with_input(host:&ControlHost,plan:&Plan,args:&[&str],stdin:Option<Vec<u8>>,deadline:Duration)->io::Result<(i32,Vec<u8>)> {
    let frame=plan.frame(args)?;
    let record=plan.record()?;
    let (mut child,mut input,reader,mut errors)=launch_runtime(&host.core,&plan.cwd,&frame,record.as_deref()).await?;
    let drain=tokio::spawn(async move {
        let mut buf=[0u8;4096];
        while let Ok(n)=errors.read(&mut buf).await {if n==0 {break;}}
    });
    let mut bounded=reader.take(1024*1024+1);
    let mut bytes=Vec::new();
    let result=tokio::select! {
        result=timeout(deadline,async {
            let write=async move {
                if let Some(data)=stdin { input.write_all(&data).await?; }
                input.shutdown().await?;
                Ok::<(),io::Error>(())
            };
            let read=async { bounded.read_to_end(&mut bytes).await.map(|_|()) };
            tokio::try_join!(write,read)?;
            if bytes.len()>1024*1024 {return Err(invalid("Claude command output too large"));}
            child.wait().await?.code().ok_or_else(||invalid("Claude command terminated by signal"))
        })=>result.map_err(|_|invalid("Claude command timed out")).and_then(|r|r),
        _=crate::wait_for_shutdown(host.shutdown.clone())=>Err(invalid("Bridge stopping")),
    };
    drop(bounded);
    if result.is_err() {
        if let Err(error)=terminate(&mut child).await {host.fail_closed();drain.abort();return Err(error);}
    }
    drain.abort();
    result.map(|code|(code,bytes))
}

async fn status_query(host:ControlHost,plan:Plan,include_version:bool)->io::Result<Value> {
    let _permit=host.query_gate.clone().try_acquire_owned().map_err(|_|invalid("Claude management busy"))?;
    if *host.shutdown.borrow() {return Err(invalid("Bridge stopping"));}
    if plan.execution_id.is_some(){return Err(invalid("Use separate supervised status commands for Linux"));}
    let (auth,version)=if include_version {
        let (auth,version)=tokio::join!(
            cli(&host,&plan,&["auth","status"],Duration::from_secs(20)),
            cli(&host,&plan,&["--version"],Duration::from_secs(15)));
        (auth,Some(version))
    } else {
        (cli(&host,&plan,&["auth","status"],Duration::from_secs(20)).await,None)
    };
    status_payload(auth,version)
}

// Native auth confirms that the executable ran. A requested version is independent metadata.
fn status_payload(auth:io::Result<(i32,Vec<u8>)>,version:Option<io::Result<(i32,Vec<u8>)>>)->io::Result<Value> {
    let (code,out)=auth?;
    if !matches!(code,0|1) {return Err(invalid("Claude authentication status failed"));}
    let auth:Value=serde_json::from_slice(&out)?;
    if !auth.is_object() {return Err(invalid("Invalid Claude authentication status"));}
    let mut result=json!({"success":true,"installed":true,"auth":auth});
    if let Some(version)=version {
        match version.and_then(|(code,out)| {
            if code!=0 {return Err(invalid("Claude version probe failed"));}
            let text=std::str::from_utf8(&out).map_err(|_|invalid("Invalid Claude version output"))?.trim();
            if text.is_empty() || text.len()>512 {return Err(invalid("Invalid Claude version output"));}
            Ok(text.to_owned())
        }) {
            Ok(text)=>result["version"]=json!(text),
            Err(error)=>result["version_error"]=json!(error.to_string()),
        }
    }
    Ok(result)
}

pub(crate) fn supervised_status_payload(raw: &Value) -> io::Result<Value> {
    let installed=raw["installed"].as_bool().ok_or_else(|| invalid("Missing supervised Claude status"))?;
    if !installed {
        return Ok(json!({"success":true,"installed":false,"error":raw["error"]}));
    }
    fn command(value:&Value)->io::Result<(i32,Vec<u8>)>{
        let code=value["exitCode"].as_i64().and_then(|n|i32::try_from(n).ok()).ok_or_else(||invalid("Missing native command exit code"))?;
        let output=value["output"].as_str().ok_or_else(||invalid("Missing native command output"))?;
        Ok((code,output.as_bytes().to_vec()))
    }
    let version=if let Some(result)=raw.get("versionResult") {Some(command(result))}
        else {raw["versionError"].as_str().map(|error|Err(io::Error::other(error.to_owned())))};
    let mut result=status_payload(command(&raw["authResult"]),version)?;
    if let Some(path)=raw["bin_path"].as_str(){result["bin_path"]=json!(path);}
    Ok(result)
}

async fn status_response(host:ControlHost,plan:Plan)->Response {
    match tokio::spawn(status_query(host,plan,true)).await {
        Ok(Ok(v))=>response(StatusCode::OK,v),
        Ok(Err(e))=>fail(StatusCode::CONFLICT,&e.to_string()),
        _=>fail(StatusCode::CONFLICT,"Claude status query stopped"),
    }
}

async fn status_route(State(host):State<ControlHost>,Json(body):Json<Value>)->Response {
    if let Some(raw)=body.get("supervised") {
        return match supervised_status_payload(raw) {
            Ok(value)=>response(StatusCode::OK,value),
            Err(error)=>fail(StatusCode::CONFLICT,&error.to_string()),
        };
    }
    match Plan::from_value(&body) {
        Ok(plan)=>status_response(host,plan).await,
        Err(error)=>fail(StatusCode::CONFLICT,&error.to_string()),
    }
}

async fn logout_route(State(host):State<ControlHost>,Json(plan):Json<Plan>)->Response {
    let result=tokio::spawn(async move {
        host.logout(plan).await
    }).await;
    match result {
        Ok(Ok(v))=>response(StatusCode::OK,v),
        Ok(Err(e))=>fail(StatusCode::CONFLICT,&e.to_string()),
        _=>fail(StatusCode::CONFLICT,"Claude logout stopped"),
    }
}

// Definitively reject a late start before releasing an unused Android ticket.
// All control subprocess admission is under the same semaphore. A registered
// record can never be sealed here; its supervisor must attest actual cleanup.
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Unstarted { execution_id:String }
async fn abandon_record(State(host):State<ControlHost>,Json(req):Json<Unstarted>)->Response {
    let result=(||{
        let _permit=host.query_gate.clone().try_acquire_owned().map_err(|_|invalid("Claude management busy"))?;
        let path=execution_record(&req.execution_id)?;
        use std::io::Write;
        use std::os::unix::fs::OpenOptionsExt;
        let mut marker=std::fs::OpenOptions::new().write(true).create_new(true).mode(0o600)
            .open(path.join("claude-unstarted"))?;
        marker.write_all(req.execution_id.as_bytes())?;
        marker.sync_all()?;
        std::fs::File::open(path)?.sync_all()?;
        Ok::<_,io::Error>(json!({"success":true,"unstarted":true,"execution_id":req.execution_id}))
    })();
    match result{Ok(v)=>response(StatusCode::OK,v),Err(e)=>fail(StatusCode::CONFLICT,&e.to_string())}
}
// Fixed Linux deployment: the phone supplies only a project path, never an
// Android execution plan, environment or executable.
#[derive(Deserialize)]
struct RemoteQuery { cwd: Option<PathBuf> }

pub(super) fn remote_plan(config: &super::remote::Config, cwd: Option<PathBuf>) -> io::Result<Plan> {
    Ok(Plan {
        argv_prefix: vec![config.binary.to_str().ok_or_else(||invalid("Invalid Claude executable path"))?.into()],
        cwd: config.directory(cwd.as_deref())?,
        env: config.env.clone(),
        execution_id: None,
        config_dir: None,
    })
}

async fn remote_status(State(host):State<ControlHost>, axum::Extension(config):axum::Extension<super::remote::Config>) -> Response {
    let plan = match remote_plan(&config, None) {
        Ok(plan) => plan, Err(_) => return fail(StatusCode::CONFLICT,"Invalid remote Claude plan"),
    };
    status_response(host,plan).await
}

async fn remote_query(State(host):State<ControlHost>, axum::Extension(config):axum::Extension<super::remote::Config>,
    Path(kind):Path<String>, Query(req):Query<RemoteQuery>) -> Response {
    if !matches!(kind.as_str(), "info"|"usage"|"mcp") {
        return fail(StatusCode::NOT_FOUND,"Unsupported Claude query");
    }
    let plan = match remote_plan(&config, req.cwd) {
        Ok(plan) => plan, Err(_) => return fail(StatusCode::CONFLICT,"Invalid remote Claude workspace"),
    };
    query_route(State(host), Path(kind), Json(plan)).await
}

async fn remote_logout(State(host):State<ControlHost>, axum::Extension(config):axum::Extension<super::remote::Config>) -> Response {
    let plan = match remote_plan(&config, None) {
        Ok(plan) => plan, Err(_) => return fail(StatusCode::CONFLICT,"Invalid remote Claude plan"),
    };
    logout_route(State(host), Json(plan)).await
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RemoteLoginStart { method:String }

async fn remote_login_start(State(host):State<ControlHost>, axum::Extension(config):axum::Extension<super::remote::Config>,
    Json(req):Json<RemoteLoginStart>) -> Response {
    let plan = match remote_plan(&config, None) {
        Ok(plan) => plan, Err(_) => return fail(StatusCode::CONFLICT,"Invalid remote Claude plan"),
    };
    login_start(State(host), Json(LoginStart {plan, method:req.method})).await
}

pub(super) fn remote_routes_with_host<S:Clone+Send+Sync+'static>(host:ControlHost,config:super::remote::Config)
    -> (Router<S>, Arc<Semaphore>) {
    let gate = host.gate.clone();
    let router = Router::new()
        .route("/api/claude/status",get(remote_status))
        .route("/api/claude/auth/logout",post(remote_logout))
        .route("/api/claude/auth/login",post(remote_login_start))
        .route("/api/claude/auth/login/{id}",get(login_state).delete(login_cancel))
        .route("/api/claude/auth/login/{id}/code",post(login_code))
        .route("/api/claude/{kind}",get(remote_query))
        .merge(config::remote_routes())
        .layer(DefaultBodyLimit::max(256*1024))
        .layer(axum::Extension(config))
        .with_state(host);
    (router, gate)
}

pub(super) fn routes_with_host<S:Clone+Send+Sync+'static>(host:ControlHost)->Router<S> {
    Router::new()
        .route("/api/local/claude/control/status",post(status_route))
        .route("/api/local/claude/control/query/{kind}",post(query_route))
        .route("/api/local/claude/control/abandon-record",post(abandon_record))
        .route("/api/local/claude/control/logout",post(logout_route))
        .route("/api/local/claude/control/login",post(login_start))
        .route("/api/local/claude/control/login/{id}",get(login_state).delete(login_cancel))
        .route("/api/local/claude/control/login/{id}/code",post(login_code))
        .route("/api/local/claude/control/login/{id}/cancel",post(login_cancel))
        .merge(config::routes())
        .layer(DefaultBodyLimit::max(256*1024))
        .with_state(host)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn auth_receipt_is_independent_of_optional_version_probe() {
        let auth=|| Ok((0,br#"{"loggedIn":true}"#.to_vec()));
        let only_auth=status_payload(auth(),None).unwrap();
        assert_eq!(only_auth["auth"]["loggedIn"],true);
        assert!(only_auth.get("version").is_none());
        let explicit=status_payload(auth(),Some(Ok((0,b" 2.1.200 (Claude Code)\n".to_vec())))).unwrap();
        assert_eq!(explicit["version"],"2.1.200 (Claude Code)");
        for invalid_version in [Ok((1,vec![])),Ok((0,vec![b'a';513])),Ok((0,vec![0xff])),Err(invalid("version unavailable"))] {
            let result=status_payload(auth(),Some(invalid_version)).unwrap();
            assert_eq!(result["auth"]["loggedIn"],true);
            assert!(result.get("version").is_none());
            assert!(result["version_error"].is_string());
        }
        let signed_out=status_payload(Ok((1,br#"{"loggedIn":false}"#.to_vec())),None).unwrap();
        assert_eq!(signed_out["auth"]["loggedIn"],false);
    }

    #[test]
    fn supervised_host_receipt_uses_the_same_native_status_parser() {
        let raw=json!({"installed":true,"bin_path":"/native/claude",
            "authResult":{"exitCode":1,"output":"{\"loggedIn\":false}"},
            "versionResult":{"exitCode":0,"output":" 2.1.200 \n"}});
        let status=supervised_status_payload(&raw).unwrap();
        assert_eq!(status["auth"]["loggedIn"],false);
        assert_eq!(status["version"],"2.1.200");
        assert_eq!(status["bin_path"],"/native/claude");
        let mut invalid_auth=raw.clone(); invalid_auth["authResult"]["exitCode"]=json!(2);
        assert!(supervised_status_payload(&invalid_auth).is_err());
        let mut invalid_version=raw; invalid_version["versionResult"]["output"]=json!("x".repeat(513));
        let status=supervised_status_payload(&invalid_version).unwrap();
        assert!(status["version_error"].is_string());
        assert_eq!(status["auth"]["loggedIn"],false);
        assert_eq!(supervised_status_payload(&json!({"installed":false})).unwrap()["installed"],false);
    }

    #[test]
    fn projected_default_mode_matches_the_mode_used_by_native_launch() {
        let dir=tempfile::tempdir().unwrap();
        for (configured, effective) in [("plan","plan"),("auto","auto"),("bypassPermissions","bypassPermissions")] {
            std::fs::write(dir.path().join("settings.json"),json!({"permissions":{"defaultMode":configured}}).to_string()).unwrap();
            assert_eq!(default_permission_mode(dir.path()).unwrap(), effective);
        }
    }

    #[test]
    fn valid_version_cannot_rescue_failed_native_auth() {
        for bad_auth in [Ok((2,br#"{"loggedIn":true}"#.to_vec())),Ok((0,b"invalid json".to_vec())),Ok((0,b"[]".to_vec())),Err(invalid("auth unavailable"))] {
            assert!(status_payload(bad_auth,Some(Ok((0,b"2.1.200".to_vec())))).is_err());
        }
    }

    #[test]
    fn native_usage_receipt_requires_measured_windows_and_uses_the_initializing_account() {
        let init = json!({"account":{"email":"owner@example.test","organization":"Team"}});
        let observation = json!({
            "rate_limits": {
                "five_hour":{"utilization":25.0,"resets_at":"2026-12-23T00:00:00Z"},
                "seven_day":{"utilization":0.0},
                "seven_day_opus":{"utilization":60.0}
            }
        });
        let receipt = native_usage_receipt(&init, observation.clone()).unwrap();
        assert_eq!(receipt["success"], true);
        assert_eq!(receipt["quotaAccount"], "owner@example.test");
        assert_eq!(receipt["quotaOrganization"], "Team");
        assert_eq!(receipt["usage"]["quotaGroups"][0]["id"], "all");
        assert_eq!(receipt["usage"]["quotaGroups"][0]["fiveHour"]["remaining"], 0.75);
        assert_eq!(receipt["usage"]["quotaGroups"][0]["weekly"][0]["remaining"], 1.0);
        assert_eq!(receipt["usage"]["quotaGroups"][1]["id"], "model:opus");
        assert_eq!(receipt["usage"]["quotaGroups"][1]["weekly"][0]["remaining"], 0.4);
    }

    #[test]
    fn native_usage_receipt_keeps_unknown_and_confirmed_empty_distinct() {
        let observation = json!({"rate_limits":{"five_hour":{"utilization":25.0}}});
        let unowned = native_usage_receipt(&json!({"account":{}}), observation).unwrap();
        assert!(unowned["quotaAccount"].is_null());
        assert!(unowned["usage"]["quotaGroups"].is_null());
        let known = json!({"account":{"email":"owner@example.test"}});
        let empty = native_usage_receipt(&known, json!({"rate_limits":{"five_hour":{}}})).unwrap();
        assert_eq!(empty["usage"]["quotaGroups"], json!([]));
        assert!(native_usage_receipt(&known, Value::Null).is_err());
    }

    #[tokio::test]
    async fn executor_switch_cancels_only_the_owning_login_without_logout() {
        let (_shutdown, shutdown) = watch::channel(false);
        let host = ControlHost::new(PathBuf::from("/unused-runtime-core"), shutdown);
        let (proc, mut stopped, reaped) = super::super::runtime_stop::test_instance(Some("app:linux:debian"), 1);
        *host.login.lock().await = Some(Login {
            id: 2, method: "claudeai".into(), proc: Some(proc.clone()), state: "pending",
            error: None, manual: "fixture".into(), automatic: String::new(),
            expected_state: None, started: Instant::now(), code_sent: false,
        });
        assert!(!host.stop_login_for_runtime("app:linux:ubuntu").await.unwrap());
        assert!(!*proc.stop.borrow());
        let waiter = tokio::spawn({
            let host = host.clone();
            async move { host.stop_login_for_runtime("app:linux:debian").await }
        });
        stopped.wait_for(|value| *value).await.unwrap();
        assert!(!waiter.is_finished());
        reaped.send_replace(true);
        assert!(waiter.await.unwrap().unwrap());
        let state = host.login.lock().await;
        assert_eq!(state.as_ref().unwrap().state, "cancelled");
        assert!(state.as_ref().unwrap().manual.is_empty());
    }

    #[test]
    fn only_native_https_login_origins() {
        assert!(oauth_url(&json!("https://claude.ai/oauth/authorize?state=x")).is_ok());
        assert!(oauth_url(&json!("https://claude.ai.evil.invalid/oauth")).is_err());
        assert!(oauth_url(&json!("http://claude.ai/oauth")).is_err());
    }
}
