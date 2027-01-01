//! Built-in component install ownership and durable last-result receipts.
use super::{ComponentsState, install_tool_version, is_sdk_package, is_valid_segment, known_tool, versioned_tool};
use super::{http::invalid_body, store::Store};
#[path = "jobs_sqlite.rs"]
mod sqlite;
use axum::{
    extract::{rejection::JsonRejection, Path as AxumPath, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
    Json,
};
use serde::{Deserialize, Serialize};
use std::{collections::HashMap, io, path::PathBuf, time::{Duration, SystemTime, UNIX_EPOCH}};
use tokio::sync::watch;

const JOB_LOG_BYTES: usize = 64 * 1024;

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
struct ComponentJob {
    id: String,
    tool: String,
    action: String,
    running: bool,
    exit_code: Option<i32>,
    downloaded_bytes: Option<u64>,
    total_bytes: Option<u64>,
    #[serde(default)]
    part: usize,
    #[serde(default)]
    parts: usize,
    version: Option<String>,
    requested_version: Option<String>,
    extracting: bool,
    log: String,
}

impl ComponentJob {
    fn append_log(&mut self, line: &str) {
        if !self.log.is_empty() { self.log.push('\n'); }
        self.log.push_str(line);
        if self.log.len() > JOB_LOG_BYTES {
            let mut start = self.log.len() - JOB_LOG_BYTES;
            while !self.log.is_char_boundary(start) { start += 1; }
            self.log.drain(..start);
        }
    }

    fn output(&mut self, line: &str) {
        if let Some(data) = line.strip_prefix("AGCLIO_DOWNLOAD_PART ") {
            let mut counts = data.split_whitespace().map(str::parse::<usize>);
            if let (Some(Ok(part)), Some(Ok(parts))) = (counts.next(), counts.next()) {
                if (1..=parts).contains(&part) {
                    self.part = part;
                    self.parts = parts;
                    self.downloaded_bytes = None;
                    self.total_bytes = None;
                    self.extracting = false;
                    return;
                }
            }
        }
        if let Some(data) = line.strip_prefix("AGCLIO_DOWNLOAD_BYTES ") {
            let mut parts = data.split_whitespace();
            if let Some(bytes) = parts.next().and_then(|value| value.parse().ok()) {
                self.downloaded_bytes = Some(bytes);
                self.total_bytes = parts.next().and_then(|value| value.parse().ok()).filter(|&total| total > 0);
                self.extracting = false;
                return;
            }
        }
        if line.to_ascii_lowercase().contains("extracting") { self.extracting = true; }
        self.append_log(line);
    }
}

pub(super) struct JobEntry {
    state: watch::Sender<ComponentJob>,
    stop: watch::Sender<bool>,
}

impl JobEntry {
    fn new(job: ComponentJob) -> Self {
        Self { state: watch::channel(job).0, stop: watch::channel(false).0 }
    }
}

fn persist(store:&Store,job:&ComponentJob)->io::Result<()> {
    sqlite::save_publisher(store,job)
}

pub(super) fn restore(store:&Store)->HashMap<String,JobEntry>{
    let saved=match sqlite::publishers(store){
        Ok(rows)=>rows,
        Err(error)=>{eprintln!("agclio: component receipts unavailable: {error}");return HashMap::new();}
    };
    saved.into_iter().map(|mut job|{
        if job.running{
            job.running=false;
            job.exit_code=Some(1);
            job.extracting=false;
            job.append_log("Component installation was interrupted by Rust host shutdown. Retry explicitly.");
            if let Err(error)=persist(store,&job){job.append_log(&format!("Unable to save interrupted receipt: {error}"));}
        }
        (job.tool.clone(),JobEntry::new(job))
    }).collect()
}

// Scoped native deployment receipt in the same components job store. Global publisher jobs and environment activation are distinct facts.
#[derive(Deserialize,Clone)]#[serde(rename_all="camelCase")]pub(super) struct DeploymentScope{pub runtime_id:String,pub operation_id:String,pub verify_execution:bool}
#[derive(Deserialize,Serialize,Clone)]#[serde(rename_all="camelCase")]pub(super) struct DeploymentReceipt{#[serde(flatten)]job:ComponentJob,runtime_id:String,home:PathBuf,imported:Option<serde_json::Value>,execution_verified:bool,verification_pending:bool,activation_pending:bool}
fn deployment_path(store:&Store,runtime:&str,tool:&str)->PathBuf{use sha2::{Sha256,Digest};let key=hex::encode(Sha256::digest(runtime.as_bytes()));store.root.join("install-jobs-v1").join(format!("env-{key}-{tool}.json"))}
fn valid_scope(runtime:&str,tool:&str,id:&str)->bool{super::is_cli_tool(tool)&&runtime.len()<=128&&(runtime.starts_with("app:linux:")||runtime=="app:termux")&&id.len()<=128&&!id.is_empty()&&id.bytes().all(|b|b.is_ascii_alphanumeric()||b==b'-')}
impl DeploymentReceipt{
 pub(super) fn start(store:&Store,tool:&str,scope:&DeploymentScope,home:PathBuf,action:&str,version:Option<String>)->io::Result<Self>{if !valid_scope(&scope.runtime_id,tool,&scope.operation_id){return Err(io::Error::other("Invalid environment job scope"));}let job=ComponentJob{id:scope.operation_id.clone(),tool:tool.into(),action:action.into(),running:true,exit_code:None,downloaded_bytes:None,total_bytes:None,part:0,parts:0,version:None,requested_version:version,extracting:false,log:String::new()};let r=Self{job,runtime_id:scope.runtime_id.clone(),home,imported:None,execution_verified:false,verification_pending:scope.verify_execution,activation_pending:false};r.save(store)?;Ok(r)}
 fn save(&self,store:&Store)->io::Result<()>{sqlite::save_deployment(store,self)}
 pub(super) fn output(&mut self,line:&str){if let Some(v)=line.strip_prefix("AGCLIO_CLI_VERSION "){self.job.version=Some(v.to_owned());}self.job.output(line);}
 pub(super) fn finish(&mut self,store:&Store,result:Result<serde_json::Value,&str>)->io::Result<()>{
 if result.as_ref().is_ok_and(|value|value["activated"]==true){
     crate::session_runtime::inventory_receipt::record_component_activation(&store.root,&self.job.tool,&self.runtime_id,&self.job.id)?;
 }
 self.job.running=false;self.job.extracting=false;match result{Ok(value)=>{let missing=value["missing"]==true;self.job.exit_code=Some(if missing{1}else{0});self.job.version=value["version"].as_str().map(str::to_owned).or(self.job.version.take());self.activation_pending=self.job.tool=="agy"&&value["activated"]==true;self.verification_pending&=!missing&&value["existing"]!=true;self.imported=Some(value);},Err(error)=>{self.job.exit_code=Some(1);self.job.append_log(error);self.verification_pending=false;}}self.save(store)}
 fn projection(&self)->serde_json::Value{let mut v=serde_json::to_value(self).unwrap_or_default();if let Some(o)=v.as_object_mut(){o.remove("home");}v}
}
pub(super) fn deployment_list(store:&Store)->io::Result<serde_json::Value>{
    let mut rows=Vec::new();
    for mut r in sqlite::deployments(store)?{
        if r.job.running {
            // SQLite never substitutes for the existing native execution lease.
            if let Ok(_lease)=super::ToolWorkspace::lock_deployment(store,&r.job.tool,&r.home){
                if let Some(latest)=sqlite::deployment(store,&r.runtime_id,&r.job.tool)?{r=latest;}
                if r.job.running{
                    r.job.running=false;r.job.exit_code=Some(1);r.verification_pending=false;r.job.extracting=false;
                    r.job.append_log("Native deployment owner exited without a terminal receipt; retry explicitly.");
                    r.save(store)?;
                }
            }
        }
        rows.push(r.projection());
    }
    Ok(serde_json::json!({"jobs":rows,"migrationIssues":sqlite::migration_issues(store)?}))
}
pub(super) fn deployment_attest(store:&Store,v:&serde_json::Value)->io::Result<serde_json::Value>{
    let runtime=v["runtimeId"].as_str().unwrap_or("");
    let tool=v["tool"].as_str().unwrap_or("");
    let id=v["operationId"].as_str().unwrap_or("");
    if !valid_scope(runtime,tool,id){return Err(io::Error::other("Invalid environment job receipt"));}
    let mut r=sqlite::deployment(store,runtime,tool)?.ok_or_else(||io::Error::other("Unknown environment job"))?;
    let _lease=super::ToolWorkspace::lock_deployment(store,tool,&r.home)?;
    r=sqlite::deployment(store,runtime,tool)?.ok_or_else(||io::Error::other("Unknown environment job"))?;
    if r.job.id!=id||r.job.running{return Err(io::Error::other("Environment job owner changed"));}
 if v["activationApplied"]==true{if tool!="agy"||!r.activation_pending{return Err(io::Error::other("No pending AGY activation"));}r.activation_pending=false;}
 else{if !r.verification_pending||r.job.exit_code!=Some(0){return Err(io::Error::other("No unconfirmed native execution"));}let exit=v["exitCode"].as_i64().and_then(|n|i32::try_from(n).ok()).ok_or_else(||io::Error::other("Missing native execution result"))?;let display=v["output"].as_str().unwrap_or("");r.execution_verified=exit==0&&!display.trim().is_empty();r.verification_pending=false;if !r.execution_verified{r.job.exit_code=Some(if exit==0{1}else{exit});}r.job.append_log(display);}
 r.save(store)?;Ok(r.projection())}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct InstallRequest {
    tool: String,
    #[serde(default)]
    action: Option<String>,
    #[serde(default)]
    version: Option<String>,
    #[serde(default)]
    accept_sdk_license: bool,
}

pub(super) async fn install(
    State(state): State<ComponentsState>,
    body: Result<Json<InstallRequest>, JsonRejection>,
) -> Response {
    let Json(req) = match body {
        Ok(body) => body,
        Err(error) => return invalid_body(error),
    };
    if !known_tool(&req.tool) {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"success": false, "error": "unknown tool"})),
        )
            .into_response();
    }
    let action = req.action.as_deref().unwrap_or("install");
    if !matches!(action, "install" | "update") {
        return (StatusCode::BAD_REQUEST,
            Json(serde_json::json!({"success": false, "error": "invalid component action"}))).into_response();
    }
    if is_sdk_package(&req.tool) && !req.accept_sdk_license {
        return (
            StatusCode::BAD_REQUEST,
            Json(serde_json::json!({
                "success": false,
                "error": "explicit Android SDK license acceptance required for Google packages",
            })),
        )
            .into_response();
    }
    if let Some(ref v) = req.version {
        if !versioned_tool(&req.tool) || !is_valid_segment(v) {
            return (
                StatusCode::BAD_REQUEST,
                Json(serde_json::json!({
                    "success": false,
                    "error": "invalid or unsupported tool version",
                })),
            )
                .into_response();
        }
    }

    let (initial, job_state, mut stop) = {
        let mut jobs = state.jobs.lock().unwrap_or_else(|e| e.into_inner());
        if jobs.get(&req.tool).is_some_and(|j| j.state.borrow().running) {
            return (StatusCode::CONFLICT, Json(serde_json::json!({
                "success": false, "error": "component operation already running",
            }))).into_response();
        }
        let job = ComponentJob {
            id: format!("{}-{}", std::process::id(), SystemTime::now()
                .duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos()),
            tool: req.tool.clone(), action: action.to_owned(),
            running: true, exit_code: None, downloaded_bytes: None, total_bytes: None, part: 0, parts: 0,
            version: req.version.clone(), requested_version: req.version, extracting: false, log: String::new(),
        };
        if let Err(error) = persist(&state.store, &job) {
            return (StatusCode::INTERNAL_SERVER_ERROR, Json(serde_json::json!({
                "success": false, "error": format!("Unable to record component installation: {error}"),
            }))).into_response();
        }
        let entry = JobEntry::new(job.clone());
        let worker = entry.state.clone();
        let stop = entry.stop.subscribe();
        jobs.insert(req.tool, entry);
        (job, worker, stop)
    };

    let store = state.store;
    let tool = initial.tool.clone();
    let requested = initial.requested_version.clone().unwrap_or_default();
    tokio::spawn(async move {
        // An observer is not the owner. Only the exact explicit cancel request can stop this job.
        let (exit, result) = tokio::select! {
            result = install_tool_version(&store, &tool, &requested, |line| {
                job_state.send_modify(|job| job.output(line));
            }) => (1, result),
            _ = async {
                if stop.wait_for(|requested| *requested).await.is_err() {
                    std::future::pending::<()>().await;
                }
            } => (130, Err("Component installation cancelled.".to_owned())),
        };
        let mut terminal = job_state.borrow().clone();
        terminal.running = false;
        terminal.extracting = false;
        match result {
            Ok(version) => { terminal.exit_code = Some(0); terminal.version = Some(version); }
            Err(error) => { terminal.exit_code = Some(exit); terminal.append_log(&error); }
        }
        if let Err(error) = persist(&store, &terminal) {
            terminal.append_log(&format!("Unable to save component installation receipt: {error}"));
        }
        job_state.send_replace(terminal);
    });

    Json(serde_json::json!({
        "success": true,
        "job": initial,
    }))
    .into_response()
}

pub(super) async fn list(State(state): State<ComponentsState>) -> Json<serde_json::Value> {
    let jobs = state.jobs.lock().unwrap_or_else(|e| e.into_inner());
    let list: Vec<ComponentJob> = jobs.values().map(|job| job.state.borrow().clone()).collect();
    Json(serde_json::json!({
        "success": true,
        "jobs": list,
    }))
}

#[derive(Deserialize, Default)]
pub(super) struct JobQuery {
    #[serde(default, alias = "waitMs")]
    wait_ms: u64,
    id: Option<String>,
}

pub(super) async fn observe(
    State(state): State<ComponentsState>,
    AxumPath(tool): AxumPath<String>,
    Query(query): Query<JobQuery>,
) -> Json<serde_json::Value> {
    let receiver = state.jobs.lock().unwrap_or_else(|e| e.into_inner())
        .get(&tool).map(|job| job.state.subscribe());
    let job = if let Some(mut receiver) = receiver {
        let initial = receiver.borrow_and_update().clone();
        if query.id.as_ref().is_some_and(|id| id != &initial.id) {
            None
        } else {
            if initial.running && query.wait_ms > 0 {
                let _ = tokio::time::timeout(Duration::from_millis(query.wait_ms.min(25_000)), receiver.changed()).await;
            }
            let snapshot = receiver.borrow().clone();
            Some(snapshot)
        }
    } else { None };
    Json(serde_json::json!({"success": true, "job": job}))
}



#[derive(Deserialize)]
pub(super) struct CancelRequest {
    id: String,
}

pub(super) async fn cancel(
    State(state): State<ComponentsState>,
    AxumPath(tool): AxumPath<String>,
    body: Result<Json<CancelRequest>, JsonRejection>,
) -> Response {
    let Json(request) = match body {
        Ok(request) => request,
        Err(error) => return invalid_body(error),
    };
    let jobs = state.jobs.lock().unwrap_or_else(|error| error.into_inner());
    let requested = jobs.get(&tool).is_some_and(|entry| {
        let job = entry.state.borrow();
        if !job.running || job.id != request.id { return false; }
        entry.stop.send_replace(true);
        true
    });
    Json(serde_json::json!({"success": true, "requested": requested})).into_response()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[tokio::test]
    async fn job_watch_returns_native_completion_and_never_follows_replacement() {
        let temp = tempfile::tempdir().unwrap();
        let state = ComponentsState::new(temp.path().to_path_buf(), true);
        let initial = ComponentJob {
            id: "original".into(), tool: "codex".into(), action: "install".into(),
            running: true, exit_code: None, downloaded_bytes: None, total_bytes: None, part: 0, parts: 0,
            version: None, requested_version: None, extracting: false, log: String::new(),
        };
        let entry = JobEntry::new(initial.clone());
        let sender = entry.state.clone();
        state.jobs.lock().unwrap().insert("codex".into(), entry);
        let follow = observe(State(state.clone()), AxumPath("codex".into()),
            Query(JobQuery { wait_ms: 1000, id: Some(initial.id.clone()) }));
        tokio::pin!(follow);
        tokio::select! {
            biased;
            _ = &mut follow => panic!("running job did not wait"),
            _ = tokio::task::yield_now() => {},
        }
        sender.send_modify(|job| {
            job.running = false;
            job.exit_code = Some(0);
            job.version = Some("1.2.3".into());
        });
        let mut replacement = initial;
        replacement.id = "replacement".into();
        state.jobs.lock().unwrap().insert("codex".into(), JobEntry::new(replacement));
        let completed = follow.await.0;
        assert_eq!(completed["job"]["id"], "original");
        assert_eq!(completed["job"]["exitCode"], 0);
        let missing = observe(State(state), AxumPath("codex".into()),
            Query(JobQuery { wait_ms: 1000, id: Some("original".into()) })).await.0;
        assert!(missing["job"].is_null());
    }


    fn fake_job(tool: &str, id: &str) -> ComponentJob {
        ComponentJob {
            id: id.to_owned(), tool: tool.to_owned(), action: "install".to_owned(), running: true,
            exit_code: None, downloaded_bytes: None, total_bytes: None, part: 0, parts: 0, version: None,
            requested_version: Some("1.2.3".to_owned()), extracting: false, log: String::new(),
        }
    }

    #[test]
    fn file_progress_resets_between_archives_and_stays_out_of_logs() {
        let mut job = fake_job("android-build-tools", "progress");
        job.output("AGCLIO_DOWNLOAD_PART 1 4");
        job.output("AGCLIO_DOWNLOAD_BYTES 100 100");
        job.output("Verified; extracting");
        assert!(job.extracting);
        job.output("AGCLIO_DOWNLOAD_PART 2 4");
        assert_eq!((job.part, job.parts), (2, 4));
        assert_eq!((job.downloaded_bytes, job.total_bytes), (None, None));
        assert!(!job.extracting);
        job.output("AGCLIO_DOWNLOAD_BYTES 12");
        assert_eq!((job.downloaded_bytes, job.total_bytes), (Some(12), None));
        assert_eq!(job.log, "Verified; extracting");
    }

    #[tokio::test]
    async fn component_receipts_restore_interrupted_and_terminal_jobs_without_relaunch() {
        let tmp = tempfile::tempdir().unwrap();
        let store = Store::new(tmp.path());
        let running = fake_job("node", "running");
        persist(&store, &running).unwrap();
        let mut done = fake_job("go", "done");
        done.running = false;
        done.exit_code = Some(0);
        done.version = Some("1.2.3".to_owned());
        persist(&store, &done).unwrap();

        let state = ComponentsState::new(tmp.path().to_owned(), false);
        let json = list(State(state.clone())).await.0;
        let rows = json["jobs"].as_array().unwrap();
        let interrupted = rows.iter().find(|row| row["id"] == "running").unwrap();
        assert_eq!(interrupted["running"], false);
        assert_eq!(interrupted["exitCode"], 1);
        assert_eq!(interrupted["requestedVersion"], "1.2.3");
        assert!(interrupted["log"].as_str().unwrap().contains("interrupted"));
        assert!(rows.iter().any(|row| row["id"] == "done" && row["exitCode"] == 0));
        let specific = observe(State(state), AxumPath("node".to_owned()),
            Query(JobQuery { id: Some("running".to_owned()), wait_ms: 500 })).await.0;
        assert_eq!(specific["job"]["id"], "running");
        let readback = sqlite::publishers(&store).unwrap().into_iter().find(|job|job.tool=="node").unwrap();
        assert!(!readback.running);
    }

    #[tokio::test]
    async fn component_cancellation_targets_only_the_running_job_identity() {
        let tmp = tempfile::tempdir().unwrap();
        let state = ComponentsState::new(tmp.path().to_owned(), false);
        let job = JobEntry::new(fake_job("node", "running"));
        let stop = job.stop.subscribe();
        state.jobs.lock().unwrap().insert("node".to_owned(), job);
        cancel(State(state.clone()), AxumPath("node".to_owned()),
            Ok(Json(CancelRequest { id: "stale".to_owned() }))).await;
        assert!(!*stop.borrow());
        cancel(State(state), AxumPath("node".to_owned()),
            Ok(Json(CancelRequest { id: "running".to_owned() }))).await;
        assert!(*stop.borrow());
    }

    #[tokio::test]
    async fn http_component_install_is_observable_after_submit_client_disconnects() {
        use super::super::{store::Key, workspace::ToolWorkspace};
        use std::os::unix::fs::PermissionsExt;

        let tmp = tempfile::tempdir().unwrap();
        let store = Store::new(tmp.path());
        let work = ToolWorkspace::open(&store, "node").unwrap();
        let stage = work.create_stage_dir().unwrap();
        fs::create_dir(stage.join("bin")).unwrap();
        let executable = stage.join("bin/node");
        fs::write(&executable, b"fixture is never executed").unwrap();
        fs::set_permissions(&executable, fs::Permissions::from_mode(0o700)).unwrap();
        fs::write(stage.join(".agclio-source-sha256"), "a".repeat(64)).unwrap();
        let key = Key {
            name: "node".to_owned(),
            target: store.target_for("node").to_owned(),
            version: "1.2.3".to_owned(),
        };
        store.publish(&key, &stage).unwrap();
        drop(work);

        let app: axum::Router = ComponentsState::new(tmp.path().to_owned(), false).routes();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let serve = tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        let admitted: serde_json::Value = {
            let first = reqwest::Client::new();
            first.post(format!("{base}/api/components/install"))
                .json(&serde_json::json!({"tool": "node", "version": "1.2.3"}))
                .send().await.unwrap().error_for_status().unwrap().json().await.unwrap()
        };
        let id = admitted["job"]["id"].as_str().unwrap();
        assert_eq!(admitted["job"]["running"], true);
        let next = reqwest::Client::new();
        let recovered = tokio::time::timeout(Duration::from_secs(4), async {
            loop {
                let response: serde_json::Value = next.get(format!("{base}/api/components/jobs/node"))
                    .query(&[("id", id), ("waitMs", "1000")])
                    .send().await.unwrap().error_for_status().unwrap().json().await.unwrap();
                if response["job"]["running"] == false { break response; }
            }
        }).await.unwrap();
        assert_eq!(recovered["job"]["id"], id);
        assert_eq!(recovered["job"]["exitCode"], 0);
        assert_eq!(recovered["job"]["version"], "1.2.3");
        let persisted = ComponentsState::new(tmp.path().to_owned(), false);
        let receipts = list(State(persisted)).await.0;
        assert_eq!(receipts["jobs"][0]["id"], id);
        assert_eq!(receipts["jobs"][0]["exitCode"], 0);
        serve.abort();
    }

}

#[cfg(test)]
mod sqlite_tests {
    use super::*;

    #[test]
    fn migration_is_once_and_scoped_by_runtime() {
        let tmp=tempfile::tempdir().unwrap();
        let store=Store::new(tmp.path());
        let dir=store.root.join("install-jobs-v1");
        std::fs::create_dir_all(&dir).unwrap();
        let job=ComponentJob{id:"old".into(),tool:"codex".into(),action:"update".into(),running:false,exit_code:Some(0),
            downloaded_bytes:None,total_bytes:None,part:0,parts:0,version:Some("old".into()),requested_version:None,
            extracting:false,log:String::new()};
        crate::services::storage::write_json_atomic(&dir.join("codex.json"),&job).unwrap();
        let deployment=|runtime:&str,id:&str|{
            let mut job=job.clone();job.id=id.into();
            DeploymentReceipt{job,runtime_id:runtime.into(),home:tmp.path().to_path_buf(),imported:None,
                execution_verified:true,verification_pending:false,activation_pending:false}
        };
        let first=deployment("app:linux:ubuntu","first");
        let second=deployment("app:linux:debian","second");
        for item in [&first,&second]{
            crate::services::storage::write_json_atomic(&deployment_path(&store,&item.runtime_id,&item.job.tool),item).unwrap();
        }
        assert_eq!(sqlite::publishers(&store).unwrap().len(),1);
        assert_eq!(sqlite::deployments(&store).unwrap().len(),2);
        let mut updated=first.clone();updated.job.id="new".into();updated.execution_verified=false;
        updated.save(&store).unwrap();
        assert_eq!(sqlite::deployment(&store,"app:linux:ubuntu","codex").unwrap().unwrap().job.id,"new");
        assert_eq!(sqlite::deployment(&store,"app:linux:debian","codex").unwrap().unwrap().job.id,"second");
        let mut new_job=job.clone();new_job.id="new-publisher".into();persist(&store,&new_job).unwrap();
        assert_eq!(sqlite::publishers(&store).unwrap()[0].id,"new-publisher");
        // Legacy files remain as migration backup, never read as current.
        assert_eq!(std::fs::read_to_string(dir.join("codex.json")).unwrap().contains("new-publisher"),false);
        assert_eq!(sqlite::publishers(&store).unwrap()[0].id,"new-publisher");
    }

    #[test]
    fn no_receipts_read_does_not_create_database() {
        let tmp=tempfile::tempdir().unwrap();
        let store=Store::new(tmp.path());
        assert!(sqlite::publishers(&store).unwrap().is_empty());
        assert!(sqlite::deployments(&store).unwrap().is_empty());
        assert!(!crate::services::app_db::path(&store.root).exists());
    }
    #[test]
    fn corrupt_legacy_job_does_not_block_other_publishers_or_native_deployments() {
        let tmp=tempfile::tempdir().unwrap();
        let store=Store::new(tmp.path());
        let dir=store.root.join("install-jobs-v1");
        std::fs::create_dir_all(&dir).unwrap();
        let broken=dir.join("codex.json");
        std::fs::write(&broken,"broken legacy row").unwrap();
        let bad_deployment=dir.join("env-wrong-owner-opencode.json");
        std::fs::write(&bad_deployment,"broken deployment").unwrap();
        let job=ComponentJob{id:"claude-old".into(),tool:"claude".into(),action:"install".into(),running:false,exit_code:Some(0),
            downloaded_bytes:None,total_bytes:None,part:0,parts:0,version:Some("old".into()),
            requested_version:None,extracting:false,log:String::new()};
        crate::services::storage::write_json_atomic(&dir.join("claude.json"),&job).unwrap();
        let rows=sqlite::publishers(&store).unwrap();
        assert_eq!(rows.len(),1);assert_eq!(rows[0].tool,"claude");
        let issues=sqlite::migration_issues(&store).unwrap();
        assert_eq!(issues.len(),2);
        assert_eq!(std::fs::read_to_string(&broken).unwrap(),"broken legacy row");
        assert_eq!(std::fs::read_to_string(&bad_deployment).unwrap(),"broken deployment");
        let mut next=job; next.tool="codex".into(); next.id="codex-new".into();
        persist(&store,&next).unwrap();
        let scope=DeploymentScope{runtime_id:"app:linux:debian".into(),operation_id:"opencode-new".into(),verify_execution:true};
        let mut receipt=DeploymentReceipt::start(&store,"opencode",&scope,tmp.path().into(),"install",None).unwrap();
        receipt.finish(&store,Ok(serde_json::json!({"version":"new","activated":false}))).unwrap();
        assert_eq!(sqlite::deployment(&store,&scope.runtime_id,"opencode").unwrap().unwrap().job.exit_code,Some(0));
        assert_eq!(sqlite::publishers(&store).unwrap().len(),2);
        // Legacy failures remain diagnostics only, even after restart/new writes.
        assert_eq!(sqlite::migration_issues(&store).unwrap().len(),2);
        assert!(deployment_list(&store).unwrap()["migrationIssues"].is_array());
    }

}
