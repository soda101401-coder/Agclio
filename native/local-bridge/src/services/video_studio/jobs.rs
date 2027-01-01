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
fn reserve_video_work(state:&VideoStudioState)->Result<crate::session_runtime::work_admission::WorkLease,EditError>{
    state.host_work.acquire().ok_or_else(||edit_error(StatusCode::SERVICE_UNAVAILABLE,"Native runtime is retiring; reconnect"))
}
struct Entry {
    view: JobView,
    plan: Option<EditPlan>,
    worker: Option<String>,
    export_scope: Option<String>,
    work: Option<crate::session_runtime::work_admission::WorkLease>,
    frames: Option<FrameWork>,
    voiceover: Option<VoiceoverWork>,
    transcribe: Option<transcribe::TranscribeWork>,
    updates: watch::Sender<JobView>,
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq, Default)]
#[serde(rename_all="snake_case")]
pub(super) enum JobKind { #[default] Export, Frames, Voiceover, Transcribe }

struct VoiceoverWork {
    align: bool,
    script: String,
    speaker: Option<String>,
    speed: Option<f32>,
    pitch: Option<f32>,
    style: Option<String>,
    instructions: Option<String>,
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
    #[serde(default)]
    display_width:u32,
    #[serde(default)]
    display_height:u32,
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

#[derive(Clone, Debug, Serialize, Deserialize)]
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
    export_uri:Option<String>,
    samples:Vec<Sample>,
    sampling:Sampling,
    result:Option<oneshot::Sender<Result<VisualReceipt,EditError>>>,
    range:Option<(u64,u64)>,
    asset_id:Option<String>,
}

#[derive(Clone,Debug,Serialize,Deserialize)]
#[serde(rename_all="camelCase")]
struct FrameInfo {
    #[serde(default,skip_serializing_if="Option::is_none")]
    caption_bounds:Option<agclio_video_plan::CropRect>,
    #[serde(default,skip_serializing_if="Option::is_none")]
    border_black_ratio:Option<std::collections::BTreeMap<String,f32>>,
    index:usize,requested_output_ms:u64,requested_source_ms:u64,actual_source_ms:Option<u64>,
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
    /// Converts a freshly surveyed raw-source `VisualReceipt` into a cacheable
    /// `ContactSheetArtifact` so subsequent `get_edit_brief` calls hit disk cache
    /// instead of re-decoding the source video.
    pub(super) fn to_contact_sheet_artifact(&self, asset_id: &str) -> ContactSheetArtifact {
        let count = self.frames.len().max(1);
        let cols: u32 = if count <= 3 { count as u32 } else if count > 9 { 4 } else { 3 };
        let rows: u32 = ((count as u32) + cols - 1) / cols;
        let cells = self
            .frames
            .iter()
            .enumerate()
            .map(|(i, f)| {
                let scene = self.scenes.iter().find(|s| s.representative_index == f.index);
                let start_ms = scene.map(|s| s.start_ms).unwrap_or(f.requested_source_ms);
                let end_ms = scene.map(|s| s.end_ms).unwrap_or(f.requested_source_ms);
                agclio_video_plan::ContactSheetCell {
                    cell_index: i,
                    label: format!("#{}", i + 1),
                    shot_id: format!("survey_{asset_id}_{}", i + 1),
                    asset_id: asset_id.to_owned(),
                    start_ms,
                    end_ms,
                    keyframe_ms: f.actual_source_ms.unwrap_or(f.requested_source_ms),
                    sharpness_score: None,
                    motion_score: None,
                    phase: Some("rep".to_owned()),
                }
            })
            .collect();
        ContactSheetArtifact {
            sheet_id: format!("survey_{asset_id}"),
            asset_id: Some(asset_id.to_owned()),
            sampling_mode: agclio_video_plan::ShotSamplingMode::Auto,
            cols,
            rows,
            width: self.width,
            height: self.height,
            mime_type: self.mime_type.clone(),
            jpeg_base64: self.image_data.clone(),
            cells,
            created_at_ms: chrono::Utc::now().timestamp_millis(),
        }
    }

    pub(super) fn into_mcp_parts(mut self)->(Value,Value){
        let data=std::mem::take(&mut self.image_data);
        let image=json!({"type":"image","mimeType":self.mime_type,"data":data});
        let visual_note = if self.sampling.composed() {
            "CompositionPlayer preview at requested output positions. Source times are planned mappings, not measured PTS."
        } else if self.asset_id.is_some() {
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
    if v.asset_id != frames.asset_id || v.plan_id!=entry.view.plan_id||v.version!=entry.view.version||v.mime_type!="image/jpeg"||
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
        if frames.sampling.composed() != f.actual_source_ms.is_none(){return Err(bad());}
        let actual=f.actual_source_ms.filter(|t| (s.source_start_ms..s.source_end_ms).contains(t))
            .map(|t|segment.map_or_else(||s.output_start_ms+(t-s.source_start_ms),|seg|seg.output_at_source(t)));
        let max_source_ms=segment.and_then(|seg|plan.assets.iter().find(|a|a.asset_id==seg.asset_id))
            .map_or(max_source_ms,|a|a.probe.duration_ms);
        if f.index!=s.index||f.requested_output_ms!=s.requested_output_ms||f.requested_source_ms!=s.requested_source_ms||
            f.actual_source_ms.is_some_and(|t|t>max_source_ms)||f.actual_output_ms!=actual||f.width==0||f.height==0||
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

/// An inspected export is ephemeral. Only this project's completed job can supply its URI.
pub(super) async fn review_export(
    state: &VideoStudioState, record: &SessionRecord, job_id: &str, version: Option<u32>,
    times: Option<Vec<u64>>, sampling: Sampling,
) -> Result<VisualReceipt, EditError> {
    let view = get_core(state, job_id).await?;
    if view.kind != JobKind::Export || view.plan_id != record.plan_id || view.status != JobStatus::Completed
        || version.is_some_and(|v| v != view.version) {
        return Err(edit_error(StatusCode::CONFLICT,"No completed export for this plan and version"));
    }
    let artifact = view.artifact.ok_or_else(missing)?;
    let mut plan = record.plan(view.version).cloned().ok_or_else(missing)?;
    let dur = artifact.duration_ms;
    let id = format!("export:{job_id}");
    let mut output = MediaAsset::primary(&plan.probe);
    output.asset_id = id.clone();
    output.probe.duration_ms = dur;
    if let Some(qa) = artifact.qa.as_ref().filter(|q| q.display_width > 0 && q.display_height > 0) {
        output.probe.width = qa.display_width;
        output.probe.height = qa.display_height;
        output.probe.rotation_degrees = 0;
    }
    output.probe.content_uri = Some(artifact.file_uri.clone());
    plan.assets.insert(0,output);
    let times = times.unwrap_or_else(|| {
        let mut points = std::collections::BTreeSet::new();
        for i in 0u128..6 { points.insert((dur as u128 * (2*i+1) / 12) as u64); }
        for (start,end) in plan.pip_tracks.iter().map(|p|(p.out_start_ms,p.out_end_ms))
            .chain(plan.overlays.iter().map(|o|(o.out_start_ms,o.out_end_ms)))
            .chain(plan.captions.iter().map(|c|(c.out_start_ms,c.out_end_ms))) {
            if points.len() >= 12 { break; }
            if start < end && end <= dur { points.insert(start+(end-start)/2); }
        }
        points.into_iter().collect()
    });
    let samples = timeline::asset_samples(&plan,&id,&times)?;
    queue_frames(state,plan,samples,sampling,None,Some(id),Some(artifact.file_uri)).await
}

/// One model request waits on a real private host receipt rather than polling a decoder.
pub(super) async fn read_frames(state:&VideoStudioState,plan:EditPlan,times:Vec<u64>,sampling:Sampling,asset_id:Option<String>)->Result<VisualReceipt,EditError>{
    let target_asset = asset_id.as_deref().map(str::trim).filter(|id| !id.is_empty() && *id != agclio_video_plan::PRIMARY_ASSET_ID).map(str::to_owned);
    let samples = if let Some(ref id) = target_asset {
        timeline::asset_samples(&plan, id, &times)?
    } else {
        timeline::samples(&plan, &times)?
    };
    queue_frames(state,plan,samples,sampling,None,target_asset,None).await
}
pub(super) async fn read_scenes(state:&VideoStudioState,plan:EditPlan,start:u64,end:u64,asset_id:Option<String>)->Result<VisualReceipt,EditError>{
    let target_asset = asset_id.as_deref().map(str::trim).filter(|id| !id.is_empty() && *id != agclio_video_plan::PRIMARY_ASSET_ID).map(str::to_owned);
    let samples = if let Some(ref id) = target_asset {
        timeline::asset_scene_samples(&plan, id, start, end)?
    } else {
        timeline::scene_samples(&plan, start, end)?
    };
    queue_frames(state,plan,samples,Sampling::Scene,Some((start,end)),target_asset,None).await
}
pub(super) async fn survey_source(state: &VideoStudioState, plan: &EditPlan, id: &str) -> Result<(VisualReceipt, Vec<u64>), EditError> {
    let samples = timeline::asset_quick_survey_samples(plan, id)?;
    let end = samples.first().ok_or_else(|| edit_error(StatusCode::BAD_REQUEST,"Quick survey needs a nonempty source"))?.source_end_ms;
    let requested_times = samples.iter().map(|sample| sample.requested_source_ms).collect();
    let receipt = queue_frames(state, plan.clone(), samples, Sampling::Scene, Some((0, end)), Some(id.to_owned()), None).await?;
    Ok((receipt, requested_times))
}

async fn queue_frames(state:&VideoStudioState,plan:EditPlan,samples:Vec<Sample>,sampling:Sampling,range:Option<(u64,u64)>,asset_id:Option<String>,export_uri:Option<String>)->Result<VisualReceipt,EditError>{
    if state.host_requests.is_none(){return Err(edit_error(StatusCode::SERVICE_UNAVAILABLE,"Android visual host is unavailable"));}
    let (tx,rx)=oneshot::channel();
    let view=JobView{job_id:generate_plan_id(),kind:JobKind::Frames,plan_id:plan.plan_id.clone(),version:plan.version,
        resolution:"source".into(),include_srt:false,ai_interpolation:false,output_duration_ms:plan.stats.output_duration_ms,status:JobStatus::Queued,
        artifact:None,error:None};
    {
        let mut q=state.jobs.inner.lock().await;
        let work=reserve_video_work(state)?;
        let (updates, _) = watch::channel(view.clone());
        q.pending.push_back(view.job_id.clone());
        q.entries.insert(view.job_id.clone(),Entry{view:view.clone(),plan:Some(plan),worker:None,export_scope:None,work:Some(work),
            frames:Some(FrameWork{export_uri,samples,sampling,result:Some(tx),range,asset_id}),voiceover:None,transcribe:None,updates});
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

mod voiceover;
pub(super) use voiceover::synthesize_voiceover;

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
    let scoped = request.scoped_source.is_some();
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
        let work=reserve_video_work(state)?;
        let (updates, _) = watch::channel(view.clone());
        q.pending.push_back(view.job_id.clone());
        q.entries.insert(
            view.job_id.clone(),
            Entry {
                view: view.clone(),
                plan,
                worker: None,
                export_scope: None,
                work: Some(work),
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
    // The existing default event is only a host wake signal for scoped files;
    // never publish the model file capability or job id to unrelated rooms.
    if scoped { state.ws_hub.broadcast_v1("default","video.transcribe.requested",&json!({})); }
    else { state.ws_hub.broadcast_v1("default","video.transcribe.requested",&view); }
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
    let record = required_shared_record(state,plan_id).await?;
    let plan = record.plan(body.version.unwrap_or(record.active_version)).cloned()
        .ok_or_else(|| edit_error(StatusCode::NOT_FOUND,"Version not found"))?;
    let store=state.store_dir.clone();
    let (plan,scope)=tokio::task::spawn_blocking(move||{
        let scope=session_store::export_scope(&store,&plan)?;
        Ok::<_,io::Error>((plan,scope))
    }).await.map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,e.to_string()))?
        .map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,format!("Failed to bind export scope: {e}")))?;
    let scope=scope.ok_or_else(||edit_error(StatusCode::CONFLICT,"Export draft changed before admission"))?;
    let view = JobView {
        job_id: generate_plan_id(), kind:JobKind::Export, plan_id: plan.plan_id.clone(), version: plan.version,
        resolution: body.resolution, include_srt: body.include_srt, ai_interpolation: body.ai_interpolation, output_duration_ms: plan.stats.output_duration_ms,
        status: JobStatus::Queued, artifact: None, error: None,
    };
    {
        let mut queue = state.jobs.inner.lock().await;
        let work=reserve_video_work(state)?;
        let (updates, _) = watch::channel(view.clone());
        queue.pending.push_back(view.job_id.clone());
        queue.entries.insert(view.job_id.clone(),Entry { view:view.clone(),plan:Some(plan),worker:None,export_scope:Some(scope),work:Some(work),frames:None,voiceover:None,transcribe:None,updates });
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
        let Some(entry)=queue.entries.get(id) else {drop(queue);return get_core(state,id).await;};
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

async fn stored_export(state:&VideoStudioState,id:&str)->Result<Option<(JobView,String)>,EditError>{
    if !valid_plan_id(id){return Ok(None);}
    let store=state.store_dir.clone();let job_id=id.to_owned();
    let row=tokio::task::spawn_blocking(move||session_store::read_export_receipt(&store,&job_id))
        .await.map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,e.to_string()))?
        .map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,format!("Failed to read export receipt: {e}")))?;
    let Some(row)=row else{return Ok(None);};
    let view:JobView=serde_json::from_str(&row.payload).map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,e.to_string()))?;
    if view.job_id!=id || view.plan_id!=row.plan_id || view.version!=row.version || view.kind!=JobKind::Export
        || !is_terminal(&view.status) || row.worker.is_empty()
        || (view.status==JobStatus::Completed && !view.artifact.as_ref().is_some_and(|a| !a.file_uri.is_empty()&&a.size_bytes>0&&a.duration_ms>0)){
        return Err(edit_error(StatusCode::INTERNAL_SERVER_ERROR,"Invalid durable export receipt"));
    }
    Ok(Some((view,row.worker)))
}
pub(super) async fn get_core(state:&VideoStudioState,id:&str)->Result<JobView,EditError> {
    if let Some(view)=state.jobs.inner.lock().await.entries.get(id).map(|e|e.view.clone()){return Ok(view);}
    stored_export(state,id).await?.map(|(view,_)|view).ok_or_else(missing)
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
    export_uri:Option<String>,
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
    align_to_captions:bool,
    #[serde(skip_serializing_if="Option::is_none")]
    voiceover_speaker:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    voiceover_speed:Option<f32>,
    #[serde(skip_serializing_if="Option::is_none")]
    voiceover_pitch:Option<f32>,
    #[serde(skip_serializing_if="Option::is_none")]
    voiceover_style:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    voiceover_instructions:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    transcribe_source_uri:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    transcribe_file_path:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    scoped_media:Option<crate::services::attachment_resources::media::ScopedMediaFile>,
    #[serde(skip_serializing_if="Option::is_none")]
    transcribe_language:Option<String>,
    #[serde(skip_serializing_if="Option::is_none")]
    transcribe_save_audio:Option<bool>,
    #[serde(skip_serializing_if="Option::is_none")]
    transcribe_prefer_offline:Option<bool>,
    #[serde(skip_serializing_if="Option::is_none")]
    listen:Option<transcribe::ListenRange>,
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
        export_uri:entry.frames.as_ref().and_then(|f|f.export_uri.clone()),
        frame_times_ms:entry.frames.as_ref().map(|f|f.samples.iter().map(|s|s.requested_output_ms).collect()),
        samples:entry.frames.as_ref().map(|f|f.samples.clone()),
        sampling:entry.frames.as_ref().map(|f|f.sampling),
        range_start_ms:entry.frames.as_ref().and_then(|f|f.range.map(|r|r.0)),
        range_end_ms:entry.frames.as_ref().and_then(|f|f.range.map(|r|r.1)),
        asset_id:entry.frames.as_ref().and_then(|f|f.asset_id.clone())
            .or_else(||entry.transcribe.as_ref().and_then(|t|t.request.asset_id.clone())),
        align_to_captions:entry.voiceover.as_ref().is_some_and(|v|v.align),
        voiceover_script:entry.voiceover.as_ref().map(|v|v.script.clone()),
        voiceover_speaker:entry.voiceover.as_ref().and_then(|v|v.speaker.clone()),
        voiceover_speed:entry.voiceover.as_ref().and_then(|v|v.speed),
        voiceover_pitch:entry.voiceover.as_ref().and_then(|v|v.pitch),
        voiceover_style:entry.voiceover.as_ref().and_then(|v|v.style.clone()),
        voiceover_instructions:entry.voiceover.as_ref().and_then(|v|v.instructions.clone()),
        transcribe_source_uri:entry.transcribe.as_ref().and_then(|t|t.request.source_uri.clone()),
        transcribe_file_path:entry.transcribe.as_ref().and_then(|t|t.request.file_path.clone()),
        scoped_media:entry.transcribe.as_ref().and_then(|t|t.request.scoped_source.clone()),
        transcribe_language:entry.transcribe.as_ref().map(|t|t.request.language.clone()),
        transcribe_save_audio:entry.transcribe.as_ref().map(|t|t.request.save_audio),
        listen:entry.transcribe.as_ref().and_then(|t|t.request.listen),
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
    if !queue.entries.contains_key(id){drop(queue);return get_core(state,id).await;}
    let view = {
        let entry=queue.entries.get_mut(id).ok_or_else(missing)?;
        match entry.view.status {
            JobStatus::Queued=>{entry.view.status=JobStatus::Cancelled;entry.plan=None;entry.frames=None;entry.voiceover=None;entry.transcribe=None;entry.work=None;}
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
    let mut queue = state.jobs.inner.clone().lock_owned().await;
    let Some(entry)=queue.entries.get_mut(id) else{
        drop(queue);
        let (view,worker)=stored_export(state,id).await?.ok_or_else(missing)?;
        if worker!=body.worker_id{return Err(edit_error(StatusCode::CONFLICT,"Export job has a different worker"));}
        return Ok(view);
    };
    if entry.worker.as_deref()!=Some(body.worker_id.as_str()){
        return Err(edit_error(StatusCode::CONFLICT,"Export job has a different worker"));
    }
    // Retrying a lost receipt returns the actual committed terminal status, not a second completion.
    if is_terminal(&entry.view.status){return Ok(entry.view.clone());}
    if !matches!(entry.view.status,JobStatus::Running|JobStatus::Cancelling) || !is_terminal(&body.status) {
        return Err(edit_error(StatusCode::CONFLICT,"Invalid export job transition"));
    }
    if entry.view.kind==JobKind::Export {
        let mut view=entry.view.clone();
        if view.status==JobStatus::Cancelling || body.status==JobStatus::Cancelled {
            view.status=JobStatus::Cancelled;view.error=None;
        }else if body.status==JobStatus::Completed {
            view.artifact=Some(body.artifact.filter(|a|!a.file_uri.is_empty()&&a.size_bytes>0&&a.duration_ms>0)
                .ok_or_else(||edit_error(StatusCode::BAD_REQUEST,"Completion needs a real exported artifact"))?);
            view.status=JobStatus::Completed;
        }else{
            view.status=JobStatus::Failed;view.error=body.error.or_else(||Some("Android export failed".into()));
        }
        let scope=entry.export_scope.clone().ok_or_else(||edit_error(StatusCode::INTERNAL_SERVER_ERROR,"Missing export admission scope"))?;
        let state=state.clone();
        // Retain the existing serialized job transition across the durable write.
        // The detached task completes it even if the HTTP acknowledgement is
        // dropped. Nothing in the other frame/transcription lanes is persisted.
        return tokio::spawn(finish_durable_export(state,queue,view,scope,body.worker_id))
            .await.map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,e.to_string()))?;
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
            return Err(edit_error(StatusCode::INTERNAL_SERVER_ERROR,"Unexpected export completion route"));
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
async fn finish_durable_export(state:VideoStudioState,mut queue:tokio::sync::OwnedMutexGuard<Queue>,view:JobView,scope:String,worker:String)->Result<JobView,EditError>{
    let store=state.store_dir.clone();let saved=view.clone();
    let persisted=tokio::task::spawn_blocking(move||{
        let payload=serde_json::to_string(&saved).map_err(io::Error::other)?;
        session_store::store_export_receipt(&store,&saved.job_id,&saved.plan_id,saved.version,&scope,&worker,&payload)
    }).await.map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,e.to_string()))?
        .map_err(|e|edit_error(StatusCode::INTERNAL_SERVER_ERROR,format!("Failed to persist export receipt: {e}")))?;
    let entry=queue.entries.get_mut(&view.job_id).ok_or_else(missing)?;
    entry.plan=None;entry.work=None;entry.view=view.clone();entry.updates.send_replace(view.clone());
    // The SQLite receipt is now the terminal authority. Do not retain a
    // second in-memory terminal history. A deleted/replaced project may still
    // receive its in-flight worker acknowledgement without durable resurrection.
    if persisted{queue.entries.remove(&view.job_id);}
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
mod tests;
