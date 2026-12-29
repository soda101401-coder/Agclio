use super::*;
use std::collections::VecDeque;
use tokio::sync::{oneshot, watch};
use super::timeline::{self, Sample, Sampling};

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
    frames: Option<FrameWork>,
    voiceover: Option<VoiceoverWork>,
    transcribe: Option<transcribe::TranscribeWork>,
    updates: watch::Sender<JobView>,
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all="snake_case")]
pub(super) enum JobKind { #[default] Export, Frames, Voiceover, Transcribe }

struct VoiceoverWork {
    script: String,
    speaker: Option<String>,
    speed: Option<f32>,
    result: Option<oneshot::Sender<Result<VoiceoverReceipt, EditError>>>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct VoiceoverReceipt {
    pub plan_id: String,
    pub content_uri: String,
    pub probe: MediaProbe,
    pub transcript: Transcript,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub audio_profile: Option<AudioProfile>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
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
    #[serde(default,skip_serializing_if="Option::is_none")]
    quality: Option<ArtifactQuality>,
    #[serde(default,skip_serializing_if="Option::is_none")]
    qa: Option<ArtifactQa>,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all="camelCase")]
struct ArtifactQa {
    passed: bool,
    file_size_bytes: u64,
    actual_duration_ms: u64,
    planned_duration_ms: u64,
    duration_delta_ms: i64,
    has_video_track: bool,
    has_audio_track: bool,
    #[serde(default,skip_serializing_if="Vec::is_empty")]
    warnings: Vec<String>,
}

#[derive(Clone, Debug, Serialize, Deserialize, Default)]
#[serde(rename_all="camelCase")]
struct ArtifactQuality {
    #[serde(default, skip_serializing_if="Option::is_none")]
    interpolated_frames: Option<u64>,
    video_mime_type:Option<String>,audio_mime_type:Option<String>,
    width:Option<u32>,height:Option<u32>,
    average_video_bitrate:Option<u64>,average_audio_bitrate:Option<u64>,
    video_frame_count:Option<u64>,video_encoder_name:Option<String>,audio_encoder_name:Option<String>,
    video_conversion_process:Option<i32>,audio_conversion_process:Option<i32>,optimization_result:Option<i32>,
    color_transfer:Option<i32>,color_space:Option<i32>,color_range:Option<i32>,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct JobView {
    pub(super) job_id: String,
    kind: JobKind,
    plan_id: String,
    version: u32,
    resolution: String,
    include_srt: bool,
    ai_interpolation: bool,
    output_duration_ms: u64,
    status: JobStatus,
    artifact: Option<Artifact>,
    error: Option<String>,
}


struct FrameWork {
    samples:Vec<Sample>,
    sampling:Sampling,
    result:Option<oneshot::Sender<Result<VisualReceipt,EditError>>>,
    range:Option<(u64,u64)>,
    asset_id:Option<String>,
}

#[derive(Clone,Debug,Serialize,Deserialize)]
#[serde(rename_all="camelCase")]
struct FrameInfo {
    index:usize,requested_output_ms:u64,requested_source_ms:u64,actual_source_ms:u64,
    actual_output_ms:Option<u64>,x:u32,y:u32,width:u32,height:u32,
}

#[derive(Debug,Serialize,Deserialize)]
#[serde(rename_all="camelCase")]
pub(super) struct VisualReceipt {
    plan_id:String,version:u32,mime_type:String,image_data:String,width:u32,height:u32,
    frames:Vec<FrameInfo>,sampling:Sampling,
    #[serde(default,skip_serializing_if="Vec::is_empty")]
    scenes:Vec<SceneInfo>,
    #[serde(default,skip_serializing_if="Option::is_none")]
    asset_id:Option<String>,
}

#[derive(Debug,Serialize,Deserialize)]
#[serde(rename_all="camelCase")]
struct SceneInfo {
    start_ms:u64,end_ms:u64,representative_index:usize,approximate:bool,
}

impl VisualReceipt {
    pub(super) fn into_mcp_parts(mut self)->(Value,Value){
        let data=std::mem::take(&mut self.image_data);
        let image=json!({"type":"image","mimeType":self.mime_type,"data":data});
        let visual_note = if self.asset_id.is_some() {
            "raw source frames of the requested asset in the footage pool; not rendered effects"
        } else {
            "source frames mapped to the fixed output timeline; not rendered effects"
        };
        let mut metadata=json!({"planId":self.plan_id,"version":self.version,"width":self.width,"height":self.height,
            "frames":self.frames,"sampling":self.sampling,"visual":visual_note});
        if let Some(asset_id)=&self.asset_id {metadata["assetId"]=json!(asset_id);}
        if self.sampling==Sampling::Scene {metadata["scenes"]=json!(self.scenes);}

        (image,metadata)
    }
}
fn validate_visual(entry:&Entry,v:&VisualReceipt)->Result<(),EditError>{
    let bad=||edit_error(StatusCode::BAD_REQUEST,"Frame receipt disagrees with fixed version or contact-sheet geometry");
    let plan=entry.plan.as_ref().ok_or_else(bad)?;
    let frames=entry.frames.as_ref().ok_or_else(bad)?;
    if v.plan_id!=entry.view.plan_id||v.version!=entry.view.version||v.mime_type!="image/jpeg"||
        v.width==0||v.height==0||v.width>1600||v.height>1600||
        v.image_data.len()>1_600_000||!v.image_data.starts_with("/9j/")||
        v.sampling!=frames.sampling||v.frames.is_empty(){return Err(bad());}
    let scene=frames.sampling==Sampling::Scene;
    if (!scene && (v.frames.len()!=frames.samples.len()||!v.scenes.is_empty())) ||
        (scene && (v.frames.len()>12||v.scenes.len()!=v.frames.len())){return Err(bad());}
    let max_source_ms = frames.asset_id.as_deref()
        .and_then(|id| plan.assets.iter().find(|a| a.asset_id == id))
        .map(|a| a.probe.duration_ms)
        .unwrap_or(plan.probe.duration_ms);
    let mut prior=None;
    for f in &v.frames {
        if prior.is_some_and(|i|f.index<=i){return Err(bad());}
        prior=Some(f.index);
        let s=frames.samples.get(f.index).ok_or_else(bad)?;
        let segment = if frames.asset_id.is_none() {
            plan.kept_segments
                .iter()
                .find(|seg| {
                    seg.src_start_ms == s.source_start_ms
                        && seg.src_end_ms == s.source_end_ms
                        && seg.out_start_ms == s.output_start_ms
                })
        } else {
            None
        };
        let actual = if s.source_start_ms <= f.actual_source_ms && f.actual_source_ms < s.source_end_ms {
            let delta = f.actual_source_ms - s.source_start_ms;
            let mapped = segment.map_or_else(|| s.output_start_ms + delta,
                |seg| seg.output_at_source(f.actual_source_ms));
            Some(mapped)
        } else {
            None
        };
        if f.index!=s.index||f.requested_output_ms!=s.requested_output_ms||f.requested_source_ms!=s.requested_source_ms||
            f.actual_source_ms>max_source_ms||f.actual_output_ms!=actual||f.width==0||f.height==0||
            f.x.checked_add(f.width).is_none_or(|end|end>v.width)||
            f.y.checked_add(f.height).is_none_or(|end|end>v.height){return Err(bad());}
    }
    if scene {
        let (start,end)=frames.range.ok_or_else(bad)?;
        let mut prior_end=start;
        let mut seen=std::collections::BTreeSet::new();
        for scene in &v.scenes {
            let f=v.frames.iter().find(|f|f.index==scene.representative_index).ok_or_else(bad)?;
            if !scene.approximate||scene.start_ms<prior_end||scene.end_ms> end||scene.start_ms>=scene.end_ms||
                !seen.insert(f.index)||
                f.actual_output_ms.is_none_or(|pts|pts<scene.start_ms||pts>=scene.end_ms){
                return Err(bad());
            }
            prior_end=scene.end_ms;
        }
    }
    Ok(())
}

struct FrameWait {
    state:VideoStudioState,id:String,armed:bool,
}
impl Drop for FrameWait {
    fn drop(&mut self){
        if self.armed{
            let state=self.state.clone();let id=self.id.clone();
            // The caller vanished: revoke the read-only job even if it already reached the host.
            tokio::spawn(async move{let _=cancel_core(&state,&id).await;});
        }
    }
}

/// One model request waits on a real private host receipt rather than polling a decoder.
pub(super) async fn read_frames(state:&VideoStudioState,plan:EditPlan,times:Vec<u64>,sampling:Sampling,asset_id:Option<String>)->Result<VisualReceipt,EditError>{
    let target_asset = asset_id.as_deref().map(str::trim).filter(|id| !id.is_empty() && *id != agclio_video_plan::PRIMARY_ASSET_ID).map(str::to_owned);
    let samples = if let Some(ref id) = target_asset {
        timeline::asset_samples(&plan, id, &times)?
    } else {
        timeline::samples(&plan, &times)?
    };
    queue_frames(state,plan,samples,sampling,None,target_asset).await
}
pub(super) async fn read_scenes(state:&VideoStudioState,plan:EditPlan,start:u64,end:u64,asset_id:Option<String>)->Result<VisualReceipt,EditError>{
    let target_asset = asset_id.as_deref().map(str::trim).filter(|id| !id.is_empty() && *id != agclio_video_plan::PRIMARY_ASSET_ID).map(str::to_owned);
    let samples = if let Some(ref id) = target_asset {
        timeline::asset_scene_samples(&plan, id, start, end)?
    } else {
        timeline::scene_samples(&plan, start, end)?
    };
    queue_frames(state,plan,samples,Sampling::Scene,Some((start,end)),target_asset).await
}
async fn queue_frames(state:&VideoStudioState,plan:EditPlan,samples:Vec<Sample>,sampling:Sampling,range:Option<(u64,u64)>,asset_id:Option<String>)->Result<VisualReceipt,EditError>{
    if state.host_requests.is_none(){return Err(edit_error(StatusCode::SERVICE_UNAVAILABLE,"Android visual host is unavailable"));}
    let (tx,rx)=oneshot::channel();
    let view=JobView{job_id:generate_plan_id(),kind:JobKind::Frames,plan_id:plan.plan_id.clone(),version:plan.version,
        resolution:"source".into(),include_srt:false,ai_interpolation:false,output_duration_ms:plan.stats.output_duration_ms,status:JobStatus::Queued,
        artifact:None,error:None};
    {
        let mut q=state.jobs.inner.lock().await;
        let (updates, _) = watch::channel(view.clone());
        q.pending.push_back(view.job_id.clone());
        q.entries.insert(view.job_id.clone(),Entry{view:view.clone(),plan:Some(plan),worker:None,work:None,
            frames:Some(FrameWork{samples,sampling,result:Some(tx),range,asset_id}),voiceover:None,transcribe:None,updates});
    }
    let mut guard=FrameWait{state:state.clone(),id:view.job_id.clone(),armed:true};
    state.ws_hub.broadcast_v1("default","video.frames.requested",&view);
    match tokio::time::timeout(std::time::Duration::from_secs(60),rx).await {
        Ok(Ok(result))=>{guard.armed=false;result}
        Ok(Err(_))=>{guard.armed=false;Err(edit_error(StatusCode::SERVICE_UNAVAILABLE,"Frame job was cancelled"))}
        Err(_)=>{
            let _=cancel_core(state,&view.job_id).await;
            guard.armed=false;
            Err(edit_error(StatusCode::SERVICE_UNAVAILABLE,"Android did not return a frame sheet before timeout"))
        }
    }
}

/// Requests offline TTS voiceover synthesis on the connected Android host (`VideoVoiceoverSynthesizer`)
/// and waits for the real synthesized WAV URI, probe, exact sentence-timed transcript, and audio profile.
pub(super) async fn synthesize_voiceover(
    state: &VideoStudioState,
    plan: EditPlan,
    script: String,
    speaker: Option<String>,
    speed: Option<f32>,
) -> Result<VoiceoverReceipt, EditError> {
    if state.host_requests.is_none() {
        return Err(edit_error(
            StatusCode::SERVICE_UNAVAILABLE,
            "Android voiceover host is unavailable",
        ));
    }
    let trimmed = script.trim().to_owned();
    if trimmed.is_empty() {
        return Err(edit_error(StatusCode::BAD_REQUEST, "Voiceover script cannot be empty"));
    }
    let (tx, rx) = oneshot::channel();
    let view = JobView {
        job_id: generate_plan_id(),
        kind: JobKind::Voiceover,
        plan_id: plan.plan_id.clone(),
        version: plan.version,
        resolution: "audio".into(),
        include_srt: false,
        ai_interpolation: false,
        output_duration_ms: plan.stats.output_duration_ms,
        status: JobStatus::Queued,
        artifact: None,
        error: None,
    };
    {
        let mut q = state.jobs.inner.lock().await;
        let (updates, _) = watch::channel(view.clone());
        q.pending.push_back(view.job_id.clone());
        q.entries.insert(
            view.job_id.clone(),
            Entry {
                view: view.clone(),
                plan: Some(plan),
                worker: None,
                work: None,
                frames: None,
                voiceover: Some(VoiceoverWork {
                    script: trimmed,
                    speaker,
                    speed,
                    result: Some(tx),
                }),
                transcribe: None,
                updates,
            },
        );
    }
    let mut guard = FrameWait {
        state: state.clone(),
        id: view.job_id.clone(),
        armed: true,
    };
    state
        .ws_hub
        .broadcast_v1("default", "video.voiceover.requested", &view);
    match tokio::time::timeout(std::time::Duration::from_secs(90), rx).await {
        Ok(Ok(result)) => {
            guard.armed = false;
            result
        }
        Ok(Err(_)) => {
            guard.armed = false;
            Err(edit_error(
                StatusCode::SERVICE_UNAVAILABLE,
                "Voiceover synthesis job was cancelled",
            ))
        }
        Err(_) => {
            let _ = cancel_core(state, &view.job_id).await;
            guard.armed = false;
            Err(edit_error(
                StatusCode::SERVICE_UNAVAILABLE,
                "Android did not finish voiceover synthesis before timeout",
            ))
        }
    }
}

/// Requests offline-first full audio extraction + speech-to-text transcription on the connected
/// Android host (`VideoMediaTranscriber`) and returns the extracted audio path + timed transcript.
pub(super) async fn transcribe_media(
    state: &VideoStudioState,
    plan: Option<EditPlan>,
    request: transcribe::TranscribeRequest,
) -> Result<transcribe::TranscribeReceipt, EditError> {
    if state.host_requests.is_none() {
        return Err(edit_error(
            StatusCode::SERVICE_UNAVAILABLE,
            "Android transcription host is unavailable",
        ));
    }
    let (tx, rx) = oneshot::channel();
    let view = JobView {
        job_id: generate_plan_id(),
        kind: JobKind::Transcribe,
        plan_id: request.plan_id.clone().unwrap_or_else(|| "standalone".to_owned()),
        version: plan.as_ref().map(|p| p.version).unwrap_or(0),
        resolution: "audio".into(),
        include_srt: false,
        ai_interpolation: false,
        output_duration_ms: plan.as_ref().map(|p| p.stats.output_duration_ms).unwrap_or(0),
        status: JobStatus::Queued,
        artifact: None,
        error: None,
    };
    {
        let mut q = state.jobs.inner.lock().await;
        let (updates, _) = watch::channel(view.clone());
        q.pending.push_back(view.job_id.clone());
        q.entries.insert(
            view.job_id.clone(),
            Entry {
                view: view.clone(),
                plan,
                worker: None,
                work: None,
                frames: None,
                voiceover: None,
                transcribe: Some(transcribe::TranscribeWork {
                    request,
                    result: Some(tx),
                }),
                updates,
            },
        );
    }
    let mut guard = FrameWait {
        state: state.clone(),
        id: view.job_id.clone(),
        armed: true,
    };
    state
        .ws_hub
        .broadcast_v1("default", "video.transcribe.requested", &view);
    match tokio::time::timeout(std::time::Duration::from_secs(300), rx).await {
        Ok(Ok(result)) => {
            guard.armed = false;
            result
        }
        Ok(Err(_)) => {
            guard.armed = false;
            Err(edit_error(
                StatusCode::SERVICE_UNAVAILABLE,
                "Media transcription job was cancelled",
            ))
        }
        Err(_) => {
            let _ = cancel_core(state, &view.job_id).await;
            guard.armed = false;
            Err(edit_error(
                StatusCode::SERVICE_UNAVAILABLE,
                "Android did not finish media transcription before timeout",
            ))
        }
    }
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
        job_id: generate_plan_id(), kind:JobKind::Export, plan_id: plan.plan_id.clone(), version: plan.version,
        resolution: body.resolution, include_srt: body.include_srt, ai_interpolation: body.ai_interpolation, output_duration_ms: plan.stats.output_duration_ms,
        status: JobStatus::Queued, artifact: None, error: None,
    };
    {
        let mut queue = state.jobs.inner.lock().await;
        let (updates, _) = watch::channel(view.clone());
        queue.pending.push_back(view.job_id.clone());
        queue.entries.insert(view.job_id.clone(),Entry { view:view.clone(),plan:Some(plan),worker:None,work:None,frames:None,voiceover:None,transcribe:None,updates });
    }
    state.ws_hub.broadcast_v1("default","video.export.requested",&view);
    Ok(view)
}

pub(super) async fn wait_for_terminal(
    state: &VideoStudioState,
    id: &str,
    wait_seconds: u64,
) -> Result<JobView, EditError> {
    let clamped = wait_seconds.min(120);
    let mut rx = {
        let queue = state.jobs.inner.lock().await;
        let entry = queue.entries.get(id).ok_or_else(missing)?;
        if clamped == 0 || is_terminal(&entry.view.status) {
            return Ok(entry.view.clone());
        }
        entry.updates.subscribe()
    };
    let terminal = tokio::time::timeout(
        std::time::Duration::from_secs(clamped),
        rx.wait_for(|v| is_terminal(&v.status)),
    )
    .await
    .ok()
    .and_then(|res| res.ok())
    .map(|view| view.clone());
    match terminal {
        Some(view) => Ok(view),
        None => get_core(state, id).await,
    }
}

pub(super) fn queued_response(job:&JobView) -> Value {
    let mut obj = json!({"success":true,"job":job,"status":job.status,"jobId":job.job_id,
        "planId":job.plan_id,"version":job.version,"resolution":job.resolution,
        "includeSrt":job.include_srt,"aiInterpolation":job.ai_interpolation,"outputDurationMs":job.output_duration_ms});
    if let Some(artifact) = &job.artifact {
        obj["artifact"] = json!(artifact);
    }
    if let Some(error) = &job.error {
        obj["error"] = json!(error);
    }
    obj
}

pub(super) async fn get_core(state:&VideoStudioState,id:&str)->Result<JobView,EditError> {
    state.jobs.inner.lock().await.entries.get(id).map(|e| e.view.clone()).ok_or_else(missing)
}

#[derive(Debug, Deserialize)]
#[serde(rename_all="camelCase")]
pub(super) struct ClaimBody { worker_id:String, job_id:Option<String>, #[serde(default)] kind:JobKind }

#[derive(Serialize)]
#[serde(rename_all="camelCase")]
struct ClaimedJob {
    #[serde(flatten)]
    view:JobView,
    #[serde(skip_serializing_if="Option::is_none")]
    plan:Option<EditPlan>,
    srt:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    frame_times_ms:Option<Vec<u64>>,
    #[serde(skip_serializing_if="Option::is_none")]
    samples:Option<Vec<Sample>>,
    #[serde(skip_serializing_if="Option::is_none")]
    sampling:Option<Sampling>,
    #[serde(skip_serializing_if="Option::is_none")]
    range_start_ms:Option<u64>,
    #[serde(skip_serializing_if="Option::is_none")]
    range_end_ms:Option<u64>,
    #[serde(skip_serializing_if="Option::is_none")]
    asset_id:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    voiceover_script:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    voiceover_speaker:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    voiceover_speed:Option<f32>,
    #[serde(skip_serializing_if="Option::is_none")]
    transcribe_source_uri:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    transcribe_file_path:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    transcribe_language:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    transcribe_save_audio:Option<bool>,
    #[serde(skip_serializing_if="Option::is_none")]
    transcribe_prefer_offline:Option<bool>,
}
fn claimed(entry:&Entry)->Result<ClaimedJob,EditError>{
    if entry.view.kind!=JobKind::Transcribe && entry.plan.is_none() {
        return Err(edit_error(StatusCode::INTERNAL_SERVER_ERROR,"Claimed job lacks its version"));
    }
    let plan=entry.plan.clone();
    let srt=(entry.view.kind==JobKind::Export&&entry.view.include_srt)
        .then(||plan.as_ref().map(|p|render_srt(&p.captions)))
        .flatten();
    Ok(ClaimedJob{view:entry.view.clone(),plan,srt,
        frame_times_ms:entry.frames.as_ref().map(|f|f.samples.iter().map(|s|s.requested_output_ms).collect()),
        samples:entry.frames.as_ref().map(|f|f.samples.clone()),
        sampling:entry.frames.as_ref().map(|f|f.sampling),
        range_start_ms:entry.frames.as_ref().and_then(|f|f.range.map(|r|r.0)),
        range_end_ms:entry.frames.as_ref().and_then(|f|f.range.map(|r|r.1)),
        asset_id:entry.frames.as_ref().and_then(|f|f.asset_id.clone())
            .or_else(||entry.transcribe.as_ref().and_then(|t|t.request.asset_id.clone())),
        voiceover_script:entry.voiceover.as_ref().map(|v|v.script.clone()),
        voiceover_speaker:entry.voiceover.as_ref().and_then(|v|v.speaker.clone()),
        voiceover_speed:entry.voiceover.as_ref().and_then(|v|v.speed),
        transcribe_source_uri:entry.transcribe.as_ref().and_then(|t|t.request.source_uri.clone()),
        transcribe_file_path:entry.transcribe.as_ref().and_then(|t|t.request.file_path.clone()),
        transcribe_language:entry.transcribe.as_ref().map(|t|t.request.language.clone()),
        transcribe_save_audio:entry.transcribe.as_ref().map(|t|t.request.save_audio),
        transcribe_prefer_offline:entry.transcribe.as_ref().map(|t|t.request.prefer_offline)})
}

async fn claim_core(state:&VideoStudioState, body:ClaimBody) -> Result<Option<ClaimedJob>,EditError> {
    if body.worker_id.is_empty() { return Err(edit_error(StatusCode::BAD_REQUEST,"Missing worker identity")); }
    let mut queue = state.jobs.inner.lock().await;
    // A private worker is serial. A repeated claim after a lost HTTP response
    // receives its same job, never a second assignment.
    if let Some(entry) = queue.entries.values().find(|e| {
        e.worker.as_deref() == Some(body.worker_id.as_str()) &&
        e.view.kind==body.kind &&
        matches!(e.view.status,JobStatus::Running|JobStatus::Cancelling)
    }) {
        if body.job_id.as_ref().is_some_and(|id|id!=&entry.view.job_id){return Ok(None);}
        return claimed(entry).map(Some);
    }
    let queued = if let Some(id) = body.job_id {
        queue.entries.get(&id).filter(|e|e.view.status==JobStatus::Queued&&e.view.kind==body.kind).map(|_|id)
    } else {
        queue.pending.iter().find(|id|queue.entries.get(*id).is_some_and(|e|e.view.status==JobStatus::Queued&&e.view.kind==body.kind)).cloned()
    };
    let Some(id) = queued else { return Ok(None); };
    queue.pending.retain(|candidate|candidate!=&id);
    let entry = queue.entries.get_mut(&id).ok_or_else(missing)?;
    if entry.view.status != JobStatus::Queued { return Ok(None); }
    if entry.view.kind != JobKind::Transcribe && entry.plan.is_none(){return Err(edit_error(StatusCode::INTERNAL_SERVER_ERROR,"Queued video job lacks its version"));}
    entry.view.status = JobStatus::Running;
    entry.worker = Some(body.worker_id);
    entry.work = Some(WorkLease::new(state.host_work.clone()));
    entry.updates.send_replace(entry.view.clone());
    claimed(entry).map(Some)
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
            JobStatus::Queued=>{entry.view.status=JobStatus::Cancelled;entry.plan=None;entry.frames=None;entry.voiceover=None;entry.transcribe=None;}
            JobStatus::Running if matches!(entry.view.kind, JobKind::Frames | JobKind::Voiceover | JobKind::Transcribe)=>{
                entry.view.status=JobStatus::Cancelled;entry.plan=None;entry.frames=None;entry.voiceover=None;entry.transcribe=None;entry.work=None;
            }
            JobStatus::Running=>entry.view.status=JobStatus::Cancelling,
            _=>{}
        }
        entry.updates.send_replace(entry.view.clone());
        entry.view.clone()
    };
    queue.pending.retain(|candidate|candidate!=id);
    drop(queue);
    if matches!(view.status,JobStatus::Cancelling|JobStatus::Cancelled) {
        let event=match view.kind {
            JobKind::Frames => "video.frames.cancelled",
            JobKind::Voiceover => "video.voiceover.cancelled",
            JobKind::Transcribe => "video.transcribe.cancelled",
            JobKind::Export => "video.export.cancelled",
        };
        state.ws_hub.broadcast_v1("default",event,&view);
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
pub(super) struct FinishBody {
    worker_id:String,
    status:JobStatus,
    #[serde(default)]
    artifact:Option<Artifact>,
    #[serde(default)]
    visual:Option<VisualReceipt>,
    #[serde(default)]
    voiceover:Option<VoiceoverReceipt>,
    #[serde(default)]
    transcribe:Option<transcribe::TranscribeReceipt>,
    #[serde(default)]
    error:Option<String>,
}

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
        if entry.view.kind==JobKind::Frames {
            let visual=body.visual.ok_or_else(||edit_error(StatusCode::BAD_REQUEST,"Frame completion needs the real JPEG receipt"))?;
            validate_visual(entry,&visual)?;
            // Send the image exactly once to the waiting model call; do not store it in job history.
            if let Some(work)=entry.frames.as_mut(){
                if let Some(result)=work.result.take(){let _=result.send(Ok(visual));}
            }
        } else if entry.view.kind==JobKind::Voiceover {
            let voiceover=body.voiceover.filter(|v|!v.content_uri.is_empty() && v.probe.duration_ms>0)
                .ok_or_else(||edit_error(StatusCode::BAD_REQUEST,"Voiceover completion needs a real synthesized WAV receipt"))?;
            if let Some(work)=entry.voiceover.as_mut(){
                if let Some(result)=work.result.take(){let _=result.send(Ok(voiceover));}
            }
        } else if entry.view.kind==JobKind::Transcribe {
            let receipt=body.transcribe
                .ok_or_else(||edit_error(StatusCode::BAD_REQUEST,"Transcription completion needs a real transcript receipt"))?;
            if let Some(work)=entry.transcribe.as_mut(){
                if let Some(result)=work.result.take(){let _=result.send(Ok(receipt));}
            }
        } else {
            let artifact=body.artifact.filter(|a|!a.file_uri.is_empty() && a.size_bytes>0 && a.duration_ms>0)
                .ok_or_else(||edit_error(StatusCode::BAD_REQUEST,"Completion needs a real exported artifact"))?;
            entry.view.artifact=Some(artifact);
        }
        entry.view.status=JobStatus::Completed;
    } else {
        entry.view.status=JobStatus::Failed;
        entry.view.error=body.error.or_else(||Some("Android export failed".into()));
    }
    if let Some(mut frames)=entry.frames.take(){
        if let Some(result)=frames.result.take(){let _=result.send(Err(edit_error(StatusCode::SERVICE_UNAVAILABLE,
            entry.view.error.clone().unwrap_or_else(||"Frame extraction cancelled".into()))));}
    }
    if let Some(mut vo)=entry.voiceover.take(){
        if let Some(result)=vo.result.take(){let _=result.send(Err(edit_error(StatusCode::SERVICE_UNAVAILABLE,
            entry.view.error.clone().unwrap_or_else(||"Voiceover synthesis cancelled".into()))));}
    }
    if let Some(mut tr)=entry.transcribe.take(){
        if let Some(result)=tr.result.take(){let _=result.send(Err(edit_error(StatusCode::SERVICE_UNAVAILABLE,
            entry.view.error.clone().unwrap_or_else(||"Media transcription cancelled".into()))));}
    }
    entry.plan=None;
    entry.work=None;
    let view=entry.view.clone();
    entry.updates.send_replace(view.clone());
    drop(queue);
    let event=match view.kind {
        JobKind::Frames => "video.frames.finished",
        JobKind::Voiceover => "video.voiceover.finished",
        JobKind::Transcribe => "video.transcribe.finished",
        JobKind::Export => "video.export.finished",
    };
    state.ws_hub.broadcast_v1("default",event,&view);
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
pub(super) async fn claim_for_test(state: &VideoStudioState, worker_id: &str, kind: JobKind) -> Option<Value> {
    claim_core(state, ClaimBody { worker_id: worker_id.to_owned(), job_id: None, kind })
        .await
        .ok()
        .flatten()
        .and_then(|c| serde_json::to_value(c).ok())
}

#[cfg(test)]
pub(super) async fn finish_transcribe_for_test(
    state: &VideoStudioState,
    job_id: &str,
    worker_id: &str,
    receipt: transcribe::TranscribeReceipt,
) {
    finish_core(
        state,
        job_id,
        FinishBody {
            worker_id: worker_id.to_owned(),
            status: JobStatus::Completed,
            artifact: None,
            visual: None,
            voiceover: None,
            transcribe: Some(receipt),
            error: None,
        },
    )
    .await
    .unwrap();
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::video_studio::tests::{test_state,seed};
    const FIXTURE_JPEG:&str="/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAA0JCgsKCA0LCgsODg0PEyAVExISEyccHhcgLikxMC4pLSwzOko+MzZGNywtQFdBRkxOUlNSMj5aYVpQYEpRUk//2wBDAQ4ODhMREyYVFSZPNS01T09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT09PT0//wAARCAAIAAgDASIAAhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMBAAIRAxEAPwDJooor3zyj/9k=";
    #[tokio::test]
    async fn host_claims_fixed_version_once_and_reports_actual_file() {
        let dir=tempfile::tempdir().unwrap();
        let state=test_state(dir.path());
        seed(&state,"p").await;
        let job=enqueue(&state,"p",ExportBody{version:Some(1),resolution:"source".into(),include_srt:true,ai_interpolation:true,wait_seconds:None}).await.unwrap();
        apply_patch_core(&state,"p",EditPatch{caption_preset:Some(agclio_video_plan::CaptionPreset::Off),..Default::default()}).await.unwrap();
        assert!(host_authorized(&state,&HeaderMap::new()).is_err());
        let mut headers=HeaderMap::new();headers.insert("x-agclio-host-control","a".repeat(64).parse().unwrap());
        assert!(host_authorized(&state,&headers).is_ok());
        let claim=claim_core(&state,ClaimBody{worker_id:"owner".into(),job_id:None,kind:JobKind::Export}).await.unwrap().unwrap();
        assert_eq!(claim.plan.as_ref().unwrap().version,1);
        assert_eq!(state.host_work.load(Ordering::Acquire),1);
        assert_eq!(claim.view.job_id,job.job_id);
        assert_eq!(serde_json::to_value(&claim).unwrap()["aiInterpolation"], true);
        let same=claim_core(&state,ClaimBody{worker_id:"owner".into(),job_id:None,kind:JobKind::Export}).await.unwrap().unwrap();
        assert_eq!(same.view.job_id,job.job_id);
        assert_eq!(same.plan.as_ref().unwrap().version,1);
        assert_eq!(claim.srt.as_deref(),Some(render_srt(&claim.plan.as_ref().unwrap().captions).as_str()));
        assert!(claim_core(&state,ClaimBody{worker_id:"other".into(),job_id:Some(job.job_id.clone()),kind:JobKind::Export}).await.unwrap().is_none());
        assert!(finish_core(&state,&job.job_id,FinishBody{worker_id:"other".into(),status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,error:None,visual:None}).await.is_err());
        assert!(finish_core(&state,&job.job_id,FinishBody{worker_id:"owner".into(),status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,error:None,visual:None}).await.is_err());
        let artifact=Artifact{file_uri:"content://agclio/video/actual.mp4".into(),size_bytes:100,duration_ms:1000,srt_uri:None,quality:None,qa:None};
        let done=finish_core(&state,&job.job_id,FinishBody{worker_id:"owner".into(),status:JobStatus::Completed,voiceover:None,transcribe:None,artifact:Some(artifact.clone()),error:None,visual:None}).await.unwrap();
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
        let denied=claim(State(state.clone()),HeaderMap::new(),Json(ClaimBody{worker_id:"host".into(),job_id:Some(id.clone()),kind:JobKind::Export})).await;
        assert_eq!(denied.status(),StatusCode::FORBIDDEN);
        let mut headers=HeaderMap::new();headers.insert("x-agclio-host-control","a".repeat(64).parse().unwrap());
        let received=body(claim(State(state.clone()),headers.clone(),Json(ClaimBody{worker_id:"host".into(),job_id:Some(id.clone()),kind:JobKind::Export})).await).await;
        assert_eq!(received["job"]["version"],1);
        assert_eq!(received["job"]["plan"]["version"],1);
        let done=body(finish(State(state.clone()),headers,AxumPath(id.clone()),Json(FinishBody{worker_id:"host".into(),status:JobStatus::Completed,
            voiceover:None,transcribe:None,artifact:Some(Artifact{file_uri:"content://agclio/video/result".into(),size_bytes:101,duration_ms:2222,srt_uri:None,quality:None,qa:None}),error:None,visual:None})).await).await;
        assert_eq!(done["job"]["status"],"completed");
        let response=mcp::video_mcp(State(state),HeaderMap::new(),rpc(json!({"jobId":id}))).await;
        let result:Value=serde_json::from_str(body(response).await["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(result["artifact"]["fileUri"],"content://agclio/video/result");
        assert_eq!(result["status"],"completed");
    }


    #[tokio::test]
    async fn bounded_frame_read_returns_one_real_jpeg_payload_to_waiting_rpc_lane() {
        let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
        let export=enqueue(&state,"p",ExportBody{version:None,resolution:"720p".into(),include_srt:false,ai_interpolation:false,wait_seconds:None}).await.unwrap();
        let copy=state.clone();
        let waiting=tokio::spawn(async move{
            mcp::video_mcp(State(copy),HeaderMap::new(),Json(json!({"jsonrpc":"2.0","id":9,
                "method":"tools/call","params":{"name":"video_inspect","arguments":{"planId":"p","version":1,"frameTimesMs":[0]}}}))).await
        });
        let claimed=tokio::time::timeout(std::time::Duration::from_secs(1),async{
            loop{
                if let Some(claimed)=claim_core(&state,ClaimBody{worker_id:"frames".into(),job_id:None,kind:JobKind::Frames}).await.unwrap(){
                    break claimed;
                }
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        assert_eq!(claimed.view.kind,JobKind::Frames);
        assert_eq!(get_core(&state,&export.job_id).await.unwrap().status,JobStatus::Queued);
        let sample=&claimed.samples.as_ref().unwrap()[0];
        let visual=VisualReceipt{plan_id:"p".into(),version:1,mime_type:"image/jpeg".into(),
            image_data:FIXTURE_JPEG.into(),width:8,height:8,sampling:Sampling::Sync,
            frames:vec![FrameInfo{index:0,requested_output_ms:0,requested_source_ms:sample.requested_source_ms,
                actual_source_ms:sample.requested_source_ms,actual_output_ms:Some(0),x:0,y:0,width:8,height:8}],scenes:vec![],asset_id:None};
        let done=finish_core(&state,&claimed.view.job_id,FinishBody{worker_id:"frames".into(),
            status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,visual:Some(visual),error:None}).await.unwrap();
        assert_eq!(done.status,JobStatus::Completed);
        assert_eq!(state.host_work.load(Ordering::Acquire),0);
        let response=waiting.await.unwrap();
        let bytes=axum::body::to_bytes(response.into_body(),2*1024*1024).await.unwrap();
        let result:Value=serde_json::from_slice(&bytes).unwrap();
        assert_eq!(result["result"]["isError"],false);
        assert_eq!(result["result"]["content"][1]["type"],"image");
        assert_eq!(result["result"]["content"][1]["mimeType"],"image/jpeg");
        let summary:Value=serde_json::from_str(result["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
        assert!(summary["visual"].get("imageData").is_none());
        assert_eq!(summary["visual"]["frames"][0]["actualOutputMs"],0);
        assert_eq!(summary["timeline"]["version"],1);
        assert!(serde_json::to_value(get_core(&state,&claimed.view.job_id).await.unwrap()).unwrap().get("imageData").is_none());
    }

    #[tokio::test]
    async fn scene_overview_is_one_bounded_job_for_the_fixed_output_range() {
        let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
        let copy=state.clone();
        let waiting=tokio::spawn(async move{
            mcp::video_mcp(State(copy),HeaderMap::new(),Json(json!({"jsonrpc":"2.0","id":8,
                "method":"tools/call","params":{"name":"video_inspect","arguments":{"planId":"p","version":1,"startMs":0,"endMs":2000,"sceneOverview":true}}}))).await
        });
        let claim=tokio::time::timeout(std::time::Duration::from_secs(1),async{
            loop{
                if let Some(claimed)=claim_core(&state,ClaimBody{worker_id:"scene".into(),job_id:None,kind:JobKind::Frames}).await.unwrap(){break claimed;}
                tokio::task::yield_now().await;
            }
        }).await.expect("scene overview produced no Android job");
        let wire=serde_json::to_value(&claim).unwrap();
        assert_eq!(wire["sampling"],"scene");
        assert_eq!(wire["rangeStartMs"],0);
        assert_eq!(wire["rangeEndMs"],2000);
        let samples=claim.samples.unwrap();
        assert!(!samples.is_empty() && samples.len()<=48);
        assert!(samples.iter().all(|s|s.requested_output_ms<2000));
        let sample=&samples[0];
        let visual=|approximate| VisualReceipt{plan_id:"p".into(),version:1,mime_type:"image/jpeg".into(),
            image_data:FIXTURE_JPEG.into(),width:8,height:8,sampling:Sampling::Scene,
            frames:vec![FrameInfo{index:sample.index,requested_output_ms:sample.requested_output_ms,
                requested_source_ms:sample.requested_source_ms,actual_source_ms:sample.requested_source_ms,
                actual_output_ms:Some(sample.requested_output_ms),x:0,y:0,width:8,height:8}],
            scenes:vec![SceneInfo{start_ms:0,end_ms:2000,representative_index:sample.index,approximate}],asset_id:None};
        let receipt=|approx|FinishBody{worker_id:"scene".into(),status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,visual:Some(visual(approx)),error:None};
        assert!(finish_core(&state,&claim.view.job_id,receipt(false)).await.is_err());
        let done=finish_core(&state,&claim.view.job_id,receipt(true)).await.unwrap();
        assert_eq!(done.status,JobStatus::Completed);
        let response=waiting.await.unwrap();
        let bytes=axum::body::to_bytes(response.into_body(),2*1024*1024).await.unwrap();
        let result:Value=serde_json::from_slice(&bytes).unwrap();
        assert_eq!(result["result"]["isError"],false);
        assert_eq!(result["result"]["content"][1]["type"],"image");
        let summary:Value=serde_json::from_str(result["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(summary["visual"]["scenes"][0]["approximate"],true);
        assert!(summary["visual"].get("imageData").is_none());
    }

    #[tokio::test]
    async fn cancellation_and_receipt_race_preserves_canonical_result() {
        let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
        let job=enqueue(&state,"p",ExportBody{version:None,resolution:"720p".into(),include_srt:false,ai_interpolation:false,wait_seconds:None}).await.unwrap();
        claim_core(&state,ClaimBody{worker_id:"w".into(),job_id:None,kind:JobKind::Export}).await.unwrap();
        assert_eq!(cancel_core(&state,&job.job_id).await.unwrap().status,JobStatus::Cancelling);
        let done=finish_core(&state,&job.job_id,FinishBody{worker_id:"w".into(),status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,error:None,visual:None}).await.unwrap();
        assert_eq!(done.status,JobStatus::Cancelled);
        assert!(done.artifact.is_none());
        let retry=finish_core(&state,&job.job_id,FinishBody{worker_id:"w".into(),status:JobStatus::Cancelled,artifact:None,voiceover:None,transcribe:None,error:None,visual:None}).await.unwrap();
        assert_eq!(retry.status,JobStatus::Cancelled);
    }

    #[tokio::test]
    async fn multi_asset_frame_read_targets_registered_secondary_asset() {
        let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
        let broll_probe = MediaProbe {
            duration_ms: 8_000, width: 1080, height: 1920, fps: 30.0,
            has_audio: false, is_hdr: false, rotation_degrees: 0,
            file_name: "broll_ad.mp4".into(),
            content_uri: Some("content://agclio/broll/1".into()),
        };
        add_asset_core(&state, "p", AddAssetBody {
            asset_id: Some("broll_1".into()),
            kind: agclio_video_plan::AssetKind::Video,
            probe: broll_probe,
            label: Some("product_shot".into()),
            transcript: None,
            use_as_voiceover: false,
            audio_profile: None,
        }).await.unwrap();

        let copy=state.clone();
        let waiting=tokio::spawn(async move{
            mcp::video_mcp(State(copy),HeaderMap::new(),Json(json!({"jsonrpc":"2.0","id":19,
                "method":"tools/call","params":{"name":"video_inspect","arguments":{
                    "planId":"p","assetId":"broll_1","frameTimesMs":[500, 6000]
                }}}))).await
        });
        let claimed=tokio::time::timeout(std::time::Duration::from_secs(1),async{
            loop{
                if let Some(claimed)=claim_core(&state,ClaimBody{worker_id:"frames".into(),job_id:None,kind:JobKind::Frames}).await.unwrap(){
                    break claimed;
                }
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        assert_eq!(claimed.asset_id.as_deref(), Some("broll_1"));
        let samples=claimed.samples.as_ref().unwrap();
        assert_eq!(samples.len(), 2);
        assert_eq!(samples[1].requested_source_ms, 6000);
        let visual=VisualReceipt{
            plan_id:"p".into(),version:claimed.view.version,mime_type:"image/jpeg".into(),
            image_data:FIXTURE_JPEG.into(),width:16,height:8,sampling:Sampling::Sync,
            frames:vec![
                FrameInfo{index:0,requested_output_ms:500,requested_source_ms:500,actual_source_ms:500,actual_output_ms:Some(500),x:0,y:0,width:8,height:8},
                FrameInfo{index:1,requested_output_ms:6000,requested_source_ms:6000,actual_source_ms:6000,actual_output_ms:Some(6000),x:8,y:0,width:8,height:8},
            ],
            scenes:vec![],
            asset_id:Some("broll_1".into()),
        };
        let done=finish_core(&state,&claimed.view.job_id,FinishBody{worker_id:"frames".into(),
            status:JobStatus::Completed,artifact:None,voiceover:None,transcribe:None,visual:Some(visual),error:None}).await.unwrap();
        assert_eq!(done.status,JobStatus::Completed);
        let response=waiting.await.unwrap();
        let bytes=axum::body::to_bytes(response.into_body(),2*1024*1024).await.unwrap();
        let result:Value=serde_json::from_slice(&bytes).unwrap();
        assert_eq!(result["result"]["isError"],false);
        let summary:Value=serde_json::from_str(result["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(summary["visual"]["assetId"],"broll_1");
    }

    #[tokio::test]
    async fn video_export_wait_seconds_returns_completed_artifact_in_one_call() {
        let dir=tempfile::tempdir().unwrap();let state=test_state(dir.path());seed(&state,"p").await;
        let copy=state.clone();
        let waiting=tokio::spawn(async move{
            mcp::video_mcp(State(copy),HeaderMap::new(),Json(json!({"jsonrpc":"2.0","id":21,
                "method":"tools/call","params":{"name":"video_export","arguments":{
                    "planId":"p","version":1,"resolution":"1080p","waitSeconds":5
                }}}))).await
        });
        let claimed=tokio::time::timeout(std::time::Duration::from_secs(1),async{
            loop{
                if let Some(claimed)=claim_core(&state,ClaimBody{worker_id:"host".into(),job_id:None,kind:JobKind::Export}).await.unwrap(){
                    break claimed;
                }
                tokio::task::yield_now().await;
            }
        }).await.unwrap();
        finish_core(&state,&claimed.view.job_id,FinishBody{
            worker_id:"host".into(),
            status:JobStatus::Completed,
            artifact:Some(Artifact{
                file_uri:"content://agclio/video/fast_done.mp4".into(),
                size_bytes:2048,
                duration_ms:3000,
                srt_uri:None,
                quality:None,
                qa:None,
            }),
            voiceover:None,
            transcribe:None,
            error:None,
            visual:None,
        }).await.unwrap();
        let response=waiting.await.unwrap();
        let bytes=axum::body::to_bytes(response.into_body(),1024*1024).await.unwrap();
        let rpc_res:Value=serde_json::from_slice(&bytes).unwrap();
        let payload:Value=serde_json::from_str(rpc_res["result"]["content"][0]["text"].as_str().unwrap()).unwrap();
        assert_eq!(payload["status"],"completed");
        assert_eq!(payload["artifact"]["fileUri"],"content://agclio/video/fast_done.mp4");
        assert_eq!(payload["job"]["status"],"completed");
    }
}
