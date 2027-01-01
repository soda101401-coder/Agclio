use super::*;

/// Requests offline TTS voiceover synthesis on the connected Android host (`VideoVoiceoverSynthesizer`)
/// and waits for the real synthesized WAV URI, probe, exact sentence-timed transcript, and audio profile.
pub(in crate::services::video_studio) async fn synthesize_voiceover(
    state: &VideoStudioState,
    plan: EditPlan,
    script: String,
    speaker: Option<String>,
    speed: Option<f32>,
    pitch: Option<f32>,
    style: Option<String>,
    instructions: Option<String>,
    align: bool,
) -> Result<VoiceoverReceipt, EditError> {
    if state.host_requests.is_none() {
        return Err(edit_error(
            StatusCode::SERVICE_UNAVAILABLE,
            "Android voiceover host is unavailable",
        ));
    }
    let trimmed = script.trim().to_owned();
    if trimmed.is_empty() {
        return Err(edit_error(
            StatusCode::BAD_REQUEST,
            "Voiceover script cannot be empty",
        ));
    }
    let extra_seconds = if align {
        30 * plan.captions.len() as u64
    } else {
        0
    };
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
        let work=reserve_video_work(state)?;
        let (updates, _) = watch::channel(view.clone());
        q.pending.push_back(view.job_id.clone());
        q.entries.insert(
            view.job_id.clone(),
            Entry {
                view: view.clone(),
                plan: Some(plan),
                worker: None,
                export_scope: None,
                work: Some(work),
                frames: None,
                voiceover: Some(VoiceoverWork {
                    align,
                    script: trimmed,
                    speaker,
                    speed,
                    pitch,
                    style,
                    instructions,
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
    match tokio::time::timeout(std::time::Duration::from_secs(90 + extra_seconds), rx).await {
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
