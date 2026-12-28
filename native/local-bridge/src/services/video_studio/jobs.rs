use super::*;
use std::collections::VecDeque;

#[derive(Clone, Default)]
pub(super) struct ExportJobs {
    inner: Arc<Mutex<Queue>>,
}
#[derive(Default)]
struct Queue {
    entries: HashMap<String, Entry>,
    pending: VecDeque<String>,
}
struct WorkLease(Arc<AtomicUsize>);
impl WorkLease {
    fn new(work: Arc<AtomicUsize>) -> Self { work.fetch_add(1,Ordering::AcqRel); Self(work) }
}
impl Drop for WorkLease {
    fn drop(&mut self) { self.0.fetch_sub(1,Ordering::AcqRel); }
}
struct Entry {
    view: JobView,
    plan: Option<EditPlan>,
    worker: Option<String>,
    work: Option<WorkLease>,
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
enum JobStatus { Queued, Running, Cancelling, Completed, Failed, Cancelled }

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Artifact {
    file_uri: String,
    size_bytes: u64,
    duration_ms: u64,
    #[serde(default)]
    srt_uri: Option<String>,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct JobView {
    job_id: String,
    plan_id: String,
    version: u32,
    resolution: String,
    include_srt: bool,
    output_duration_ms: u64,
    status: JobStatus,
    artifact: Option<Artifact>,
    error: Option<String>,
}

fn is_terminal(status: &JobStatus) -> bool {
    matches!(status, JobStatus::Completed | JobStatus::Failed | JobStatus::Cancelled)
}
fn missing() -> EditError { edit_error(StatusCode::NOT_FOUND,"Export job not found") }
fn host_authorized(state: &VideoStudioState, headers: &HeaderMap) -> Result<(),EditError> {
    if !state.host_requests.as_ref().is_some_and(|host| host.authorized(headers)) {
        return Err(edit_error(StatusCode::FORBIDDEN,"Host control authorization required"));
    }
    Ok(())
}

pub(super) async fn enqueue(state: &VideoStudioState, plan_id: &str, body: ExportBody) -> Result<JobView,EditError> {
    if state.host_requests.is_none() {
        return Err(edit_error(StatusCode::SERVICE_UNAVAILABLE,"Android export host is unavailable"));
    }
    // Snapshot the version at the moment of submission; later edits cannot alter this job.
    let record = required_record(state,plan_id).await?;
    let plan = record.plan(body.version.unwrap_or(record.active_version)).cloned()
        .ok_or_else(|| edit_error(StatusCode::NOT_FOUND,"Version not found"))?;
    let view = JobView {
        job_id: generate_plan_id(), plan_id: plan.plan_id.clone(), version: plan.version,
        resolution: body.resolution, include_srt: body.include_srt, output_duration_ms: plan.stats.output_duration_ms,
        status: JobStatus::Queued, artifact: None, error: None,
    };
    {
        let mut queue = state.jobs.inner.lock().await;
        queue.pending.push_back(view.job_id.clone());
        queue.entries.insert(view.job_id.clone(),Entry { view:view.clone(),plan:Some(plan),worker:None,work:None });
    }
    state.ws_hub.broadcast_v1("default","video.export.requested",&view);
    Ok(view)
}

pub(super) fn queued_response(job:&JobView) -> Value {
    json!({"success":true,"job":job,"status":job.status,"jobId":job.job_id,
        "planId":job.plan_id,"version":job.version,"resolution":job.resolution,
        "includeSrt":job.include_srt,"outputDurationMs":job.output_duration_ms})
}

pub(super) async fn get_core(state:&VideoStudioState,id:&str)->Result<JobView,EditError> {
    state.jobs.inner.lock().await.entries.get(id).map(|e| e.view.clone()).ok_or_else(missing)
}

#[derive(Debug, Deserialize)]
#[serde(rename_all="camelCase")]
pub(super) struct ClaimBody { worker_id:String, job_id:Option<String> }

#[derive(Serialize)]
#[serde(rename_all="camelCase")]
struct ClaimedJob {
    #[serde(flatten)]
    view:JobView,
    plan:EditPlan,
    srt:Option<String>,
}

async fn claim_core(state:&VideoStudioState, body:ClaimBody) -> Result<Option<ClaimedJob>,EditError> {
    if body.worker_id.is_empty() { return Err(edit_error(StatusCode::BAD_REQUEST,"Missing worker identity")); }
    let mut queue = state.jobs.inner.lock().await;
    // A private worker is serial. A repeated claim after a lost HTTP response
    // receives its same job, never a second assignment.
    if let Some(entry) = queue.entries.values().find(|e| {
        e.worker.as_deref() == Some(body.worker_id.as_str()) &&
        body.job_id.as_ref().is_none_or(|id| id == &e.view.job_id) &&
        matches!(e.view.status,JobStatus::Running|JobStatus::Cancelling)
    }) {
        let plan = entry.plan.clone().ok_or_else(||edit_error(StatusCode::INTERNAL_SERVER_ERROR,"Running export lacks its version"))?;
        let srt=entry.view.include_srt.then(||render_srt(&plan.captions));
        return Ok(Some(ClaimedJob{view:entry.view.clone(),plan,srt}));
    }
    let queued = if let Some(id) = body.job_id {
        queue.entries.get(&id).filter(|e|e.view.status==JobStatus::Queued).map(|_|id)
    } else {
        queue.pending.pop_front()
    };
    let Some(id) = queued else { return Ok(None); };
    queue.pending.retain(|candidate|candidate!=&id);
    let entry = queue.entries.get_mut(&id).ok_or_else(missing)?;
    if entry.view.status != JobStatus::Queued { return Ok(None); }
    let plan = entry.plan.clone().ok_or_else(||edit_error(StatusCode::INTERNAL_SERVER_ERROR,"Queued export lacks its version"))?;
    let srt = entry.view.include_srt.then(||render_srt(&plan.captions));
    entry.view.status = JobStatus::Running;
    entry.worker = Some(body.worker_id);
    entry.work = Some(WorkLease::new(state.host_work.clone()));
    Ok(Some(ClaimedJob { view:entry.view.clone(),plan,srt }))
}

pub(super) async fn claim(State(state):State<VideoStudioState>,headers:HeaderMap,Json(body):Json<ClaimBody>)->Response {
    if let Err(e)=host_authorized(&state,&headers){return edit_error_response(e);}
    match claim_core(&state,body).await {
        Ok(job)=>Json(json!({"success":true,"job":job})).into_response(),
        Err(e)=>edit_error_response(e),
    }
}
pub(super) async fn status(State(state):State<VideoStudioState>,AxumPath(id):AxumPath<String>)->Response {
    match get_core(&state,&id).await {
        Ok(job)=>Json(json!({"success":true,"job":job})).into_response(),
        Err(e)=>edit_error_response(e),
    }
}

pub(super) async fn cancel_core(state:&VideoStudioState,id:&str)->Result<JobView,EditError> {
    let mut queue=state.jobs.inner.lock().await;
    let view = {
        let entry=queue.entries.get_mut(id).ok_or_else(missing)?;
        match entry.view.status {
            JobStatus::Queued=>{entry.view.status=JobStatus::Cancelled;entry.plan=None;}
            JobStatus::Running=>entry.view.status=JobStatus::Cancelling,
            _=>{}
        }
        entry.view.clone()
    };
    queue.pending.retain(|candidate|candidate!=id);
    drop(queue);
    if matches!(view.status,JobStatus::Cancelling|JobStatus::Cancelled) {
        state.ws_hub.broadcast_v1("default","video.export.cancelled",&view);
    }
    Ok(view)
}
pub(super) async fn cancel(State(state):State<VideoStudioState>,AxumPath(id):AxumPath<String>)->Response {
    match cancel_core(&state,&id).await {
        Ok(job)=>Json(json!({"success":true,"job":job})).into_response(),
        Err(e)=>edit_error_response(e),
    }
}

#[derive(Debug,Deserialize)]
#[serde(rename_all="camelCase")]
pub(super) struct FinishBody { worker_id:String,status:JobStatus,artifact:Option<Artifact>,error:Option<String> }

async fn finish_core(state:&VideoStudioState,id:&str,body:FinishBody)->Result<JobView,EditError> {
    let mut queue = state.jobs.inner.lock().await;
    let entry=queue.entries.get_mut(id).ok_or_else(missing)?;
    if entry.worker.as_deref()!=Some(body.worker_id.as_str()){
        return Err(edit_error(StatusCode::CONFLICT,"Export job has a different worker"));
    }
    // Retrying a lost receipt returns the actual committed terminal status, not a second completion.
    if is_terminal(&entry.view.status){return Ok(entry.view.clone());}
    if !matches!(entry.view.status,JobStatus::Running|JobStatus::Cancelling) || !is_terminal(&body.status) {
        return Err(edit_error(StatusCode::CONFLICT,"Invalid export job transition"));
    }
    if entry.view.status == JobStatus::Cancelling || body.status == JobStatus::Cancelled {
        entry.view.status=JobStatus::Cancelled;
        entry.view.error=None;
    } else if body.status == JobStatus::Completed {
        let artifact=body.artifact.filter(|a|!a.file_uri.is_empty() && a.size_bytes>0 && a.duration_ms>0)
            .ok_or_else(||edit_error(StatusCode::BAD_REQUEST,"Completion needs a real exported artifact"))?;
        entry.view.status=JobStatus::Completed;
        entry.view.artifact=Some(artifact);
    } else {
        entry.view.status=JobStatus::Failed;
        entry.view.error=body.error.or_else(||Some("Android export failed".into()));
    }
    entry.plan=None;
    entry.work=None;
    let view=entry.view.clone();
    drop(queue);
    state.ws_hub.broadcast_v1("default","video.export.finished",&view);
    Ok(view)
}
pub(super) async fn finish(State(state):State<VideoStudioState>,headers:HeaderMap,AxumPath(id):AxumPath<String>,Json(body):Json<FinishBody>)->Response {
    if let Err(e)=host_authorized(&state,&headers){return edit_error_response(e);}
    match finish_core(&state,&id,body).await {
        Ok(job)=>Json(json!({"success":true,"job":job})).into_response(),
        Err(e)=>edit_error_response(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::video_studio::tests::{test_state,seed};
    #[tokio::test]
    async fn host_claims_fixed_version_once_and_reports_actual_file() {
        let dir=tempfile::tempdir().unwrap();
        let state=test_state(dir.path());
        seed(&state,"p").await;
        let job=enqueue(&state,"p",ExportBody{version:Some(1),resolution:"source".into(),include_srt:true}).await.unwrap();
        apply_patch_core(&state,"p",EditPatch{caption_preset:Some(agclio_video_plan::CaptionPreset::Off),..Default::default()}).await.unwrap();
        assert!(host_authorized(&state,&HeaderMap::new()).is_err());
        let mut headers=HeaderMap::new();headers.insert("x-agclio-host-control","a".repeat(64).parse().unwrap());
        assert!(host_authorized(&state,&headers).is_ok());
        let claim=claim_core(&state,ClaimBody{worker_id:"owner".into(),job_id:None}).await.unwrap().unwrap();
        assert_eq!(claim.plan.version,1);
        assert_eq!(state.host_work.load(Ordering::Acquire),1);
        assert_eq!(claim.view.job_id,job.job_id);
        let same=claim_core(&state,ClaimBody{worker_id:"owner".into(),job_id:None}).await.unwrap().unwrap();
        assert_eq!(same.view.job_id,job.job_id);
        assert_eq!(same.plan.version,1);
        assert_eq!(claim.srt.as_deref(),Some(render_srt(&claim.plan.captions).as_str()));
        assert!(claim_core(&state,ClaimBody{worker_id:"other".into(),job_id:Some(job.job_id.clone())}).await.unwrap().is_none());
        assert!(finish_core(&state,&job.job_id,FinishBody{worker_id:"other".into(),status:JobStatus::Completed,artifact:None,error:None}).await.is_err());
        assert!(finish_core(&state,&job.job_id,FinishBody{worker_id:"owner".into(),status:JobStatus::Completed,artifact:None,error:None}).await.is_err());
        let artifact=Artifact{file_uri:"content://agclio/video/actual.mp4".into(),size_bytes:100,duration_ms:1000,srt_uri:None};
        let done=finish_core(&state,&job.job_id,FinishBody{worker_id:"owner".into(),status:JobStatus::Completed,artifact:Some(artifact.clone()),error:None}).await.unwrap();
        assert_eq!(done.status,JobStatus::Completed);
        assert_eq!(state.host_work.load(Ordering::Acquire),0);
        assert_eq!(done.artifact.unwrap().file_uri,artifact.file_uri);
        assert_eq!(cancel_core(&state,&job.job_id).await.unwrap().status,JobStatus::Completed);
    }
    #[tokio::test]
    async fn model_rpc_to_host_handlers_to_model_completion() {
        let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
        async fn body(response:Response)->Value {
            let raw=axum::body::to_bytes(response.into_body(),1024*1024).await.unwrap();
            serde_json::from_slice(&raw).unwrap()
        }
        fn rpc(args:Value)->Json<Value>{Json(json!({"jsonrpc":"2.0","id":1,"method":"tools/call",
            "params":{"name":"video_export","arguments":args}}))}
        let response=mcp::video_mcp(State(state.clone()),HeaderMap::new(),rpc(json!({"planId":"p","version":1}))).await;
        let queued:Value=serde_json::from_str(body(response).await["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
        let id=queued["jobId"].as_str().unwrap().to_owned();
        assert_eq!(queued["status"],"queued");
        let denied=claim(State(state.clone()),HeaderMap::new(),Json(ClaimBody{worker_id:"host".into(),job_id:Some(id.clone())})).await;
        assert_eq!(denied.status(),StatusCode::FORBIDDEN);
        let mut headers=HeaderMap::new();headers.insert("x-agclio-host-control","a".repeat(64).parse().unwrap());
        let received=body(claim(State(state.clone()),headers.clone(),Json(ClaimBody{worker_id:"host".into(),job_id:Some(id.clone())})).await).await;
        assert_eq!(received["job"]["version"],1);
        assert_eq!(received["job"]["plan"]["version"],1);
        let done=body(finish(State(state.clone()),headers,AxumPath(id.clone()),Json(FinishBody{worker_id:"host".into(),status:JobStatus::Completed,
            artifact:Some(Artifact{file_uri:"content://agclio/video/result".into(),size_bytes:101,duration_ms:2222,srt_uri:None}),error:None})).await).await;
        assert_eq!(done["job"]["status"],"completed");
        let response=mcp::video_mcp(State(state),HeaderMap::new(),rpc(json!({"jobId":id}))).await;
        let result:Value=serde_json::from_str(body(response).await["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(result["artifact"]["fileUri"],"content://agclio/video/result");
        assert_eq!(result["status"],"completed");
    }

    #[tokio::test]
    async fn cancellation_and_receipt_race_preserves_canonical_result() {
        let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
        let job=enqueue(&state,"p",ExportBody{version:None,resolution:"720p".into(),include_srt:false}).await.unwrap();
        claim_core(&state,ClaimBody{worker_id:"w".into(),job_id:None}).await.unwrap();
        assert_eq!(cancel_core(&state,&job.job_id).await.unwrap().status,JobStatus::Cancelling);
        let done=finish_core(&state,&job.job_id,FinishBody{worker_id:"w".into(),status:JobStatus::Completed,artifact:None,error:None}).await.unwrap();
        assert_eq!(done.status,JobStatus::Cancelled);
        assert!(done.artifact.is_none());
        let retry=finish_core(&state,&job.job_id,FinishBody{worker_id:"w".into(),status:JobStatus::Cancelled,artifact:None,error:None}).await.unwrap();
        assert_eq!(retry.status,JobStatus::Cancelled);
    }
}
