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
#[allow(dead_code)]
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
