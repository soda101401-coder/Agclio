//! Native event projection and shared attachment path mapping. No tool/task executor.
use super::*;
use std::os::unix::fs::OpenOptionsExt;

const MAX_TASKS:usize=256;
const MAX_PENDING_BYTES:usize=2*1024*1024;
const MAX_CONTEXT_BYTES:usize=512*1024;
const MAX_RESULT_BYTES:usize=256*1024;

fn small(value:&Value,limit:usize)->Option<Value> {
    serde_json::to_vec(value).ok().filter(|v|v.len()<=limit).map(|_|value.clone())
}
fn selected(value:&Value,keys:&[&str])->Value {
    Value::Object(keys.iter().filter_map(|k|value.get(*k).map(|v|((*k).to_owned(),v.clone()))).collect())
}
fn identity(value:&Value)->Option<&str> {
    value.as_str().filter(|s|!s.is_empty()&&s.len()<=512)
}
fn terminal(status:&str)->bool {
    matches!(status,"completed"|"failed"|"stopped"|"killed"|"cancelled"|"canceled"|"error")
}

#[derive(Default)]
pub(super) struct Feedback {
    pending:BTreeMap<String,(usize,Value)>,
    pending_bytes:usize,
    tasks:BTreeMap<String,Value>,
    task_overflow:bool,
    last_result:Option<Value>,
    last_context:Option<Value>,
    rate_limit:Option<Value>,
    revision:u64,
}
impl Feedback {
    pub(super) fn pending_insert(&mut self,id:&str,v:&Value)->io::Result<()> {
        let bytes=serde_json::to_vec(v)?.len();
        if bytes>MAX_PENDING_BYTES.saturating_sub(self.pending_bytes) {
            return Err(invalid("Claude pending callback snapshot exceeds limit"));
        }
        self.pending.insert(id.to_owned(),(bytes,v.clone()));
        self.pending_bytes+=bytes;
        self.revision=self.revision.wrapping_add(1);
        Ok(())
    }
    pub(super) fn pending_remove(&mut self,id:&str) {
        if let Some((bytes,_))=self.pending.remove(id) {
            self.pending_bytes-=bytes;
            self.revision=self.revision.wrapping_add(1);
        }
    }
    pub(super) fn response(&mut self,kind:&str,v:&Value) {
        let body=&v["response"];
        if kind=="get_context_usage"&&body["subtype"]=="success" {
            // Preserve native units/categories, including explicit zero/null; never
            // compute a guessed context window or sum partial stream counters.
            self.last_context=small(&body["response"],MAX_CONTEXT_BYTES).filter(Value::is_object);
            self.revision=self.revision.wrapping_add(1);
        }
    }
    pub(super) fn observe(&mut self,v:&Value) {
        match v["type"].as_str() {
            Some("result")=>{
                self.last_result=small(&selected(v,&["uuid","session_id","subtype","is_error","api_error_status","usage","modelUsage","total_cost_usd","duration_ms","duration_api_ms","num_turns","stop_reason"]),MAX_RESULT_BYTES);
                self.revision=self.revision.wrapping_add(1);
            }
            Some("rate_limit_event")=>{
                self.rate_limit=small(&selected(v,&["rate_limit_info","rateLimitInfo","session_id"]),64*1024);
                self.revision=self.revision.wrapping_add(1);
            }
            Some("system") if matches!(v["subtype"].as_str(),Some("task_started"|"task_progress"|"task_updated"|"task_notification"))=>self.task(v),
            _=>{}
        }
    }
    fn task(&mut self,v:&Value) {
        let Some(id)=identity(&v["task_id"]) else {return};
        if !self.tasks.contains_key(id) && self.tasks.len()>=MAX_TASKS {
            self.task_overflow=true;
            self.revision=self.revision.wrapping_add(1);
            return;
        }
        let mut current=self.tasks.get(id).cloned().unwrap_or_else(||json!({"task_id":id,"status":"unknown"}));
        let old_terminal=current["status"].as_str().is_some_and(terminal);
        let fields=selected(v,&["task_id","parent_task_id","tool_use_id","task_type","agent_type","description","summary","usage","last_tool_name","output_file"]);
        if let Some(fields)=small(&fields,16*1024).and_then(|v|v.as_object().cloned()) {
            for (k,val) in fields {current[k.as_str()]=val;}
        }
        let event=v["subtype"].as_str().unwrap_or("");
        if !old_terminal {
            if let Some(status)=identity(&v["status"]) {
                current["status"]=json!(status);
            } else if event=="task_started" || event=="task_progress" {
                current["status"]=json!("running");
            }
        }
        current["last_event"]=json!(event);
        self.tasks.insert(id.to_owned(),current);
        self.revision=self.revision.wrapping_add(1);
    }
    pub(super) fn close(&mut self) {
        self.pending.clear(); self.pending_bytes=0;
        for v in self.tasks.values_mut() {
            if !v["status"].as_str().is_some_and(terminal) {
                let status=v["status"].clone();
                v["last_native_status"]=status;
                v["status"]=json!("unknown");
            }
        }
        self.revision=self.revision.wrapping_add(1);
    }
    pub(super) fn snapshot(&self,live:bool)->Value {
        json!({"revision":self.revision,"live":live,"pendingCallbacks":self.pending.values().map(|(_,v)|v).collect::<Vec<_>>(),
            "tasks":self.tasks.values().collect::<Vec<_>>(),"taskOverflow":self.task_overflow,
            "lastResult":self.last_result,"lastContext":self.last_context,"rateLimit":self.rate_limit})
    }
}

// The Android runtime owns staging and supplies the host/guest mapping of
// a pre-created session directory. Public FS streaming uploads already exist;
// do not implement another base64 uploader or infer guest paths from host paths.
#[derive(Clone,Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct AttachmentMapping { host_dir:PathBuf, guest_dir:PathBuf }
impl AttachmentMapping {
    pub(super) fn guest_path(&self,id:&str)->io::Result<String> {
        if !valid_session(id)||!self.host_dir.is_absolute()||!self.guest_dir.is_absolute()
            ||self.host_dir.file_name().and_then(|v|v.to_str())!=Some(id)
            ||self.guest_dir.file_name().and_then(|v|v.to_str())!=Some(id)
            ||self.guest_dir.components().any(|c|matches!(c,std::path::Component::ParentDir)) {
            return Err(invalid("Invalid Claude session attachment mapping"));
        }
        let dir=std::fs::OpenOptions::new().read(true).custom_flags(libc::O_DIRECTORY|libc::O_NOFOLLOW).open(&self.host_dir)?;
        if !dir.metadata()?.is_dir(){return Err(invalid("Claude attachment directory missing"));}
        self.guest_dir.to_str().map(str::to_owned).filter(|s|!s.contains('\0')).ok_or_else(||invalid("Invalid guest attachment path"))
    }
    fn resolve(&self,id:&str,name:&str)->io::Result<Value> {
        use std::os::fd::{AsRawFd,FromRawFd};
        let guest=self.guest_path(id)?;
        if name.is_empty()||name.len()>255||name=="."||name==".."||name.contains('/')||name.contains('\\')||name.contains('\0') {
            return Err(invalid("Invalid Claude attachment name"));
        }
        let dir=std::fs::OpenOptions::new().read(true).custom_flags(libc::O_DIRECTORY|libc::O_NOFOLLOW).open(&self.host_dir)?;
        let entry=std::ffi::CString::new(name)?;
        let fd=unsafe{libc::openat(dir.as_raw_fd(),entry.as_ptr(),libc::O_RDONLY|libc::O_NONBLOCK|libc::O_NOFOLLOW|libc::O_CLOEXEC)};
        if fd<0{return Err(io::Error::last_os_error());}
        let f=unsafe{std::fs::File::from_raw_fd(fd)};
        let m=f.metadata()?;
        if !m.is_file(){return Err(invalid("Claude attachment is not a regular file"));}
        Ok(json!({"success":true,"name":name,"path":PathBuf::from(guest).join(name),"size":m.len()}))
    }
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct AttachmentRequest { generation:u64,name:String }
async fn attachment(State(host):State<Host>,Path(id):Path<String>,Json(req):Json<AttachmentRequest>)->Response {
    let Some(instance)=host.instance(&id,req.generation).await else {return fail(StatusCode::CONFLICT,"Claude generation changed");};
    let Some(mapping)=instance.attachments else{return fail(StatusCode::CONFLICT,"Claude attachment mapping absent");};
    match tokio::task::spawn_blocking(move||mapping.resolve(&id,&req.name)).await {
        Ok(Ok(v))=>response(StatusCode::OK,v),
        _=>fail(StatusCode::CONFLICT,"Claude staged attachment unavailable"),
    }
}
#[derive(Deserialize)]
struct FeedbackQuery {generation:u64}
async fn snapshot(State(host):State<Host>,Path(id):Path<String>,Query(req):Query<FeedbackQuery>)->Response {
    let Some(instance)=host.instance(&id,req.generation).await else {return fail(StatusCode::CONFLICT,"Claude generation changed");};
    let stream=instance.stream.lock().await;
    response(StatusCode::OK,json!({"success":true,"generation":instance.generation,"feedback":stream.feedback.snapshot(stream.live)}))
}

// Explicit native control requests use the same session writer and event
// response correlation as Android. No process signal or secondary executor
// for stop_task. No auto-retry or assumed completion.
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct LiveRequest {
    generation:u64,
    #[serde(default)] task_id:Option<String>,
    #[serde(default)] detail:Option<String>,
    #[serde(default)] user_message_id:Option<String>,
}
async fn native_control(State(host):State<Host>,Path((id,action)):Path<(String,String)>,Json(req):Json<LiveRequest>)->Response {
    let Some(instance)=host.instance(&id,req.generation).await else{return fail(StatusCode::CONFLICT,"Claude generation changed");};
    let body=match action.as_str() {
        "context"=>{
            let detail=req.detail.as_deref().unwrap_or("summary");
            if !matches!(detail,"summary"|"full"){return fail(StatusCode::BAD_REQUEST,"Invalid context detail");}
            json!({"subtype":"get_context_usage","detail":detail})
        }
        "stop-task"=>{
            let Some(task)=req.task_id.as_deref().filter(|s|!s.is_empty()&&s.len()<=512) else{return fail(StatusCode::BAD_REQUEST,"Task identity required");};
            let stream=instance.stream.lock().await;
            if !stream.feedback.tasks.contains_key(task){return fail(StatusCode::CONFLICT,"Task not observed in this generation");}
            json!({"subtype":"stop_task","task_id":task})
        }
        "rewind-preview"=>{
            let Some(uuid)=req.user_message_id.as_deref().filter(|s|valid_session(s)) else{return fail(StatusCode::BAD_REQUEST,"Message UUID required");};
            json!({"subtype":"rewind_files","user_message_id":uuid,"dry_run":true})
        }
        _=>return fail(StatusCode::NOT_FOUND,"Unknown Claude live control operation"),
    };
    let request_id=format!("bridge_{}",generation());
    let frame=json!({"type":"control_request","request_id":request_id,"request":body});
    match tokio::spawn(async move{instance.send(frame).await}).await {
        Ok(Ok(()))=>response(StatusCode::OK,json!({"success":true,"written":true,"request_id":request_id,"completed":false})),
        Ok(Err(e))=>fail(StatusCode::CONFLICT,&e.to_string()),
        _=>fail(StatusCode::CONFLICT,"Claude control write outcome unknown"),
    }
}
pub(super) fn routes()->Router<Host> {
    Router::new()
        .route("/api/local/claude/{id}/feedback",get(snapshot))
        .route("/api/local/claude/{id}/attachment",post(attachment))
        .route("/api/local/claude/{id}/control/{action}",post(native_control))
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn result_does_not_finish_background_task() {
        let mut s=Feedback::default();
        s.observe(&json!({"type":"system","subtype":"task_started","task_id":"a"}));
        s.observe(&json!({"type":"result","usage":{"input_tokens":12}}));
        assert_eq!(s.tasks["a"]["status"],"running");
        s.observe(&json!({"type":"system","subtype":"task_notification","task_id":"a","status":"completed"}));
        s.observe(&json!({"type":"system","subtype":"task_progress","task_id":"a"}));
        assert_eq!(s.tasks["a"]["status"],"completed");
    }
    #[test]
    fn cancellation_removes_pending_snapshot() {
        let mut f=Feedback::default();
        f.pending_insert("x",&json!({"type":"control_request","request_id":"x"})).unwrap();
        f.pending_remove("x");
        assert!(f.pending.is_empty());assert_eq!(f.pending_bytes,0);
    }
}
